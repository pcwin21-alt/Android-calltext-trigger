package com.spectacle.calltexttrigger.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDateTime
import java.util.UUID

/** 전사 대기 중인 통화 한 건. */
data class QueueJob(
    val id: String,
    val contactName: String,
    val callTime: LocalDateTime?,
    /** 통화가 끝난 시각(System.currentTimeMillis). 통화 기록에서 이 통화를 찾을 때 쓴다. */
    val callEndAt: Long,
    val durationText: String?,
    val audioFileName: String?,
    val memo: String?,
    val isTest: Boolean,
    val createdAt: Long,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0,
    val lastError: String? = null,
) {
    val hasKnownName: Boolean get() = !isTest && contactName != CallInfo.UNKNOWN_CONTACT

    fun toCallInfo() = CallInfo(
        contactName = contactName,
        callTime = callTime,
        durationText = durationText,
        audioFileName = audioFileName,
        isTest = isTest,
        memo = memo,
    )

    fun label(): String = when {
        isTest -> "가장 최근 통화(테스트)"
        else -> listOfNotNull(contactName, durationText).joinToString(" · ")
    }

    internal fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", contactName)
        .put("time", callTime?.toString())
        .put("end", callEndAt)
        .put("dur", durationText)
        .put("audio", audioFileName)
        .put("memo", memo)
        .put("test", isTest)
        .put("created", createdAt)
        .put("attempts", attempts)
        .put("next", nextAttemptAt)
        .put("err", lastError)

    companion object {
        fun from(call: CallInfo, callEndAt: Long = call.endedAt ?: System.currentTimeMillis()) = QueueJob(
            id = UUID.randomUUID().toString(),
            contactName = call.contactName,
            callTime = call.callTime,
            callEndAt = callEndAt,
            durationText = call.durationText,
            audioFileName = call.audioFileName,
            memo = call.memo,
            isTest = call.isTest,
            createdAt = System.currentTimeMillis(),
        )

        internal fun fromJson(o: JSONObject) = QueueJob(
            id = o.getString("id"),
            contactName = o.optString("name", CallInfo.UNKNOWN_CONTACT),
            callTime = o.optNullableString("time")?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() },
            callEndAt = o.optLong("end"),
            durationText = o.optNullableString("dur"),
            audioFileName = o.optNullableString("audio"),
            memo = o.optNullableString("memo"),
            isTest = o.optBoolean("test"),
            createdAt = o.optLong("created"),
            attempts = o.optInt("attempts"),
            nextAttemptAt = o.optLong("next"),
            lastError = o.optNullableString("err"),
        )

        private fun JSONObject.optNullableString(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    }
}

/** 전사 대기 목록(기기에 저장되어 앱이 재시작돼도 남는다). */
object TranscriptQueue {

    private const val FILE = "calltexttrigger_queue"
    private const val KEY_JOBS = "jobs"
    private const val KEY_LAST_CALL_END = "last_call_end"
    private const val KEY_DONE = "done_audio"
    private const val DONE_LIMIT = 500

    private val _jobs = MutableStateFlow<List<QueueJob>>(emptyList())
    val jobs: StateFlow<List<QueueJob>> = _jobs.asStateFlow()

    @Volatile
    private var loaded = false

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        val raw = prefs(context).getString(KEY_JOBS, null)
        _jobs.value = try {
            val array = JSONArray(raw ?: "[]")
            (0 until array.length()).map { QueueJob.fromJson(array.getJSONObject(it)) }
        } catch (e: JSONException) {
            emptyList()
        }
        loaded = true
    }

    @Synchronized
    fun add(context: Context, job: QueueJob) = save(context, _jobsLoaded(context) + job)

    @Synchronized
    fun update(context: Context, job: QueueJob) =
        save(context, _jobsLoaded(context).map { if (it.id == job.id) job else it })

    @Synchronized
    fun remove(context: Context, id: String) = save(context, _jobsLoaded(context).filterNot { it.id == id })

    @Synchronized
    fun clear(context: Context) = save(context, emptyList())

    /** 실행할 수 있는 가장 오래된 작업. */
    fun nextReady(context: Context, now: Long = System.currentTimeMillis()): QueueJob? =
        _jobsLoaded(context).filter { it.nextAttemptAt <= now }.minByOrNull { it.createdAt }

    /** 연결된 통화가 끝날 때마다 기록한다. 이보다 이전에 끝난 통화는 "가장 최근 통화"가 아니다. */
    fun markCallEnded(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_LAST_CALL_END, at).apply()
    }

    /** 저장에 성공한 녹음 파일 이름들(예전 통화 고르기 화면에서 "저장됨" 표시용). */
    fun doneAudio(context: Context): Set<String> =
        prefs(context).getString(KEY_DONE, null)?.split('\n')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    @Synchronized
    fun markDone(context: Context, audioFileName: String) {
        val list = (prefs(context).getString(KEY_DONE, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList())
            .filterNot { it == audioFileName } + audioFileName
        prefs(context).edit().putString(KEY_DONE, list.takeLast(DONE_LIMIT).joinToString("\n")).apply()
    }

    fun isLatestCall(context: Context, job: QueueJob): Boolean =
        job.callEndAt >= prefs(context).getLong(KEY_LAST_CALL_END, 0L) - 30_000

    private fun _jobsLoaded(context: Context): List<QueueJob> {
        load(context)
        return _jobs.value
    }

    private fun save(context: Context, jobs: List<QueueJob>) {
        _jobs.value = jobs
        val array = JSONArray().apply { jobs.forEach { put(it.toJson()) } }
        prefs(context).edit().putString(KEY_JOBS, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
