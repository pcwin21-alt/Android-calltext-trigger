package com.spectacle.calltexttrigger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.QueueJob
import com.spectacle.calltexttrigger.core.RecordingFinder
import com.spectacle.calltexttrigger.core.TranscriptQueue
import com.spectacle.calltexttrigger.service.TranscriptBotService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 녹음 파일 한 건을 목록에 보여주기 위한 정보. */
private data class PickItem(
    val audio: String,
    val name: String,
    val time: LocalDateTime?,
    val duration: String?,
    val endedAt: Long,
)

/**
 * 예전 통화 고르기: 최근 60일 통화 녹음 파일을 보여주고, 고른 것들을 대기열에 한꺼번에 넣는다.
 * 전사는 녹음이 있어야 가능하므로 통화 기록이 아니라 녹음 파일 목록을 쓴다(추가 권한 불필요).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingPickerScreen(onClose: () -> Unit, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onClose)

    var items by remember { mutableStateOf<List<PickItem>?>(null) }
    val selected = remember { mutableStateListOf<String>() }
    val queue by TranscriptQueue.jobs.collectAsStateWithLifecycle()
    val queued = queue.mapNotNull { it.audioFileName }.toSet()
    var done by remember { mutableStateOf(emptySet<String>()) }

    LaunchedEffect(Unit) {
        val (list, doneSet) = withContext(Dispatchers.IO) {
            RecordingFinder.listRecent(context).map { rec ->
                val parsed = RecordingFinder.parseFileName(rec.displayName)
                PickItem(
                    audio = rec.displayName,
                    name = parsed?.first ?: rec.displayName.substringBeforeLast('.'),
                    time = parsed?.second,
                    duration = RecordingFinder.formatDuration(rec.durationMs),
                    endedAt = rec.modifiedAt,
                )
            } to TranscriptQueue.doneAudio(context)
        }
        done = doneSet
        items = list
    }

    fun enqueue(processNow: Boolean) {
        val chosen = items.orEmpty().filter { it.audio in selected && it.audio !in queued }
        // 오래된 것부터 넣어 시간 순서대로 처리되게 한다.
        chosen.sortedBy { it.endedAt }.forEach { item ->
            val call = CallInfo(
                contactName = item.name,
                callTime = item.time,
                durationText = item.duration,
                audioFileName = item.audio,
                endedAt = item.endedAt,
            )
            TranscriptQueue.add(context, QueueJob.from(call))
        }
        EventLog.add(context, "예전 통화 ${chosen.size}건을 대기열에 추가")
        selected.clear()
        val bot = TranscriptBotService.instance
        when {
            chosen.isEmpty() -> onMessage("새로 추가된 통화가 없습니다(이미 대기 중).")
            processNow && bot != null -> {
                bot.processNow()
                onMessage("${chosen.size}건 추가 · 지금부터 차례로 처리합니다. 끝날 때까지 화면을 만지지 마세요.")
            }
            processNow -> onMessage("${chosen.size}건 추가했지만 접근성 서비스가 꺼져 있습니다.")
            else -> onMessage("${chosen.size}건을 대기열에 추가했습니다. 폰을 내려놓으면 처리됩니다.")
        }
        onClose()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("예전 통화 고르기") },
                navigationIcon = { TextButton(onClick = onClose) { Text("닫기") } },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "통화 기록에서 이름과 시간이 둘 다 맞는 항목만 처리합니다. 맞는 항목이 없으면 다른 통화를 잘못 저장하지 않고 실패로 남깁니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { enqueue(false) }, enabled = selected.isNotEmpty()) {
                        Text("대기열에 추가")
                    }
                    Button(onClick = { enqueue(true) }, enabled = selected.isNotEmpty()) {
                        Text("${selected.size}건 지금 처리")
                    }
                }
            }
        },
    ) { padding ->
        val list = items
        when {
            list == null -> Text("녹음 파일을 읽는 중...", Modifier.padding(padding).padding(16.dp))
            list.isEmpty() -> Text(
                "최근 60일 통화 녹음 파일이 없습니다. '음악 및 오디오' 권한과 통화 자동 녹음 설정을 확인하세요.",
                Modifier.padding(padding).padding(16.dp),
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                item {
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            selected.clear()
                            selected.addAll(list.filter { it.audio !in done && it.audio !in queued }.map { it.audio })
                        }) { Text("저장 안 된 것 모두 선택") }
                        TextButton(onClick = { selected.clear() }) { Text("선택 해제") }
                    }
                }
                items(list, key = { it.audio }) { item ->
                    val isQueued = item.audio in queued
                    val checked = item.audio in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isQueued) {
                                if (checked) selected.remove(item.audio) else selected.add(item.audio)
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked || isQueued,
                            enabled = !isQueued,
                            onCheckedChange = { on -> if (on) selected.add(item.audio) else selected.remove(item.audio) },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(item.name, style = MaterialTheme.typography.bodyLarge)
                            val status = when {
                                isQueued -> "대기 중"
                                item.audio in done -> "저장됨"
                                else -> null
                            }
                            Text(
                                listOfNotNull(item.time?.format(TIME_FMT), item.duration, status).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(start = 56.dp))
                }
            }
        }
    }
}

private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("M/d(E) HH:mm", Locale.KOREAN)
