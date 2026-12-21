package com.spectacle.calltexttrigger.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.CallLog
import android.telecom.TelecomManager
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.spectacle.calltexttrigger.R
import com.spectacle.calltexttrigger.config.AppPreferences
import com.spectacle.calltexttrigger.config.AppSettings
import com.spectacle.calltexttrigger.config.BotTimings
import com.spectacle.calltexttrigger.config.UiKeywords
import com.spectacle.calltexttrigger.core.AutomationException
import com.spectacle.calltexttrigger.core.BotState
import com.spectacle.calltexttrigger.core.BotStateStore
import com.spectacle.calltexttrigger.core.CallEntryMatcher
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.FailKind
import com.spectacle.calltexttrigger.core.OverlayBus
import com.spectacle.calltexttrigger.core.QueueJob
import com.spectacle.calltexttrigger.core.TranscriptLine
import com.spectacle.calltexttrigger.core.TranscriptLogic
import com.spectacle.calltexttrigger.core.TranscriptQueue
import com.spectacle.calltexttrigger.core.TranscriptScraper
import com.spectacle.calltexttrigger.core.UiDumper
import com.spectacle.calltexttrigger.core.allText
import com.spectacle.calltexttrigger.core.boundsOnScreen
import com.spectacle.calltexttrigger.core.clickTarget
import com.spectacle.calltexttrigger.core.containsAnyText
import com.spectacle.calltexttrigger.core.descendants
import com.spectacle.calltexttrigger.core.entries
import com.spectacle.calltexttrigger.core.findByKeywords
import com.spectacle.calltexttrigger.core.isDangerous
import com.spectacle.calltexttrigger.core.label
import com.spectacle.calltexttrigger.core.largestList
import com.spectacle.calltexttrigger.core.textOnly
import com.spectacle.calltexttrigger.export.ExportRequest
import com.spectacle.calltexttrigger.export.ExportResult
import com.spectacle.calltexttrigger.export.FileExporter
import com.spectacle.calltexttrigger.util.NotificationHelper
import com.spectacle.calltexttrigger.util.PermissionChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * 삼성 전화 앱 자동화 엔진 + "양보형" 대기열 스케줄러.
 *
 * 통화 직후에는 아무것도 하지 않는다. [예]를 누른 통화는 TranscriptQueue에 쌓이고,
 * 이 서비스가 "사용자가 폰을 쓰지 않는 틈"(화면 켜짐·잠금 해제·통화 중 아님·5초 이상 터치/움직임 없음)을
 * 기다렸다가 3초 카운트다운 후 처리한다. 카운트다운이나 처리 중에 화면을 만지면 즉시 양보(중단·미룸)한다.
 */
class TranscriptBotService : AccessibilityService(), SensorEventListener {

    private data class RunOutcome(val export: ExportResult, val lineCount: Int)

