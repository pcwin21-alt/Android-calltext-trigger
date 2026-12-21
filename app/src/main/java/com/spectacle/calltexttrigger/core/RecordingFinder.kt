package com.spectacle.calltexttrigger.core

import android.content.Context
import android.provider.MediaStore
import android.util.Log
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** MediaStore에서 방금 끝난 통화의 녹음 파일을 찾는다. */
object RecordingFinder {

    private const val TAG = "RecordingFinder"

    data class Recording(
        val displayName: String,
        val relativePath: String,
        val durationMs: Long,
        /** 파일이 마지막으로 수정된 시각(ms). 통화 종료 시각에 가깝다. */
        val modifiedAt: Long = 0,
    )

    /** 최근 [days]일 동안의 통화 녹음 파일, 최신순. 예전 통화 고르기 화면용. */
    fun listRecent(context: Context, days: Int = 60, limit: Int = 300): List<Recording> {
        val sinceSec = System.currentTimeMillis() / 1000 - days * 86_400L
        val projection = arrayOf(
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DURATION,
        )
        val selection = "(${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?) " +
            "AND ${MediaStore.Audio.Media.DATE_MODIFIED} >= ?"
        val args = arrayOf("%Recordings/Call%", "Call/%", sinceSec.toString())
        val sort = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
        val out = mutableListOf<Recording>()
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, args, sort,
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val name = c.getString(0) ?: continue
                    out += Recording(name, c.getString(1).orEmpty(), c.getLong(3), c.getLong(2) * 1000)
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "오디오 읽기 권한 없음", e)
        }
        return out
    }

    /**
     * @param callStartMillis OFFHOOK이 된 시각. 녹음 파일이 통화 시작 시점에 만들어지는 경우에도 놓치지 않도록
     *        "생성 시각(DATE_ADDED) 15초 이내" 대신 "통화 시작 이후 추가 또는 수정된 파일"을 찾는다.
     */
    fun findRecent(context: Context, callStartMillis: Long): Recording? {
        val sinceSec = (callStartMillis / 1000) - 5
        val projection = arrayOf(
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DURATION,
        )
        val selection = "(${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?) " +
            "AND (${MediaStore.Audio.Media.DATE_ADDED} >= ? OR ${MediaStore.Audio.Media.DATE_MODIFIED} >= ?)"
        val args = arrayOf("%Recordings/Call%", "Call/%", sinceSec.toString(), sinceSec.toString())
        val sort = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
        return try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, args, sort,
            )?.use { c ->
                if (!c.moveToFirst()) return null
                Recording(
                    displayName = c.getString(0) ?: return null,
                    relativePath = c.getString(1).orEmpty(),
                    durationMs = c.getLong(4),
                )
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "오디오 읽기 권한 없음", e)
            null
        }
    }

    /** 녹음 파일명에서 통화 정보를 만든다. 형식이 달라도 최소한 이름은 채운다. */
    fun toCallInfo(recording: Recording, fallbackTime: LocalDateTime): CallInfo {
        val parsed = parseFileName(recording.displayName)
        return CallInfo(
            contactName = parsed?.first ?: recording.displayName.substringBeforeLast('.'),
            callTime = parsed?.second ?: fallbackTime,
            durationText = formatDuration(recording.durationMs),
            audioFileName = recording.displayName,
        )
    }

    private val NAME_PATTERN = Regex("""^(?:통화\s*녹음\s*)?(.+?)_(\d{6})_(\d{6})\.\w+$""")
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMddHHmmss")

    /** "통화 녹음 홍길동_261220_143012.m4a" → ("홍길동", 2026-12-20T14:30:12). 실제 기기 형식은 확인 필요. */
    fun parseFileName(fileName: String): Pair<String, LocalDateTime?>? {
        val m = NAME_PATTERN.matchEntire(fileName.trim()) ?: return null
        val name = m.groupValues[1].trim().ifEmpty { return null }
        val time = runCatching { LocalDateTime.parse(m.groupValues[2] + m.groupValues[3], STAMP) }.getOrNull()
        return name to time
    }

    fun formatDuration(ms: Long): String? {
        if (ms <= 0) return null
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
