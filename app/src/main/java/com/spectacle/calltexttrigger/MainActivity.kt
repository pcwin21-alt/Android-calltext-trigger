@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.spectacle.calltexttrigger

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectacle.calltexttrigger.config.AppPreferences
import com.spectacle.calltexttrigger.config.AppSettings
import com.spectacle.calltexttrigger.config.ExportFormat
import com.spectacle.calltexttrigger.config.UiKeywords
import com.spectacle.calltexttrigger.core.BotState
import com.spectacle.calltexttrigger.core.BotStateStore
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.QueueJob
import com.spectacle.calltexttrigger.core.TranscriptQueue
import com.spectacle.calltexttrigger.export.FileExporter
import com.spectacle.calltexttrigger.service.CallMonitorService
import com.spectacle.calltexttrigger.service.FloatingPromptService
import com.spectacle.calltexttrigger.service.TranscriptBotService
import com.spectacle.calltexttrigger.util.FolderAccess
import com.spectacle.calltexttrigger.util.PermissionChecker
import com.spectacle.calltexttrigger.util.PermissionSnapshot
import com.spectacle.calltexttrigger.util.SettingsIntents
import com.spectacle.calltexttrigger.util.startActivitySafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        EventLog.load(this)
        TranscriptQueue.load(this)
        CallMonitorService.startIfEnabled(this)
        setContent {
            CallTextTriggerTheme {
                MainScreen()
            }
        }
    }
}

