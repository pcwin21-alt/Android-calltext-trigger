package com.spectacle.calltexttrigger.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDateTime

/** 설계안 3장의 6단계 상태 머신. */
enum class BotState {
    IDLE,
    PROMPT_SHOWN,
    OPEN_CALL_LOG,
    TRIGGER_TRANSCRIBE,
    WAIT_AND_SCRAPE,
    EXPORT_AND_EXIT;

    /** 삼성 전화 앱을 조작하는 구간. 이 구간에서만 접근성 이벤트를 처리하고 이탈 방어를 적용한다. */
    val isAutomating: Boolean
        get() = this == OPEN_CALL_LOG || this == TRIGGER_TRANSCRIBE || this == WAIT_AND_SCRAPE
}

/** 플로팅 카드와 파일명에 쓰는 통화 정보. */
data class CallInfo(
    val contactName: String,
    val callTime: LocalDateTime?,
    val durationText: String?,
    val audioFileName: String?,
    /** 테스트 버튼으로 띄운 경우: 이름은 통화 기록 첫 항목에서 읽는다. */
    val isTest: Boolean = false,
    /** 플로팅 카드에서 사용자가 입력한 메모 */
    val memo: String? = null,
    /** 통화가 끝난 시각(System.currentTimeMillis). 대기열에서 "가장 최근 통화"인지 판단할 때 쓴다. */
    val endedAt: Long? = null,
) {
    /** 이름을 모르면 자동화 중 통화 기록 첫 항목에서 읽는다. */
    val needsNameFromCallLog: Boolean get() = isTest || contactName == UNKNOWN_CONTACT

    companion object {
        const val UNKNOWN_CONTACT = "상대방"

        fun test() = CallInfo(
            contactName = UNKNOWN_CONTACT,
            callTime = null,
            durationText = null,
            audioFileName = null,
            isTest = true,
        )
    }
}

/**
 * 상태 전이를 한곳에서 검증한다. 허용되지 않은 전이는 거부하고 로그를 남긴다.
 * 어느 상태에서든 IDLE로의 리셋은 항상 허용한다([reset]).
 */
object BotStateStore {

    private const val TAG = "BotState"

    private val allowed: Map<BotState, Set<BotState>> = mapOf(
        // IDLE → OPEN_CALL_LOG: 대기 목록에서 꺼내 바로 실행
        BotState.IDLE to setOf(BotState.PROMPT_SHOWN, BotState.OPEN_CALL_LOG),
        BotState.PROMPT_SHOWN to setOf(BotState.OPEN_CALL_LOG),
        BotState.OPEN_CALL_LOG to setOf(BotState.TRIGGER_TRANSCRIBE),
        BotState.TRIGGER_TRANSCRIBE to setOf(BotState.WAIT_AND_SCRAPE),
        BotState.WAIT_AND_SCRAPE to setOf(BotState.EXPORT_AND_EXIT),
        BotState.EXPORT_AND_EXIT to emptySet(),
    )

    private val _state = MutableStateFlow(BotState.IDLE)
    val state: StateFlow<BotState> = _state.asStateFlow()

    /** 미니 필에 보여줄 진행 문구 */
    private val _progress = MutableStateFlow("")
    val progress: StateFlow<String> = _progress.asStateFlow()

    /** 설정 화면에 보여줄 마지막 실행 결과 */
    private val _lastResult = MutableStateFlow<String?>(null)
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    @Volatile
    var currentCall: CallInfo? = null
        private set

    @Volatile
    private var stateSince: Long = System.currentTimeMillis()

    /**
     * 새 통화가 끝났을 때 이전 상태가 남아 있으면 정리한다. 정리했으면 그 이유를 돌려준다.
     *  - PROMPT_SHOWN: 이전 카드는 새 통화로 대체한다(카드가 사라졌는데 상태만 남은 경우 포함).
     *  - 자동화 단계: 3분 넘게 머물러 있으면 멈춘 것으로 보고 초기화한다.
     */
    @Synchronized
    fun clearStaleForNewCall(): String? {
        val state = _state.value
        val age = System.currentTimeMillis() - stateSince
        val reason = when {
            state == BotState.IDLE -> null
            state == BotState.PROMPT_SHOWN -> "이전 카드(PROMPT_SHOWN)를 새 통화로 대체"
            age > STALE_MS -> "${state}에 ${age / 1000}초 멈춰 있어 초기화"
            else -> null
        }
        if (reason != null) reset(reason)
        return reason
    }

    private const val STALE_MS = 3 * 60 * 1000L

    /** 전이에 성공하면 true. */
    @Synchronized
    fun transition(to: BotState, call: CallInfo? = null): Boolean {
        val from = _state.value
        if (to == BotState.IDLE) {
            reset("transition to IDLE from $from")
            return true
        }
        if (to !in allowed.getValue(from)) {
            Log.w(TAG, "거부된 전이: $from -> $to")
            return false
        }
        if (call != null) currentCall = call
        _state.value = to
        stateSince = System.currentTimeMillis()
        Log.i(TAG, "$from -> $to")
        return true
    }

    @Synchronized
    fun updateMemo(memo: String?) {
        currentCall = currentCall?.copy(memo = memo?.trim()?.takeIf { it.isNotEmpty() })
    }

    fun setProgress(text: String) {
        _progress.value = text
    }

    fun setLastResult(text: String) {
        _lastResult.value = text
    }

    @Synchronized
    fun reset(reason: String) {
        Log.i(TAG, "${_state.value} -> IDLE ($reason)")
        currentCall = null
        _progress.value = ""
        _state.value = BotState.IDLE
        stateSince = System.currentTimeMillis()
    }
}

/** 제스처 탭 순간에 오버레이가 터치를 가로채지 않도록 잠시 통과시키는 신호. */
object OverlayBus {
    val touchPassthrough = MutableStateFlow(false)
}
