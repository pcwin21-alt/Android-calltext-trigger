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
        BotState.IDLE to setOf(BotState.PROMPT_SHOWN),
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
    }
}

/** 제스처 탭 순간에 오버레이가 터치를 가로채지 않도록 잠시 통과시키는 신호. */
object OverlayBus {
    val touchPassthrough = MutableStateFlow(false)
}