    private enum class CountdownResult { START, DEFER_TOUCH, DEFER_LATER }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ui: Context by lazy { ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_DayNight) }
    private lateinit var wm: WindowManager

    private var runJob: Job? = null
    private var schedulerJob: Job? = null
    private var stateWatcher: Job? = null
    private var queueWatcher: Job? = null
    private var passthroughWatcher: Job? = null

    /** 마지막으로 사용자가 폰을 쓴 시각(uptime). 터치성 접근성 이벤트·화면 켜짐·잠금 해제·움직임으로 갱신. */
    @Volatile private var lastUserActivity = SystemClock.uptimeMillis()
    @Volatile private var lastMotion = 0L
    @Volatile private var gestureUntil = 0L
    @Volatile private var forceNow = false
    /** [지금 처리] 일괄 모드: 대기열이 빌 때까지 쉬는 틈을 기다리지 않고 연달아 처리한다. 만지면 풀린다. */
    @Volatile private var batchMode = false
    private var countdownSignal: CompletableDeferred<CountdownResult>? = null

    private var pillView: View? = null
    private var sensorOn = false
    private var lastAccel: FloatArray? = null
    private var receiverOn = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    countdownSignal?.complete(CountdownResult.DEFER_TOUCH)
                    yieldRun("화면 꺼짐")
                    updateSensor()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    markActivity()
                    updateSensor()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WindowManager::class.java)
        _connected.value = true
        EventLog.add(this, "접근성 서비스 연결됨")
        TranscriptQueue.load(this)

        stateWatcher?.cancel()
        stateWatcher = scope.launch {
            // [강제 초기화] 등으로 IDLE이 되면 진행 중인 자동화를 즉시 멈춘다.
            BotStateStore.state.collect { state ->
                if (state == BotState.IDLE) runJob?.takeIf { it.isActive }?.cancel(CancellationException("reset to IDLE"))
            }
        }
        queueWatcher?.cancel()
        queueWatcher = scope.launch {
            TranscriptQueue.jobs.collect { jobs ->
                NotificationHelper.updateQueue(this@TranscriptBotService, jobs.size)
                if (jobs.isNotEmpty()) ensureScheduler()
                updateSensor()
            }
        }
        passthroughWatcher?.cancel()
        passthroughWatcher = scope.launch { OverlayBus.touchPassthrough.collect(::setPillPassthrough) }

        if (!receiverOn) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverOn = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        // 화면 내용은 읽지 않는다. "사용자가 지금 폰을 만지고 있는가"만 본다.
        // 자동화 중에는 우리가 만든 이벤트와 구분할 수 없으므로 무시하고, 대신 필의 바깥 터치 감지를 쓴다.
        if (runJob?.isActive == true) return
        if (event.packageName?.toString() == packageName && pillView != null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            -> markActivity()
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        removePill()
        stopSensor()
        if (receiverOn) runCatching { unregisterReceiver(screenReceiver) }
        receiverOn = false
        scope.cancel()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) instance = null
        _connected.value = false
    }

    private fun markActivity() {
        lastUserActivity = SystemClock.uptimeMillis()
    }

    // ------------------------------------------------------------------ 진입점

    /** [예] 또는 테스트: 대기열에 넣는다. 실제 처리는 폰을 쓰지 않는 틈에 한다. */
    fun enqueue(call: CallInfo, callEndAt: Long) {
        TranscriptQueue.add(this, QueueJob.from(call, callEndAt))
        markActivity() // 방금 버튼을 눌렀으니 여기서부터 다시 잰다
        ensureScheduler()
    }

    /** 알림·앱의 [지금 처리]: 쉬는 틈을 기다리지 않고 바로 카운트다운을 시작한다(만지면 여전히 양보). */
    fun processNow() {
        val jobs = TranscriptQueue.jobs.value
        if (jobs.isEmpty()) return
        jobs.forEach { if (it.nextAttemptAt > System.currentTimeMillis()) TranscriptQueue.update(this, it.copy(nextAttemptAt = 0)) }
        forceNow = true
        batchMode = true
        EventLog.add(this, "일괄 처리 시작: ${jobs.size}건")
        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        ensureScheduler()
    }

    /** 현재 화면 UI 트리를 Logcat과 저장 폴더/_debug에 남긴다. 반환값은 사용자에게 보여줄 문구. */
    suspend fun dumpToFolder(): String {
        val text = UiDumper.dump(this)
        UiDumper.logChunks(text)
        val folder = AppPreferences.get(this).current.saveFolderUri
            ?: return "저장 폴더가 없어 Logcat에만 기록했습니다."
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        return try {
            val result = withContext(Dispatchers.IO) {
                FileExporter.writeDebug(this@TranscriptBotService, folder, "ui_dump_$stamp", text)
            }
            "UI 덤프 저장: ${FileExporter.DEBUG_DIR}/${result.displayName}"
        } catch (e: IOException) {
            "덤프 저장 실패: ${e.message}"
        }
    }

    // ------------------------------------------------------------------ 스케줄러

    private fun ensureScheduler() {
        if (schedulerJob?.isActive == true) return
        schedulerJob = scope.launch {
            while (isActive && TranscriptQueue.jobs.value.isNotEmpty()) {
                delay(TICK_MS)
                if (runJob?.isActive == true || blockedReason() != null) continue
                val job = TranscriptQueue.nextReady(this@TranscriptBotService)
                if (job == null) {
                    endBatch()
                    continue
                }
                runCycle(job)
            }
            endBatch()
        }
    }

    /** 지금 시작하면 안 되는 이유. null이면 시작 가능. */
    private fun blockedReason(): String? {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val now = SystemClock.uptimeMillis()
        return when {
            power?.isInteractive != true -> "화면 꺼짐"
            keyguard?.isKeyguardLocked == true -> "잠금 상태"
            BotStateStore.state.value != BotState.IDLE -> "다른 작업 중"
            isInCall() -> "통화 중"
            AppPreferences.get(this).current.saveFolderUri == null -> "저장 폴더 없음"
            forceNow || batchMode -> null
            now - lastUserActivity < IDLE_MS -> "사용 중"
            sensorOn && now - lastMotion < IDLE_MS -> "움직이는 중"
            // 가속도 센서가 없으면 터치 기준만 쓰되 더 오래 기다린다.
            !sensorOn && now - lastUserActivity < IDLE_NO_SENSOR_MS -> "사용 중"
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun isInCall(): Boolean {
        if (!PermissionChecker.isGranted(this, Manifest.permission.READ_PHONE_STATE)) return false
        return runCatching { getSystemService(TelecomManager::class.java)?.isInCall == true }.getOrDefault(false)
    }

    private fun endBatch() {
        if (batchMode) EventLog.add(this, "일괄 처리 끝 (남은 대기 ${TranscriptQueue.jobs.value.size}건)")
        batchMode = false
        forceNow = false
        removePill()
    }

    private suspend fun runCycle(job: QueueJob) {
        val forced = forceNow || batchMode
        forceNow = false
        when (countdown(job, if (forced) 1 else COUNTDOWN_SECONDS)) {
            CountdownResult.DEFER_TOUCH -> {
                batchMode = false
                removePill()
                markActivity()
                EventLog.add(this, "전사 대기: 화면을 만져서 미룸")
                return
            }
            CountdownResult.DEFER_LATER -> {
                batchMode = false
                removePill()
                markActivity()
                deferAll(LATER_MS)
                EventLog.add(this, "전사 대기: [미루기] → ${LATER_MS / 60_000}분 뒤")
                return
            }
            CountdownResult.START -> Unit
        }
        if (!BotStateStore.transition(BotState.OPEN_CALL_LOG, job.toCallInfo())) {
            removePill()
            return
        }
        showPill(running = true)
        val settings = AppPreferences.get(this).current
        val child = scope.launch { runAndRecord(job, settings) }
        runJob = child
        child.join()
        // 일괄 모드에서는 필을 남겨 화면이 꺼지지 않게 하고 바로 다음 건으로 넘어간다.
        if (!batchMode) removePill()
        markActivity()
    }

    private suspend fun runAndRecord(job: QueueJob, settings: AppSettings) {
        try {
            EventLog.add(this, "전사 시작: ${job.label()}")
            val outcome = runAutomation(settings, job)
            TranscriptQueue.remove(this, job.id)
            job.audioFileName?.let { TranscriptQueue.markDone(this, it) }
            NotificationHelper.notifySuccess(this, outcome.export, outcome.lineCount)
            toast("저장 완료: ${outcome.export.displayName}")
            BotStateStore.setLastResult("성공: ${outcome.export.displayName} (${outcome.lineCount}줄)")
            EventLog.add(this, "전사 저장 성공 (${outcome.lineCount}줄)")
            BotStateStore.reset("done")
        } catch (e: AutomationException) {
            onJobFailed(job, e)
        } catch (e: CancellationException) {
            // 사용자 터치(양보)·화면 꺼짐·[중단]: 시도 횟수에 넣지 않고 나중에 다시 한다.
            val reason = yieldReason ?: "중단됨"
            yieldReason = null
            TranscriptQueue.update(this, job.copy(nextAttemptAt = System.currentTimeMillis() + yieldDelay, lastError = reason))
            yieldDelay = YIELD_MS
            BotStateStore.setLastResult("미룸: $reason")
            EventLog.add(this, "전사 미룸: $reason")
            BotStateStore.reset("yield")
        } catch (e: Exception) {
            Log.e(TAG, "unexpected", e)
            onJobFailed(job, AutomationException(FailKind.ERROR, "예상하지 못한 오류: ${e.message}"))
        }
    }

    @Volatile private var yieldReason: String? = null
    @Volatile private var yieldDelay: Long = YIELD_MS

    /** 진행 중인 자동화를 화면은 그대로 둔 채 멈춘다. */
    private fun yieldRun(reason: String, delayMs: Long = YIELD_MS) {
        val job = runJob ?: return
        if (!job.isActive) return
        yieldReason = reason
        yieldDelay = delayMs
        batchMode = false
        job.cancel(CancellationException(reason))
    }

    private fun onJobFailed(job: QueueJob, e: AutomationException) {
        val message = e.message ?: "실패"
        Log.w(TAG, "automation failed: ${e.kind} $message")
        val now = System.currentTimeMillis()
        val next: QueueJob? = when (e.kind) {
            FailKind.LEFT, FailKind.YIELD -> job.copy(nextAttemptAt = now + YIELD_MS, lastError = message)
            FailKind.TIMEOUT -> job.copy(attempts = job.attempts + 1, nextAttemptAt = now + TIMEOUT_RETRY_MS, lastError = message)
            FailKind.NOT_FOUND, FailKind.ERROR -> job.copy(attempts = job.attempts + 1, nextAttemptAt = now + RETRY_MS, lastError = message)
        }
        BotStateStore.setLastResult("실패(${e.kind}): $message")
        if (next != null && next.attempts >= MAX_ATTEMPTS) {
            TranscriptQueue.remove(this, job.id)
            EventLog.add(this, "전사 포기(${MAX_ATTEMPTS}회 실패): ${job.label()} – $message")
            NotificationHelper.notifyFailure(this, "${job.label()}: ${MAX_ATTEMPTS}회 시도했지만 실패했습니다. $message")
            toast(message)
        } else if (next != null) {
            TranscriptQueue.update(this, next)
            EventLog.add(this, "전사 실패(${e.kind}), 나중에 다시 시도: $message")
            if (e.kind == FailKind.TIMEOUT) NotificationHelper.notifyTimeout(this, message)
        }
        BotStateStore.reset("failure ${e.kind}")
    }

    private fun deferAll(ms: Long) {
        val at = System.currentTimeMillis() + ms
        TranscriptQueue.jobs.value.forEach { TranscriptQueue.update(this, it.copy(nextAttemptAt = maxOf(it.nextAttemptAt, at))) }
    }

    // ------------------------------------------------------------------ 카운트다운·진행 필

    private suspend fun countdown(job: QueueJob, seconds: Int): CountdownResult {
        val signal = CompletableDeferred<CountdownResult>()
        countdownSignal = signal
        try {
            showPill(running = false)
            val waiting = TranscriptQueue.jobs.value.size
            val more = if (waiting > 1) " 외 ${waiting - 1}건" else ""
            val activityAtStart = lastUserActivity
            for (s in seconds downTo 1) {
                if (lastUserActivity != activityAtStart) return CountdownResult.DEFER_TOUCH
                val head = if (batchMode) "일괄 처리 · " else ""
                setPillText("$head${s}초 후 전사: ${job.label()}$more · 화면을 만지면 미룹니다")
                val result = withTimeoutOrNull(1_000) { signal.await() }
                if (result != null) return result
            }
            return CountdownResult.START
        } finally {
            countdownSignal = null
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showPill(running: Boolean) {
        val view = pillView ?: LayoutInflater.from(ui).inflate(R.layout.overlay_status, null).also { v ->
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(36)
            }
            v.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) onOutsideTouch()
                false
            }
            if (runCatching { wm.addView(v, params) }.isFailure) {
                Log.w(TAG, "pill overlay failed")
                return
            }
            pillView = v
        }
        val primary = view.findViewById<Button>(R.id.status_primary)
        val stop = view.findViewById<Button>(R.id.status_stop)
        if (running) {
            primary.visibility = View.GONE
            stop.text = getString(R.string.status_stop)
            stop.setOnClickListener {
                EventLog.add(this, "사용자가 [중단]")
                yieldRun("사용자가 중단함", LATER_MS)
            }
            setPillText(BotStateStore.progress.value.ifBlank { "전사 진행 중" } + " · 만지면 멈춤")
            progressWatcher?.cancel()
            progressWatcher = scope.launch {
                BotStateStore.progress.collect { text ->
                    if (text.isNotBlank()) setPillText("$text · 만지면 멈춤")
                }
            }
        } else {
            progressWatcher?.cancel()
            primary.visibility = View.VISIBLE
            primary.setOnClickListener { countdownSignal?.complete(CountdownResult.START) }
            stop.text = getString(R.string.status_later)
            stop.setOnClickListener { countdownSignal?.complete(CountdownResult.DEFER_LATER) }
        }
    }

    private var progressWatcher: Job? = null

    private fun setPillText(text: String) {
        pillView?.findViewById<TextView>(R.id.status_text)?.text = text
    }

    private fun removePill() {
        progressWatcher?.cancel()
        pillView?.let { runCatching { wm.removeView(it) } }
        pillView = null
    }

    /** 필 바깥 어딘가를 사용자가 눌렀다. 우리 제스처 탭이면 무시한다. */
    private fun onOutsideTouch() {
        if (SystemClock.uptimeMillis() < gestureUntil || OverlayBus.touchPassthrough.value) return
        markActivity()
        countdownSignal?.complete(CountdownResult.DEFER_TOUCH)
        yieldRun("사용자 터치로 미룸")
    }

    private fun setPillPassthrough(on: Boolean) {
        val view = pillView ?: return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        lp.flags = if (on) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        runCatching { wm.updateViewLayout(view, lp) }
    }

    // ------------------------------------------------------------------ 움직임 감지(가속도)

    private fun updateSensor() {
        val want = TranscriptQueue.jobs.value.isNotEmpty() &&
            getSystemService(PowerManager::class.java)?.isInteractive == true
        if (want && !sensorOn) {
            val sm = getSystemService(SensorManager::class.java)
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            sensorOn = accel != null && sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL)
            lastAccel = null
            lastMotion = SystemClock.uptimeMillis()
        } else if (!want && sensorOn) {
            stopSensor()
        }
    }

    private fun stopSensor() {
        if (sensorOn) getSystemService(SensorManager::class.java)?.unregisterListener(this)
        sensorOn = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        val prev = lastAccel
        lastAccel = floatArrayOf(v[0], v[1], v[2])
        if (prev == null) return
        val d = sqrt(sq(v[0] - prev[0]) + sq(v[1] - prev[1]) + sq(v[2] - prev[2]))
        if (d > MOTION_THRESHOLD) lastMotion = SystemClock.uptimeMillis()
    }

    private fun sq(x: Float) = x * x

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ------------------------------------------------------------------ 자동화 본체

    private suspend fun runAutomation(settings: AppSettings, job: QueueJob): RunOutcome = coroutineScope {
        val kw = settings.keywords
        val allowed = kw.allowedPackages.toSet()
        val folder = settings.saveFolderUri
            ?: throw AutomationException(FailKind.ERROR, "저장 폴더가 설정되지 않았습니다.")

        var armed = false
        val guard = launch {
            while (isActive) {
                delay(GUARD_INTERVAL_MS)
                val fg = foregroundPackage() ?: continue
                when {
                    fg in allowed -> armed = true
                    fg == packageName -> Unit
                    armed -> throw AutomationException(
                        FailKind.LEFT,
                        "다른 앱($fg)으로 화면이 바뀌어 멈췄습니다. 전사 화면이 이 앱에서 열리는 것이라면 설정의 '허용 패키지'에 추가하세요.",
                    )
                }
            }
        }

        try {
            // 1) OPEN_CALL_LOG ------------------------------------------------
            progress("통화 기록 여는 중")
            launchCallLog()
            waitFor(8_000, "삼성 전화 앱이 열리지 않았습니다.") { appRoot(allowed) }
            armed = true
            delay(700)
            appRoot(allowed)?.findByKeywords(kw.callLogTab)?.let { tab ->
                try {
                    click(tab)
                    delay(700)
                } catch (e: AutomationException) {
                    Log.w(TAG, "최근 기록 탭 클릭 실패: ${e.message}")
                }
            }
            val list = waitFor(5_000, "통화 기록 목록을 찾지 못했습니다. [UI 덤프]로 화면 구조를 확인하세요.") {
                appRoot(allowed)?.largestList()
            }
            var up = 0
            while (up++ < 30 && list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) delay(200)
            if (up > 1) delay(400)
            progress("이 통화 찾는 중")
            val entry = findEntry(job, allowed)
            val entryName = entry.descendants(200).firstNotNullOfOrNull { it.textOnly() }
            clickEntry(entry)
            delay(1_000)
            reachTranscriptScreen(kw, allowed)

            // 2) TRIGGER_TRANSCRIBE -------------------------------------------
            advance(BotState.TRIGGER_TRANSCRIBE)
            progress("텍스트 변환 요청 중")
            var clickedWindow: Int? = null
            val buttonDeadline = SystemClock.uptimeMillis() + 3_000
            while (SystemClock.uptimeMillis() < buttonDeadline) {
                val button = appRoot(allowed)?.findByKeywords(kw.startTranscribeButton)
                if (button != null) {
                    clickedWindow = button.windowId
                    click(button)
                    delay(1_000)
                    break
                }
                delay(300)
            }

            // 3) WAIT_AND_SCRAPE ----------------------------------------------
            advance(BotState.WAIT_AND_SCRAPE)
            waitForTranscript(kw, allowed, clickedWindow)
            val lines = scrapeAll(allowed)
            if (lines.isEmpty()) {
                throw AutomationException(FailKind.NOT_FOUND, "전사 텍스트를 읽지 못했습니다. [UI 덤프]로 전사 화면 구조를 확인하세요.")
            }

            // 4) EXPORT_AND_EXIT ----------------------------------------------
            advance(BotState.EXPORT_AND_EXIT)
            progress("파일 저장 중")
            guard.cancel() // 이제부터 전화 앱을 떠나는 것은 정상 동작
            val contact = job.takeIf { it.hasKnownName }?.contactName ?: entryName ?: CallInfo.UNKNOWN_CONTACT
            val request = ExportRequest(
                contactName = contact,
                callTime = job.callTime ?: LocalDateTime.now(),
                durationText = job.durationText,
                audioFileName = job.audioFileName,
                memo = job.memo,
                lines = lines,
                format = settings.exportFormat,
            )
            val export = try {
                withContext(Dispatchers.IO) { FileExporter.write(this@TranscriptBotService, folder, request) }
            } catch (e: IOException) {
                throw AutomationException(FailKind.ERROR, e.message ?: "파일 저장 실패")
            }
            leaveDialer(allowed)
            RunOutcome(export, lines.size)
        } finally {
            guard.cancel()
        }
    }

    /**
     * 대기열 작업에 해당하는 통화 기록 항목을 찾는다. 엉뚱한 통화를 저장하지 않는 것이 우선.
     *  - 테스트: 첫 항목
     *  - 이름을 아는 통화: 이름과 시간이 모두 맞는 항목. 이름만 맞는 항목은 "가장 최근 통화"일 때만
     *    (같은 사람과의 예전 통화를 잘못 고르지 않기 위해)
     *  - 이름을 모르는 통화: 시간이 맞는 항목, 없으면 "가장 최근 통화"일 때만 첫 항목
     */
    private suspend fun findEntry(job: QueueJob, allowed: Set<String>): AccessibilityNodeInfo {
        val minHeight = dp(40)
        if (job.isTest) {
            return appRoot(allowed)?.largestList()?.entries(minHeight)?.firstOrNull()
                ?: throw AutomationException(FailKind.NOT_FOUND, "통화 기록의 첫 항목을 찾지 못했습니다.")
        }
        val keys = CallEntryMatcher.timeKeys(job.callTime)
        val name = job.contactName.takeIf { job.hasKnownName }
        val latest = TranscriptQueue.isLatestCall(this, job)
        var firstOnTop: AccessibilityNodeInfo? = null
        for (page in 0 until ENTRY_PAGES) {
            val list = appRoot(allowed)?.largestList() ?: break
            val entries = list.entries(minHeight)
            if (page == 0) firstOnTop = entries.firstOrNull()
            val scored = entries.map { it to CallEntryMatcher.score(it.allText(), name, keys) }
            val best = if (name != null) {
                scored.firstOrNull { it.second.name && it.second.time }?.first
                    ?: scored.firstOrNull { it.second.name }?.first?.takeIf { latest && page == 0 }
            } else {
                scored.firstOrNull { it.second.time }?.first
            }
            if (best != null) return best
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
            delay(BotTimings.SCROLL_SETTLE_MS)
        }
        if (name == null && latest) {
            // 스크롤했으면 다시 맨 위로
            appRoot(allowed)?.largestList()?.let { l ->
                var n = 0
                while (n++ < 10 && l.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) delay(200)
            }
            delay(300)
            appRoot(allowed)?.largestList()?.entries(minHeight)?.firstOrNull()?.let { return it }
            firstOnTop?.let { return it }
        }
        throw AutomationException(
            FailKind.NOT_FOUND,
            "통화 기록에서 '${job.label()}' 항목을 찾지 못했습니다. 이름·시간 표시가 예상과 다를 수 있습니다([UI 덤프]로 확인).",
        )
    }

    /** 첫 항목을 누른 뒤 "통화 녹음 및 텍스트 보기"(또는 이미 열린 전사 화면)에 도달한다. */
    private suspend fun reachTranscriptScreen(kw: UiKeywords, allowed: Set<String>) {
        var detailClicked = false
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = appRoot(allowed)
            if (root != null) {
                val open = root.findByKeywords(kw.openTranscriptButton)
                if (open != null) {
                    click(open)
                    delay(1_200)
                    return
                }
                if (root.findByKeywords(kw.startTranscribeButton) != null) return
                if (!detailClicked) {
                    root.findByKeywords(kw.callDetailButton)?.let {
                        click(it)
                        detailClicked = true
                        delay(1_000)
                    }
                }
            }
            delay(400)
        }
        throw AutomationException(
            FailKind.NOT_FOUND,
            "'${kw.openTranscriptButton.first()}' 버튼을 찾지 못했습니다. 가장 최근 통화에 녹음이 없거나 버튼 문구가 다를 수 있습니다. [UI 덤프]로 확인하세요.",
        )
    }

    private suspend fun waitForTranscript(kw: UiKeywords, allowed: Set<String>, clickedWindow: Int?) {
        val start = SystemClock.uptimeMillis()
        var lastWindow = clickedWindow
        var lastCount = -1
        while (true) {
            val elapsed = SystemClock.uptimeMillis() - start
            val root = appRoot(allowed)
            val button = root?.findByKeywords(kw.startTranscribeButton)
            if (elapsed > BotTimings.TRANSCRIBE_TIMEOUT_MS) {
                val extra = if (button != null) " ('${button.label()}' 버튼이 계속 보입니다. 키워드를 확인하세요.)" else ""
                throw AutomationException(FailKind.TIMEOUT, "전사가 길어지고 있습니다. 완료 후 다시 시도하세요.$extra")
            }
            progress("전사 대기 중 (${elapsed / 1000}초)")
            if (root != null) {
                // 처음 보는 변환 버튼이거나, 새 창(언어 선택 등 확인 대화상자)의 버튼이면 누른다.
                if (button != null && button.windowId != lastWindow) {
                    lastWindow = button.windowId
                    click(button)
                    delay(1_000)
                    continue
                }
                val loading = root.containsAnyText(kw.transcribingHints)
                val count = root.largestList()?.let { TranscriptScraper.readPage(it).size } ?: 0
                val buttonGone = button == null || lastWindow == null
                if (!loading && buttonGone && count > 0) {
                    if (count == lastCount) return
                    lastCount = count
                } else {
                    lastCount = -1
                }
            }
            delay(BotTimings.TRANSCRIBE_POLL_INTERVAL_MS)
        }
    }

    private suspend fun scrapeAll(allowed: Set<String>): List<TranscriptLine> {
        progress("텍스트 수집 중")
        appRoot(allowed)?.largestList()?.let { container ->
            var n = 0
            while (n++ < 40 && container.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) delay(250)
        }
        delay(BotTimings.SCROLL_SETTLE_MS)
        var lines = emptyList<TranscriptLine>()
        var stalls = 0
        for (page in 0 until MAX_PAGES) {
            val container = appRoot(allowed)?.largestList() ?: break
            val before = lines.size
            lines = TranscriptLogic.merge(lines, TranscriptScraper.readPage(container))
            progress("텍스트 수집 중 (${lines.size}줄)")
            stalls = if (page > 0 && lines.size == before) stalls + 1 else 0
            if (stalls >= 2) break
            if (!container.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
            delay(BotTimings.SCROLL_SETTLE_MS)
        }
        return lines
    }

    // ------------------------------------------------------------------ 화면 조작

    private fun launchCallLog() {
        val base = Intent(Intent.ACTION_VIEW)
            .setType(CallLog.Calls.CONTENT_TYPE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val launched = runCatching { startActivity(Intent(base).setPackage(SAMSUNG_DIALER)) }.isSuccess ||
            runCatching { startActivity(base) }.isSuccess ||
            runCatching {
                val launch = packageManager.getLaunchIntentForPackage(SAMSUNG_DIALER) ?: error("no launcher")
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        if (!launched) throw AutomationException(FailKind.ERROR, "삼성 전화 앱의 통화 기록 화면을 열 수 없습니다.")
    }

    /** 허용 패키지의 앱 창(활성 창 우선). 폴드 분할 화면·팝업 창에서도 전화 앱 창을 골라낸다. */
    private fun appRoot(allowed: Set<String>): AccessibilityNodeInfo? {
        val appWindows = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.isActive || it.isFocused }
        for (window in appWindows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() in allowed) return root
        }
        return null
    }

    private fun foregroundPackage(): String? {
        val appWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val window = appWindows.firstOrNull { it.isActive } ?: appWindows.firstOrNull { it.isFocused } ?: return null
        return window.root?.packageName?.toString()
    }

    private suspend fun click(node: AccessibilityNodeInfo) {
        if (node.isDangerous()) {
            throw AutomationException(FailKind.ERROR, "안전 장치: '${node.label()}'은(는) 누르지 않습니다. 키워드 설정을 확인하세요.")
        }
        val target = node.clickTarget()
        if (target != null && !target.isDangerous() && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        if (!tap(node.boundsOnScreen())) {
            throw AutomationException(FailKind.NOT_FOUND, "'${node.label()}'을(를) 누르지 못했습니다.")
        }
    }

    /** 통화 기록 항목: 항목 자체를 누르거나, 안 되면 이름 텍스트 위치를 탭한다(오른쪽 통화 버튼 회피). */
    private suspend fun clickEntry(entry: AccessibilityNodeInfo) {
        if (entry.isClickable && entry.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        val nameNode = entry.descendants(200).firstOrNull { it.textOnly() != null && !it.isDangerous() }
        val r = nameNode?.boundsOnScreen() ?: entry.boundsOnScreen().let { Rect(it.left, it.top, it.centerX(), it.bottom) }
        if (!tap(r)) throw AutomationException(FailKind.NOT_FOUND, "통화 기록 항목을 누르지 못했습니다.")
    }

    private suspend fun tap(r: Rect): Boolean {
        if (r.isEmpty) return false
        OverlayBus.touchPassthrough.value = true
        try {
            delay(120)
            val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                .build()
            return suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null,
                )
                if (!dispatched && cont.isActive) cont.resume(false)
            }
        } finally {
            gestureUntil = SystemClock.uptimeMillis() + 600
            OverlayBus.touchPassthrough.value = false
        }
    }

    private suspend fun leaveDialer(allowed: Set<String>) {
        repeat(5) {
            val fg = foregroundPackage()
            if (fg != null && fg !in allowed) return
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(400)
        }
    }

    // ------------------------------------------------------------------ 보조

    private suspend fun <T : Any> waitFor(timeoutMs: Long, failMessage: String, block: () -> T?): T {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            block()?.let { return it }
            if (SystemClock.uptimeMillis() >= end) throw AutomationException(FailKind.NOT_FOUND, failMessage)
            delay(300)
        }
    }

    private fun advance(to: BotState) {
        if (!BotStateStore.transition(to)) throw CancellationException("state machine rejected $to")
    }

    private fun progress(text: String) = BotStateStore.setProgress(text)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val TAG = "TranscriptBot"
        private const val SAMSUNG_DIALER = "com.samsung.android.dialer"
        private const val GUARD_INTERVAL_MS = 500L
        private const val MAX_PAGES = 300
        private const val ENTRY_PAGES = 20

        private const val TICK_MS = 2_000L
        /** 이 시간 동안 터치·움직임이 없어야 시작한다. */
        private const val IDLE_MS = 5_000L
        private const val IDLE_NO_SENSOR_MS = 20_000L
        private const val COUNTDOWN_SECONDS = 3
        private const val MOTION_THRESHOLD = 0.35f
        private const val YIELD_MS = 60_000L
        private const val LATER_MS = 10 * 60_000L
        private const val TIMEOUT_RETRY_MS = 2 * 60_000L
        private const val RETRY_MS = 10 * 60_000L
        private const val MAX_ATTEMPTS = 3

        @Volatile
        var instance: TranscriptBotService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        val isConnected: Boolean get() = instance != null
    }
}
