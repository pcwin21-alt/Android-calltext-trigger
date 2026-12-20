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

/**
 * YIELD: 사용자가 화면을 만지거나 다른 앱으로 가서 양보함(실패 아님, 다음 틈에 재시도).
 */
enum class FailKind { NOT_FOUND, TIMEOUT, LEFT, YIELD, ERROR }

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

/**
 * 통화 기록 목록에서 대기 중인 통화를 찾는 규칙.
 * 이름(또는 번호)이 맞으면 2점, 표시 시각이 맞으면 1점.
 */
object CallEntryMatcher {

    data class Score(val name: Boolean, val time: Boolean) {
        val value: Int get() = (if (name) 2 else 0) + (if (time) 1 else 0)
    }

    private fun digits(text: String) = text.filter { it.isDigit() }

    fun nameMatches(entryText: String, name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        if (entryText.contains(name)) return true
        val d = digits(name)
        return d.length >= 7 && digits(entryText).contains(d)
    }

    /** 통화 시작 시각 기준 앞뒤 몇 분의 "4:46", "16:46" 표기. */
    fun timeKeys(time: java.time.LocalDateTime?, spreadMinutes: Long = 2): Set<String> {
        if (time == null) return emptySet()
        val keys = mutableSetOf<String>()
        for (delta in -spreadMinutes..spreadMinutes) {
            val t = time.plusMinutes(delta)
            val h12 = if (t.hour % 12 == 0) 12 else t.hour % 12
            keys += "%d:%02d".format(h12, t.minute)
            keys += "%02d:%02d".format(t.hour, t.minute)
        }
        return keys
    }

    fun timeMatches(entryText: String, keys: Set<String>): Boolean =
        keys.any { key -> Regex("""(?<!\d)${Regex.escape(key)}(?!\d)""").containsMatchIn(entryText) }

    fun score(entryText: String, name: String?, keys: Set<String>) =
        Score(nameMatches(entryText, name), timeMatches(entryText, keys))
}