@Composable
private fun CallTextTriggerTheme(content: @Composable () -> Unit) {
    // minSdk 31이므로 Material You 동적 색상을 항상 쓸 수 있다.
    val context = LocalContext.current
    val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun MainScreen() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences.get(context) }
    val settings by prefs.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val appVersion = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }

    var permsRaw by remember { mutableStateOf(PermissionChecker.snapshot(context)) }
    val a11yConnected by TranscriptBotService.connected.collectAsStateWithLifecycle()
    val botState by BotStateStore.state.collectAsStateWithLifecycle()
    val lastResult by BotStateStore.lastResult.collectAsStateWithLifecycle()
    val monitorRunning by CallMonitorService.running.collectAsStateWithLifecycle()
    val events by EventLog.lines.collectAsStateWithLifecycle()
    val queue by TranscriptQueue.jobs.collectAsStateWithLifecycle()
    val perms = permsRaw.copy(accessibilityConnected = a11yConnected)
    var folder by remember { mutableStateOf<FolderAccess?>(null) }

    fun refresh() {
        permsRaw = PermissionChecker.snapshot(context)
        folder = PermissionChecker.folderAccess(context, prefs.current.saveFolderUri)
        // 권한을 막 허용하고 돌아온 경우에도 감시가 바로 시작되게 한다(켜져 있을 때만).
        CallMonitorService.startIfEnabled(context)
    }

    fun notify(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    // 시스템 설정 화면에 다녀오면 상태를 다시 읽는다.
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val activity = context.findActivity()
        // 두 번 이상 거부되면 대화상자가 더 이상 뜨지 않으므로 앱 정보 화면으로 보낸다.
        val blocked = activity != null && result.filterValues { granted -> !granted }.keys.any { permission ->
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        }
        if (blocked) {
            context.startActivitySafely(SettingsIntents.appDetails(context))
            notify("권한이 차단되어 앱 정보 화면을 열었습니다. [권한]에서 직접 허용하세요.")
        }
        refresh()
    }

    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val resolver = context.contentResolver
        prefs.current.saveFolderUri
            ?.takeIf { it != uri }
            ?.let { old -> runCatching { resolver.releasePersistableUriPermission(old, flags) } }
        runCatching { resolver.takePersistableUriPermission(uri, flags) }
            .onSuccess {
                prefs.setSaveFolderUri(uri)
                refresh()
                notify("저장 폴더를 설정했습니다.")
            }
            .onFailure { notify("폴더 권한을 유지하지 못했습니다: ${it.message}") }
    }

    var showPicker by rememberSaveable { mutableStateOf(false) }
    if (showPicker) {
        RecordingPickerScreen(onClose = { showPicker = false }, onMessage = ::notify)
        return
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("CallTextTrigger $appVersion") }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item { ReadinessHeader(perms, folder) }

            item {
                EventSection(events = events, onClear = { EventLog.clear(context) })
            }

            item {
                QueueSection(
                    jobs = queue,
                    onRemove = { id -> TranscriptQueue.remove(context, id) },
                    onNow = {
                        val bot = TranscriptBotService.instance
                        if (bot == null) notify("접근성 서비스가 꺼져 있습니다.") else bot.processNow()
                    },
                    onClear = { TranscriptQueue.clear(context) },
                    onPick = { showPicker = true },
                )
            }

            item {
                PermissionSection(
                    perms = perms,
                    onRequestRuntime = { permissions -> permissionLauncher.launch(permissions) },
                    onOpen = { intent, fallback -> context.startActivitySafely(intent, fallback) },
                )
            }

            item {
                FolderSection(
                    settings = settings,
                    folder = folder,
                    onPick = { folderLauncher.launch(settings.saveFolderUri) },
                    onWriteTest = {
                        val uri = settings.saveFolderUri ?: return@FolderSection
                        val format = settings.exportFormat
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { writeSafTestFile(context, uri, format) }
                            }
                            result
                                .onSuccess { name -> snackbar.showSnackbar("'$name' 파일을 만들었습니다. 확인 후 지워도 됩니다.") }
                                .onFailure { snackbar.showSnackbar("쓰기 실패: ${it.message}") }
                            refresh()
                        }
                    },
                )
            }

            item {
                FormatSection(
                    current = settings.exportFormat,
                    onSelect = prefs::setExportFormat,
                )
            }

            item {
                KeywordSection(
                    keywords = settings.keywords,
                    onSave = {
                        prefs.setKeywords(it)
                        notify("키워드를 저장했습니다.")
                    },
                    onReset = {
                        prefs.resetKeywords()
                        notify("기본 키워드로 되돌렸습니다.")
                    },
                )
            }

            item {
                MonitorSection(
                    enabled = settings.monitoringEnabled,
                    running = monitorRunning,
                    requireRecording = settings.requireRecording,
                    onRequireRecording = prefs::setRequireRecording,
                    ready = perms.phoneState && perms.mediaAudio && perms.notifications,
                    onToggle = { on ->
                        prefs.setMonitoringEnabled(on)
                        if (on) CallMonitorService.start(context) else CallMonitorService.stop(context)
                        notify(if (on) "통화 종료 감지를 켰습니다." else "통화 종료 감지를 껐습니다.")
                    },
                )
            }

            item {
                val ready = perms.overlay && a11yConnected && folder?.writable == true
                TestSection(
                    ready = ready,
                    missing = buildList {
                        if (!perms.overlay) add("다른 앱 위에 표시")
                        if (!a11yConnected) add("접근성 서비스")
                        if (folder?.writable != true) add("저장 폴더")
                    },
                    botState = botState,
                    lastResult = lastResult,
                    onTestPrompt = { context.startService(FloatingPromptService.promptIntent(context, CallInfo.test())) },
                    onDumpButton = { context.startService(FloatingPromptService.dumpIntent(context)) },
                    onReset = {
                        BotStateStore.reset("manual reset")
                        notify("상태를 초기화했습니다.")
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 섹션 UI
// ---------------------------------------------------------------------------

@Composable
private fun ReadinessHeader(perms: PermissionSnapshot, folder: FolderAccess?) {
    val items = perms.requiredItems + (folder?.writable == true)
    val done = items.count { it }
    val total = items.size
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = if (done == total) "필수 설정 완료 ($done/$total)" else "필수 설정 $done/$total 완료",
            style = MaterialTheme.typography.titleLarge,
        )
        LinearProgressIndicator(
            progress = { done.toFloat() / total },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun PermissionSection(
    perms: PermissionSnapshot,
    onRequestRuntime: (Array<String>) -> Unit,
    onOpen: (Intent, Intent?) -> Unit,
) {
    val context = LocalContext.current
    SectionCard(
        title = "권한 체크리스트",
        subtitle = "모든 항목은 기기 안에서만 쓰입니다. 시스템 설정에서 돌아오면 상태가 자동으로 갱신됩니다.",
    ) {
        PermissionRow(
            title = "전화 상태 읽기",
            description = "통화가 끝난 순간(OFFHOOK → IDLE)을 감지합니다.",
            granted = perms.phoneState,
            onAction = { onRequestRuntime(arrayOf(Manifest.permission.READ_PHONE_STATE)) },
        )
        PermissionRow(
            title = "오디오 파일 읽기",
            description = "방금 끝난 통화의 녹음 파일(Recordings/Call/*.m4a)이 생겼는지 확인합니다.",
            granted = perms.mediaAudio,
            onAction = { onRequestRuntime(arrayOf(PermissionChecker.audioPermission)) },
        )
        PermissionRow(
            title = "알림",
            description = "잠금 상태일 때의 전사 요청, 진행·완료·오류 알림에 씁니다.",
            granted = perms.notifications,
            onAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !PermissionChecker.isGranted(context, Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    onRequestRuntime(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                } else {
                    // 권한은 있지만 시스템 설정에서 알림이 꺼진 경우
                    onOpen(SettingsIntents.appDetails(context), null)
                }
            },
        )
        PermissionRow(
            title = "다른 앱 위에 표시",
            description = "통화 직후 플로팅 카드와 진행 중 표시(미니 필)를 띄웁니다.",
            granted = perms.overlay,
            actionLabel = "설정 열기",
            onAction = { onOpen(SettingsIntents.overlay(context), SettingsIntents.appDetails(context)) },
        )
        PermissionRow(
            title = "접근성 서비스",
            description = when {
                perms.accessibilityEnabled && !perms.accessibilityConnected ->
                    "켜져 있지만 서비스가 아직 연결되지 않았습니다. 껐다 켜거나 앱을 다시 실행해 보세요."
                else -> "전사·저장을 누른 경우에만 삼성 전화 앱 화면을 읽고 버튼을 누릅니다."
            },
            granted = perms.accessibilityEnabled,
            actionLabel = "설정 열기",
            onAction = { onOpen(SettingsIntents.accessibility(), null) },
        )
        if (!perms.accessibilityEnabled) {
            RestrictedSettingsHint(onOpenAppInfo = { onOpen(SettingsIntents.appDetails(context), null) })
        }
        PermissionRow(
            title = "배터리 사용 제한 없음",
            description = "삼성 기기가 백그라운드 통화 감시 서비스를 종료하지 않도록 합니다.",
            granted = perms.batteryUnrestricted,
            optional = true,
            actionLabel = "설정 열기",
            onAction = {
                onOpen(SettingsIntents.batteryOptimization(context), SettingsIntents.batteryOptimizationList())
            },
        )

        val missingRuntime = PermissionChecker.runtimePermissions.filterNot { PermissionChecker.isGranted(context, it) }
        if (missingRuntime.isNotEmpty()) {
            HorizontalDivider()
            TextButton(onClick = { onRequestRuntime(missingRuntime.toTypedArray()) }) {
                Text("런타임 권한 ${missingRuntime.size}개 한 번에 요청")
            }
        }
    }
}

@Composable
private fun RestrictedSettingsHint(onOpenAppInfo: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "접근성 목록에서 이 앱이 회색으로 막혀 있다면",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.tertiary,
        )
        Text(
            text = "APK로 직접 설치한 앱은 Android 13부터 '제한된 설정'이 걸립니다. " +
                "앱 정보 → 우측 상단 ⋮ → '제한된 설정 허용'을 누른 뒤 다시 접근성을 켜세요. " +
                "(메뉴 이름은 One UI 버전에 따라 조금 다를 수 있습니다.)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onOpenAppInfo) { Text("앱 정보 열기") }
    }
}

@Composable
private fun FolderSection(
    settings: AppSettings,
    folder: FolderAccess?,
    onPick: () -> Unit,
    onWriteTest: () -> Unit,
) {
    SectionCard(
        title = "저장 폴더",
        subtitle = "예: Documents/CallTranscripts, 또는 Obsidian 볼트 안의 폴더",
    ) {
        val statusText = when {
            settings.saveFolderUri == null -> "아직 선택하지 않았습니다."
            folder == null || !folder.writable -> "권한이 만료되었거나 폴더가 사라졌습니다. 다시 선택하세요."
            else -> "📁 ${folder.displayName ?: settings.saveFolderUri.lastPathSegment}"
        }
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (folder?.writable == true) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPick) {
                Text(if (settings.saveFolderUri == null) "폴더 선택" else "폴더 변경")
            }
            OutlinedButton(onClick = onWriteTest, enabled = folder?.writable == true) {
                Text("쓰기 테스트")
            }
        }
    }
}

@Composable
private fun FormatSection(current: ExportFormat, onSelect: (ExportFormat) -> Unit) {
    SectionCard(title = "파일 형식") {
        val formats = ExportFormat.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            formats.forEachIndexed { index, format ->
                SegmentedButton(
                    selected = format == current,
                    onClick = { onSelect(format) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = formats.size),
                ) {
                    Text(format.label)
                }
            }
        }
        Text(
            text = "파일명: YYYYMMDD_HHMMSS_상대방.${current.extension}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class KeywordFieldSpec(val label: String, val help: String?, val required: Boolean)

private val KEYWORD_FIELDS = listOf(
    KeywordFieldSpec("전사 화면 열기 버튼", null, true),
    KeywordFieldSpec("텍스트 변환 시작 버튼", null, true),
    KeywordFieldSpec("최근 기록 탭 (선택)", "통화 기록이 다른 탭으로 열릴 때 누릅니다.", false),
    KeywordFieldSpec("상세 정보 버튼 (선택)", "항목을 눌러도 전사 버튼이 안 보이면 한 번 누릅니다.", false),
    KeywordFieldSpec("변환 중 표시 문구 (선택)", "이 문구가 보이는 동안은 완료로 보지 않습니다.", false),
    KeywordFieldSpec("허용 패키지", "자동화 중 이 앱들 밖으로 화면이 바뀌면 중단합니다.", true),
)

private fun UiKeywords.toFieldLists(): List<List<String>> = listOf(
    openTranscriptButton, startTranscribeButton, callLogTab, callDetailButton, transcribingHints, allowedPackages,
)

private fun keywordsFrom(lists: List<List<String>>) = UiKeywords(
    openTranscriptButton = lists[0],
    startTranscribeButton = lists[1],
    callLogTab = lists[2],
    callDetailButton = lists[3],
    transcribingHints = lists[4],
    allowedPackages = lists[5],
)

@Composable
private fun KeywordSection(
    keywords: UiKeywords,
    onSave: (UiKeywords) -> Unit,
    onReset: () -> Unit,
) {
    // rememberSaveable: 폴드를 접거나 펴서 화면이 다시 만들어져도 입력 중인 내용이 남는다.
    var texts by rememberSaveable(keywords) {
        mutableStateOf(ArrayList(keywords.toFieldLists().map { it.joinToString("\n") }))
    }
    val parsed = texts.map { it.toKeywordList() }
    val valid = KEYWORD_FIELDS.indices.all { i -> !KEYWORD_FIELDS[i].required || parsed[i].isNotEmpty() }
    val dirty = parsed != keywords.toFieldLists()

    SectionCard(
        title = "UI 탐색 키워드",
        subtitle = "One UI 업데이트로 버튼 문구가 바뀌면 여기서 고치세요. 한 줄에 하나씩, 위에 있을수록 먼저 찾습니다. " +
            "[UI 덤프] 파일에서 실제 문구를 확인할 수 있습니다.",
    ) {
        KEYWORD_FIELDS.forEachIndexed { i, spec ->
            OutlinedTextField(
                value = texts[i],
                onValueChange = { value -> texts = ArrayList(texts).also { it[i] = value } },
                label = { Text(spec.label) },
                supportingText = spec.help?.let { { Text(it) } },
                isError = spec.required && parsed[i].isEmpty(),
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!valid) {
            Text(
                text = "필수 항목에 키워드가 1개 이상 필요합니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSave(keywordsFrom(parsed)) }, enabled = valid && dirty) { Text("저장") }
            OutlinedButton(onClick = onReset, enabled = keywords != UiKeywords.DEFAULT || dirty) { Text("기본값 복원") }
        }
    }
}

@Composable
private fun MonitorSection(
    enabled: Boolean,
    running: Boolean,
    requireRecording: Boolean,
    onRequireRecording: (Boolean) -> Unit,
    ready: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    SectionCard(
        title = "통화 종료 자동 감지",
        subtitle = "연결된 통화가 끝나면 바로 \"전사할까요?\" 카드(메모 입력 가능)를 띄웁니다. " +
            "화면이 꺼졌거나 잠겨 있으면 알림을 띄우고, 3분 안에 잠금을 풀면 카드를 띄웁니다.",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    !enabled -> "꺼짐"
                    running -> "✓ 감지 중 · 상단에 '통화 종료 감지 중' 알림이 보여야 합니다"
                    else -> "켜져 있지만 아직 감지 시작 전입니다(권한 확인)"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled && !running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = enabled, onCheckedChange = onToggle, enabled = ready || enabled)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("녹음 파일이 있는 통화만 묻기", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "끄면(기본) 녹음 파일 확인 여부와 상관없이 묻습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = requireRecording, onCheckedChange = onRequireRecording)
        }
        if (!ready) {
            Text(
                text = "전화 상태·오디오 파일·알림 권한을 먼저 허용하세요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun EventSection(events: List<String>, onClear: () -> Unit) {
    SectionCard(
        title = "감지 기록",
        subtitle = "통화 감지부터 저장까지 어디서 멈췄는지 보여줍니다(최근 40줄, 최신이 위).",
    ) {
        if (events.isEmpty()) {
            Text("아직 기록이 없습니다.", style = MaterialTheme.typography.bodySmall)
        } else {
            events.take(15).forEach { line ->
                Text(line, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onClear) { Text("기록 지우기") }
        }
    }
}

@Composable
private fun QueueSection(
    jobs: List<QueueJob>,
    onRemove: (String) -> Unit,
    onNow: () -> Unit,
    onClear: () -> Unit,
    onPick: () -> Unit,
) {
    SectionCard(
        title = "전사 대기 (${jobs.size}건)",
        subtitle = "[예]를 누른 통화는 여기 쌓였다가, 화면이 켜져 있고 5초 이상 폰을 만지거나 움직이지 않을 때 " +
            "3초 카운트다운 후 처리됩니다. 카운트다운·처리 중에 화면을 만지면 바로 멈추고 나중에 다시 합니다.",
    ) {
        OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
            Text("예전 통화 고르기 (여러 건 한 번에)")
        }
        if (jobs.isEmpty()) {
            Text("대기 중인 통화가 없습니다.", style = MaterialTheme.typography.bodySmall)
            return@SectionCard
        }
        val timeFmt = remember { DateTimeFormatter.ofPattern("M/d HH:mm") }
        jobs.forEach { job ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(job.label(), style = MaterialTheme.typography.bodyMedium)
                    val detail = listOfNotNull(
                        job.callTime?.format(timeFmt),
                        job.memo?.let { "메모 있음" },
                        if (job.attempts > 0) "시도 ${job.attempts}회" else null,
                        job.lastError,
                    ).joinToString(" · ")
                    if (detail.isNotEmpty()) {
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(onClick = { onRemove(job.id) }) { Text("삭제") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onNow) { Text("지금 처리") }
            TextButton(onClick = onClear) { Text("모두 취소") }
        }
    }
}

@Composable
private fun TestSection(
    ready: Boolean,
    missing: List<String>,
    botState: BotState,
    lastResult: String?,
    onTestPrompt: () -> Unit,
    onDumpButton: () -> Unit,
    onReset: () -> Unit,
) {
    SectionCard(
        title = "테스트 · 진단",
        subtitle = "실제 통화 없이, 삼성 전화 앱의 가장 최근 통화(녹음 있는 통화)를 대기열에 넣습니다. [예] 후 폰을 내려놓거나 [지금 처리]를 누르세요.",
    ) {
        Button(onClick = onTestPrompt, enabled = ready && botState == BotState.IDLE, modifier = Modifier.fillMaxWidth()) {
            Text("테스트 플로팅 띄우기")
        }
        OutlinedButton(onClick = onDumpButton, enabled = ready, modifier = Modifier.fillMaxWidth()) {
            Text("UI 덤프 버튼 띄우기")
        }
        Text(
            text = "덤프 버튼을 띄운 뒤 삼성 전화 앱의 통화 기록·전사 화면으로 가서 누르면, " +
                "저장 폴더의 _debug 폴더에 화면 구조가 저장됩니다. 통화 내용이 들어 있으니 공유 전에 확인하세요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!ready) {
            Text(
                text = "필요: ${missing.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        HorizontalDivider()
        Text("현재 상태: $botState", style = MaterialTheme.typography.bodyMedium)
        Text(
            text = "마지막 실행: ${lastResult ?: "없음"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (botState != BotState.IDLE) {
            TextButton(onClick = onReset) { Text("상태 강제 초기화") }
        }
    }
}

// ---------------------------------------------------------------------------
// 공통 컴포넌트
// ---------------------------------------------------------------------------

@Composable
private fun SectionCard(
    title: String,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            content()
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean,
    optional: Boolean = false,
    actionLabel: String = "허용하기",
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = if (optional) "$title (권장)" else title,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (granted) {
            Text("✓ 완료", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        } else {
            FilledTonalButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

// ---------------------------------------------------------------------------
// 헬퍼
// ---------------------------------------------------------------------------

private fun String.toKeywordList(): List<String> =
    lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** SAF 폴더에 실제로 파일을 만들 수 있는지 확인한다. 반환값은 생성된 파일 이름. */
private fun writeSafTestFile(context: Context, treeUri: Uri, format: ExportFormat): String {
    val now = LocalDateTime.now()
    val stamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
    val body = buildString {
        if (format == ExportFormat.MARKDOWN) {
            appendLine("---")
            appendLine("date: ${now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}")
            appendLine("source: calltexttrigger_write_test")
            appendLine("---")
            appendLine()
            appendLine("# CallTextTrigger 쓰기 테스트")
        } else {
            appendLine("CallTextTrigger 쓰기 테스트 ($now)")
        }
        appendLine()
        appendLine("이 파일이 보이면 저장 폴더 설정이 정상입니다. 지워도 됩니다.")
    }
    return FileExporter.writeTest(context, treeUri, "${stamp}_CallTextTrigger_쓰기테스트", format, body).displayName
}
