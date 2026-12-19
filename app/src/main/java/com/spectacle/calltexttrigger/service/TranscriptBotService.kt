package com.spectacle.calltexttrigger.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.provider.CallLog
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.spectacle.calltexttrigger.config.AppPreferences
import com.spectacle.calltexttrigger.config.AppSettings
import com.spectacle.calltexttrigger.config.BotTimings
import com.spectacle.calltexttrigger.config.UiKeywords
import com.spectacle.calltexttrigger.core.AutomationException
import com.spectacle.calltexttrigger.core.BotState
import com.spectacle.calltexttrigger.core.BotStateStore
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.FailKind
import com.spectacle.calltexttrigger.core.OverlayBus
import com.spectacle.calltexttrigger.core.TranscriptLine
import com.spectacle.calltexttrigger.core.TranscriptLogic
import com.spectacle.calltexttrigger.core.TranscriptScraper
import com.spectacle.calltexttrigger.core.UiDumper
import com.spectacle.calltexttrigger.core.boundsOnScreen
import com.spectacle.calltexttrigger.core.clickTarget
import com.spectacle.calltexttrigger.core.containsAnyText
import com.spectacle.calltexttrigger.core.descendants
import com.spectacle.calltexttrigger.core.findByKeywords
import com.spectacle.calltexttrigger.core.firstEntry
import com.spectacle.calltexttrigger.core.isDangerous
import com.spectacle.calltexttrigger.core.label
import com.spectacle.calltexttrigger.core.largestList
import com.spectacle.calltexttrigger.core.textOnly
import com.spectacle.calltexttrigger.export.ExportRequest
import com.spectacle.calltexttrigger.export.ExportResult
import com.spectacle.calltexttrigger.export.FileExporter
import com.spectacle.calltexttrigger.util.NotificationHelper
import kotlinx.coroutines.CancellationException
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
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume

/**
 * 삼성 전화 앱 자동화 엔진.
 * OPEN_CALL_LOG → TRIGGER_TRANSCRIBE → WAIT_AND_SCRAPE → EXPORT_AND_EXIT를 한 코루틴에서 순서대로 실행하고,
 * 병렬 감시 코루틴이 "사용자가 다른 앱으로 나갔는지"를 0.5초마다 확인한다.
 */
class TranscriptBotService : AccessibilityService() {

    private data class RunOutcome(val export: ExportResult, val lineCount: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runJob: Job? = null
    private var stateWatcher: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        EventLog.add(this, "접근성 서비스 연결됨")
        stateWatcher?.cancel()
        stateWatcher = scope.launch {
            // [중단] 등으로 IDLE이 되면 진행 중인 자동화를 즉시 멈춘다.
            BotStateStore.state.collect { state ->
                if (state == BotState.IDLE) runJob?.takeIf { it.isActive }?.cancel(CancellationException("reset to IDLE"))
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 이벤트 내용은 쓰지 않는다. 자동화는 창 목록을 직접 폴링한다.
        // (자동화 구간이 아니면 어떤 화면도 읽지 않는다.)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        scope.cancel()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) instance = null
        _connected.value = false
    }

    // ------------------------------------------------------------------ 진입점

    /** FloatingPromptService가 OPEN_CALL_LOG로 전이한 뒤 호출한다. */
    fun startRun(): Boolean {
        if (runJob?.isActive == true) return false
        val call = BotStateStore.currentCall
        val settings = AppPreferences.get(this).current
        runJob = scope.launch {
            try {
                val outcome = runAutomation(settings, call)
                NotificationHelper.notifySuccess(this@TranscriptBotService, outcome.export, outcome.lineCount)
                toast("저장 완료: ${outcome.export.displayName}")
                BotStateStore.setLastResult("성공: ${outcome.export.displayName} (${outcome.lineCount}줄)")
                EventLog.add(this@TranscriptBotService, "전사 저장 성공 (${outcome.lineCount}줄)")
                BotStateStore.reset("done")
            } catch (e: AutomationException) {
                fail(e)
            } catch (e: CancellationException) {
                BotStateStore.setLastResult("중단됨")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "unexpected", e)
                fail(AutomationException(FailKind.ERROR, "예상하지 못한 오류: ${e.message}"))
            }
        }
        return true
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

    // ------------------------------------------------------------------ 자동화 본체

    private suspend fun runAutomation(settings: AppSettings, call: CallInfo?): RunOutcome = coroutineScope {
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
                        "다른 앱($fg)으로 화면이 바뀌어 중단했습니다. 전사 화면이 이 앱에서 열리는 것이라면 설정의 '허용 패키지'에 추가하세요.",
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
            val listNow = appRoot(allowed)?.largestList() ?: list
            val entry = listNow.firstEntry(dp(40))
                ?: throw AutomationException(FailKind.NOT_FOUND, "통화 기록의 첫 항목을 찾지 못했습니다.")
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
            val contact = call?.takeUnless { it.needsNameFromCallLog }?.contactName ?: entryName ?: CallInfo.UNKNOWN_CONTACT
            val request = ExportRequest(
                contactName = contact,
                callTime = call?.callTime ?: LocalDateTime.now(),
                durationText = call?.durationText,
                audioFileName = call?.audioFileName,
                memo = BotStateStore.currentCall?.memo ?: call?.memo,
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

    private fun fail(e: AutomationException) {
        val message = e.message ?: "실패"
        Log.w(TAG, "automation failed: ${e.kind} $message")
        if (e.kind == FailKind.TIMEOUT) {
            NotificationHelper.notifyTimeout(this, message)
        } else {
            NotificationHelper.notifyFailure(this, message)
        }
        toast(message)
        BotStateStore.setLastResult("실패(${e.kind}): $message")
        EventLog.add(this, "전사 실패(${e.kind}): $message")
        BotStateStore.reset("failure ${e.kind}")
    }

    companion object {
        private const val TAG = "TranscriptBot"
        private const val SAMSUNG_DIALER = "com.samsung.android.dialer"
        private const val GUARD_INTERVAL_MS = 500L
        private const val MAX_PAGES = 300

        @Volatile
        var instance: TranscriptBotService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        val isConnected: Boolean get() = instance != null
    }
}
