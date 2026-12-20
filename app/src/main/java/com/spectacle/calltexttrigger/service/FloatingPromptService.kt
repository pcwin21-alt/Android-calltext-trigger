package com.spectacle.calltexttrigger.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.spectacle.calltexttrigger.R
import com.spectacle.calltexttrigger.config.BotTimings
import com.spectacle.calltexttrigger.core.BotState
import com.spectacle.calltexttrigger.core.BotStateStore
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.OverlayBus
import com.spectacle.calltexttrigger.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import kotlin.math.min

/**
 * WindowManager 오버레이 3종을 관리한다.
 *  - 프롬프트 카드: "{상대방} 통화를 전사할까요?" + 메모 입력 + [아니오]/[예, 전사·저장]
 *  - 미니 필: 자동화 진행 상태 + [중단]
 *  - 덤프 버튼: 현재 화면 UI 트리를 파일로 저장(키워드 보정용)
 *
 * 폴드 접기/펴기로 화면 폭이 바뀌면 카드 폭을 다시 계산한다.
 */
class FloatingPromptService : Service() {

    private lateinit var wm: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ui: Context by lazy { ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_DayNight) }

    private var promptView: View? = null
    private var statusView: View? = null
    private var dumpView: View? = null
    private var countdownJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        scope.launch { BotStateStore.state.collect(::onBotState) }
        scope.launch {
            BotStateStore.progress.collect { text ->
                statusView?.findViewById<TextView>(R.id.status_text)?.text = text.ifBlank { "추출 중..." }
            }
        }
        scope.launch { OverlayBus.touchPassthrough.collect(::setPassthrough) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_PROMPT -> showPrompt(callFrom(intent))
            ACTION_SHOW_DUMP -> showDumpButton()
        }
        stopIfEmpty()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 폴드 접기/펴기: 커버 화면 ↔ 메인 화면 폭에 맞춰 카드 폭을 갱신
        promptView?.let { view ->
            val lp = view.layoutParams as WindowManager.LayoutParams
            lp.width = cardWidth()
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    override fun onDestroy() {
        // 카드가 사라지는데 상태만 PROMPT_SHOWN으로 남지 않게 한다(다음 통화를 막는 원인).
        if (BotStateStore.state.value == BotState.PROMPT_SHOWN) BotStateStore.reset("prompt service destroyed")
        removeView(promptView)
        removeView(statusView)
        removeView(dumpView)
        promptView = null
        statusView = null
        dumpView = null
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 상태 반영

    private fun onBotState(state: BotState) {
        when (state) {
            BotState.IDLE -> {
                removePrompt()
                removeView(statusView)
                statusView = null
                stopIfEmpty()
            }
            BotState.PROMPT_SHOWN -> Unit
            else -> {
                removePrompt()
                showStatus()
            }
        }
    }

    // ------------------------------------------------------------------ 프롬프트 카드

    @SuppressLint("ClickableViewAccessibility")
    private fun showPrompt(call: CallInfo) {
        if (!Settings.canDrawOverlays(this)) {
            EventLog.add(this, "카드 실패: '다른 앱 위에 표시' 권한 없음 → 알림으로 대체")
            toast("'다른 앱 위에 표시' 권한이 없어 카드를 띄울 수 없습니다.")
            NotificationHelper.notifyPrompt(this, call)
            return
        }
        if (BotStateStore.state.value == BotState.PROMPT_SHOWN && promptView == null) {
            // 화면에 카드가 없는데 상태만 남아 있으면 정리하고 새로 띄운다.
            EventLog.add(this, "화면에 없는 이전 카드 상태를 정리")
            BotStateStore.reset("stale prompt state")
        }
        if (!BotStateStore.transition(BotState.PROMPT_SHOWN, call)) {
            EventLog.add(this, "카드 건너뜀: 이미 진행 중(${BotStateStore.state.value})")
            toast("이미 진행 중인 작업이 있습니다.")
            return
        }
        NotificationHelper.cancelPrompt(this)
        removePrompt()

        val view = LayoutInflater.from(ui).inflate(R.layout.overlay_prompt, null)
        view.findViewById<TextView>(R.id.prompt_title).text = promptTitle(call)
        val countdown = view.findViewById<TextView>(R.id.prompt_countdown)
        val memo = view.findViewById<EditText>(R.id.prompt_memo)

        // 메모 칸을 누르는 순간: 창을 포커스 가능하게 바꿔 키보드를 띄우고, 자동 소멸을 멈추고, 카드를 위로 올린다.
        memo.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) enableTyping(view, memo, countdown)
            false
        }
        view.findViewById<Button>(R.id.prompt_dismiss).setOnClickListener {
            hideKeyboard(memo)
            BotStateStore.reset("prompt dismissed")
        }
        view.findViewById<Button>(R.id.prompt_confirm).setOnClickListener {
            hideKeyboard(memo)
            onConfirm(memo.text?.toString())
        }

        val params = overlayParams(cardWidth(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, dp(96))
        if (!addOverlay(view, params)) {
            EventLog.add(this, "플로팅 카드 표시 실패 → 알림으로 대체")
            BotStateStore.reset("overlay add failed")
            NotificationHelper.notifyPrompt(this, call)
            return
        }
        promptView = view
        EventLog.add(this, "플로팅 카드 표시")

        countdownJob?.cancel()
        countdownJob = scope.launch {
            val total = (BotTimings.PROMPT_TIMEOUT_MS / 1000).toInt()
            for (s in total downTo 1) {
                countdown.text = "${s}초 뒤 자동으로 닫힘 · 메모를 쓰기 시작하면 멈춥니다"
                delay(1_000)
            }
            if (BotStateStore.state.value == BotState.PROMPT_SHOWN) {
                EventLog.add(this@FloatingPromptService, "카드 15초 무응답으로 닫힘")
                BotStateStore.reset("prompt timeout")
            }
        }
    }

    private fun enableTyping(card: View, memo: EditText, countdown: TextView) {
        if (countdownJob?.isActive == true) {
            countdownJob?.cancel()
            countdown.text = "메모 입력 중 · 자동으로 닫히지 않습니다"
        }
        val lp = card.layoutParams as WindowManager.LayoutParams
        if (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL // 키보드에 가리지 않게 위로
            lp.y = dp(48)
            runCatching { wm.updateViewLayout(card, lp) }
            memo.post {
                memo.requestFocus()
                getSystemService(InputMethodManager::class.java)?.showSoftInput(memo, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideKeyboard(memo: EditText) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(memo.windowToken, 0)
    }

    private fun onConfirm(memoText: String?) {
        countdownJob?.cancel()
        BotStateStore.updateMemo(memoText)
        val bot = TranscriptBotService.instance
        if (bot == null) {
            toast("접근성 서비스가 꺼져 있습니다. 앱 설정에서 켜 주세요.")
            BotStateStore.setLastResult("실패: 접근성 서비스 미연결")
            BotStateStore.reset("no accessibility")
            return
        }
        if (!BotStateStore.transition(BotState.OPEN_CALL_LOG)) return
        if (!bot.startRun()) BotStateStore.reset("bot busy")
    }

    private fun removePrompt() {
        countdownJob?.cancel()
        removeView(promptView)
        promptView = null
    }

    private fun promptTitle(call: CallInfo): String = when {
        call.isTest -> "가장 최근 통화를 전사할까요? (테스트)"
        call.contactName == CallInfo.UNKNOWN_CONTACT -> "방금 끝난 통화를 전사할까요?"
        call.durationText != null -> "${call.contactName} (${call.durationText}) 통화를 전사할까요?"
        else -> "${call.contactName} 통화를 전사할까요?"
    }

    // ------------------------------------------------------------------ 미니 필

    private fun showStatus() {
        if (statusView != null) return
        val view = LayoutInflater.from(ui).inflate(R.layout.overlay_status, null)
        view.findViewById<TextView>(R.id.status_text).text = BotStateStore.progress.value.ifBlank { "추출 중..." }
        view.findViewById<Button>(R.id.status_stop).setOnClickListener {
            BotStateStore.setLastResult("사용자가 중단함")
            BotStateStore.reset("user stop")
            toast("전사를 중단했습니다.")
        }
        // 화면 상단 가운데(전화 앱의 뒤로가기·메뉴 버튼과 겹치지 않는 위치)
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            dp(36),
        )
        if (addOverlay(view, params)) statusView = view
    }

    // ------------------------------------------------------------------ 덤프 버튼

    private fun showDumpButton() {
        if (dumpView != null) return
        if (!Settings.canDrawOverlays(this)) {
            toast("'다른 앱 위에 표시' 권한이 필요합니다.")
            return
        }
        val view = LayoutInflater.from(ui).inflate(R.layout.overlay_dump, null)
        view.findViewById<Button>(R.id.dump_capture).setOnClickListener {
            val bot = TranscriptBotService.instance
            if (bot == null) {
                toast("접근성 서비스가 연결되지 않았습니다.")
                return@setOnClickListener
            }
            scope.launch { toast(bot.dumpToFolder()) }
        }
        view.findViewById<Button>(R.id.dump_close).setOnClickListener {
            removeView(dumpView)
            dumpView = null
            stopIfEmpty()
        }
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL,
            0,
        )
        if (addOverlay(view, params)) {
            dumpView = view
            toast("덤프할 화면(삼성 전화 앱)으로 이동한 뒤 [UI 덤프]를 누르세요.")
        }
    }

    // ------------------------------------------------------------------ 공통

    private fun overlayParams(width: Int, gravity: Int, y: Int) = WindowManager.LayoutParams(
        width,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        this.gravity = gravity
        this.y = y
    }

    private fun cardWidth(): Int {
        val screenWidth = wm.currentWindowMetrics.bounds.width()
        return min(screenWidth - dp(24), dp(460))
    }

    private fun addOverlay(view: View, params: WindowManager.LayoutParams): Boolean =
        runCatching { wm.addView(view, params) }
            .onFailure { toast("오버레이를 띄우지 못했습니다: ${it.message}") }
            .isSuccess

    private fun removeView(view: View?) {
        if (view != null) runCatching { wm.removeView(view) }
    }

    /** 제스처 탭 순간 오버레이가 터치를 가로채지 않도록 통과시킨다. */
    private fun setPassthrough(on: Boolean) {
        listOfNotNull(promptView, statusView, dumpView).forEach { view ->
            val lp = view.layoutParams as? WindowManager.LayoutParams ?: return@forEach
            lp.flags = if (on) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }

    private fun stopIfEmpty() {
        if (promptView == null && statusView == null && dumpView == null) stopSelf()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val ACTION_SHOW_PROMPT = "com.spectacle.calltexttrigger.SHOW_PROMPT"
        const val ACTION_SHOW_DUMP = "com.spectacle.calltexttrigger.SHOW_DUMP"

        private const val EXTRA_NAME = "contact_name"
        private const val EXTRA_TIME = "call_time"
        private const val EXTRA_DURATION = "duration"
        private const val EXTRA_AUDIO = "audio_file"
        private const val EXTRA_TEST = "is_test"

        fun promptIntent(context: Context, call: CallInfo): Intent =
            Intent(context, FloatingPromptService::class.java)
                .setAction(ACTION_SHOW_PROMPT)
                .putExtra(EXTRA_NAME, call.contactName)
                .putExtra(EXTRA_TIME, call.callTime?.toString())
                .putExtra(EXTRA_DURATION, call.durationText)
                .putExtra(EXTRA_AUDIO, call.audioFileName)
                .putExtra(EXTRA_TEST, call.isTest)

        fun dumpIntent(context: Context): Intent =
            Intent(context, FloatingPromptService::class.java).setAction(ACTION_SHOW_DUMP)

        private fun callFrom(intent: Intent) = CallInfo(
            contactName = intent.getStringExtra(EXTRA_NAME) ?: CallInfo.UNKNOWN_CONTACT,
            callTime = intent.getStringExtra(EXTRA_TIME)?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() },
            durationText = intent.getStringExtra(EXTRA_DURATION),
            audioFileName = intent.getStringExtra(EXTRA_AUDIO),
            isTest = intent.getBooleanExtra(EXTRA_TEST, false),
        )
    }
}
