package com.spectacle.calltexttrigger.core

/** 화면상의 말풍선 위치로 판단한 화자. */
enum class SpeakerSide { OTHER, ME, UNKNOWN }

/**
 * 전사 한 줄.
 * @param label 화면에 화자 이름표(예: "화자 1")가 따로 있으면 그 값. 있으면 [side]보다 우선한다.
 * @param time 발화 옆에 표시된 시간(예: "00:12")
 */
data class TranscriptLine(
    val side: SpeakerSide,
    val text: String,
    val time: String? = null,
    val label: String? = null,
)

enum class FailKind { NOT_FOUND, TIMEOUT, LEFT, ERROR }

class AutomationException(val kind: FailKind, message: String) : Exception(message)

object TranscriptLogic {

    private val TIME = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")

    fun isTimeText(text: String): Boolean = TIME.matches(text.trim())

    /**
     * 말풍선 좌우 여백으로 화자를 판단한다. 화면 전체가 아니라 "전사 목록 컨테이너" 기준이므로
     * 폴드 메인 화면에서 통화 기록과 전사 화면이 좌우로 나뉘어 표시돼도 동작한다.
     */
    fun sideOf(left: Int, right: Int, containerLeft: Int, containerRight: Int): SpeakerSide {
        val width = (containerRight - containerLeft).coerceAtLeast(1)
        val leftGap = left - containerLeft
        val rightGap = containerRight - right
        val diff = leftGap - rightGap
        val threshold = width * 0.08
        return when {
            diff > threshold -> SpeakerSide.ME
            -diff > threshold -> SpeakerSide.OTHER
            else -> SpeakerSide.UNKNOWN
        }
    }

    /**
     * 스크롤로 겹친 부분을 제거하며 이어 붙인다.
     * 누적본의 끝 k줄과 새 페이지의 앞 k줄이 같은 가장 큰 k를 찾아 그만큼 버린다.
     */
    fun merge(acc: List<TranscriptLine>, page: List<TranscriptLine>): List<TranscriptLine> {
        if (acc.isEmpty()) return page
        if (page.isEmpty()) return acc
        val maxK = minOf(acc.size, page.size)
        for (k in maxK downTo 1) {
            if (acc.subList(acc.size - k, acc.size) == page.subList(0, k)) {
                return acc + page.subList(k, page.size)
            }
        }
        return acc + page
    }
}
