package com.spectacle.calltexttrigger.config

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 저장 파일 형식. mimeType은 SAF createFile()에 넘기는 값이다. */
enum class ExportFormat(val extension: String, val mimeType: String, val label: String) {
    MARKDOWN("md", "text/markdown", "Markdown (.md)"),
    TEXT("txt", "text/plain", "텍스트 (.txt)");

    companion object {
        fun fromName(name: String?): ExportFormat = entries.firstOrNull { it.name == name } ?: MARKDOWN
    }
}

/**
 * 삼성 전화 앱에서 찾을 버튼 문구와 자동화 허용 범위. One UI 업데이트로 바뀌면 설정 화면에서 고친다.
 * 리스트 앞쪽일수록 우선순위가 높다(완전 일치 → 짧은 부분 일치 순으로 찾는다).
 *
 * [callLogTab], [callDetailButton], [transcribingHints]의 기본값은 실제 기기 덤프로 확인하지 않은 추정값이다.
 */
data class UiKeywords(
    val openTranscriptButton: List<String>,
    val startTranscribeButton: List<String>,
    val callLogTab: List<String>,
    val callDetailButton: List<String>,
    val transcribingHints: List<String>,
    /** 자동화 중 이 패키지들 밖으로 화면이 바뀌면 중단한다. */
    val allowedPackages: List<String>,
) {
    fun toJson(): String = JSONObject()
        .put(KEY_OPEN, JSONArray(openTranscriptButton))
        .put(KEY_START, JSONArray(startTranscribeButton))
        .put(KEY_TAB, JSONArray(callLogTab))
        .put(KEY_DETAIL, JSONArray(callDetailButton))
        .put(KEY_HINTS, JSONArray(transcribingHints))
        .put(KEY_PACKAGES, JSONArray(allowedPackages))
        .toString()

    companion object {
        private const val KEY_OPEN = "openTranscriptBtn"
        private const val KEY_START = "startTranscribeBtn"
        private const val KEY_TAB = "callLogTab"
        private const val KEY_DETAIL = "callDetailBtn"
        private const val KEY_HINTS = "transcribingHints"
        private const val KEY_PACKAGES = "allowedPackages"

        val DEFAULT = UiKeywords(
            openTranscriptButton = listOf("통화 녹음 및 텍스트 보기", "텍스트 보기"),
            startTranscribeButton = listOf("텍스트 변환", "변환"),
            callLogTab = listOf("최근 기록"),
            callDetailButton = listOf("상세 정보"),
            transcribingHints = listOf("변환 중", "변환하는 중"),
            allowedPackages = listOf(
                "com.samsung.android.dialer",
                "com.samsung.android.incallui",
                "com.sec.android.app.voicenote",
            ),
        )

        /**
         * 필수 항목(열기·변환 버튼, 허용 패키지)이 비면 기본값을 쓴다.
         * 선택 항목은 저장된 키가 있으면 빈 목록도 그대로 존중한다(사용자가 일부러 비운 경우).
         */
        fun fromJson(json: String?): UiKeywords {
            if (json.isNullOrBlank()) return DEFAULT
            return try {
                val obj = JSONObject(json)
                UiKeywords(
                    openTranscriptButton = obj.stringList(KEY_OPEN).orEmpty().ifEmpty { DEFAULT.openTranscriptButton },
                    startTranscribeButton = obj.stringList(KEY_START).orEmpty().ifEmpty { DEFAULT.startTranscribeButton },
                    callLogTab = obj.stringList(KEY_TAB) ?: DEFAULT.callLogTab,
                    callDetailButton = obj.stringList(KEY_DETAIL) ?: DEFAULT.callDetailButton,
                    transcribingHints = obj.stringList(KEY_HINTS) ?: DEFAULT.transcribingHints,
                    allowedPackages = obj.stringList(KEY_PACKAGES).orEmpty().ifEmpty { DEFAULT.allowedPackages },
                )
            } catch (e: JSONException) {
                DEFAULT
            }
        }

        /** 키가 없으면 null(=기본값 사용), 있으면 비어 있을 수 있는 목록. */
        private fun JSONObject.stringList(key: String): List<String>? {
            if (!has(key)) return null
            val array = optJSONArray(key) ?: return emptyList()
            return (0 until array.length())
                .map { array.optString(it).trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }
    }
}

/** 화면과 서비스가 공유하는 설정 스냅샷. */
data class AppSettings(
    val saveFolderUri: Uri?,
    val exportFormat: ExportFormat,
    val keywords: UiKeywords,
    /** 통화 종료 자동 감지 사용 여부(기본 켜짐) */
    val monitoringEnabled: Boolean,
    /** true면 새 통화 녹음 파일이 확인된 통화만 묻는다(기본 꺼짐: 연결된 모든 통화를 묻는다) */
    val requireRecording: Boolean,
)

/** 설계안에 고정값으로 정한 타이밍. 기기 테스트 후 조정이 필요하면 여기만 고친다. */
object BotTimings {
    /** 통화 종료 후 MediaStore 조회까지 대기 */
    const val RECORDING_QUERY_DELAY_MS = 2_000L
    /** 녹음 파일을 "방금 생긴 파일"로 인정하는 범위 */
    const val RECORDING_FRESH_WINDOW_MS = 15_000L
    /** 플로팅 카드 자동 소멸 */
    const val PROMPT_TIMEOUT_MS = 15_000L
    /** 전사 완료 대기 폴링 간격 / 최대 대기 */
    const val TRANSCRIBE_POLL_INTERVAL_MS = 1_000L
    const val TRANSCRIBE_TIMEOUT_MS = 45_000L
    /** 스크롤 후 렌더링 대기 */
    const val SCROLL_SETTLE_MS = 500L
}

/**
 * SharedPreferences 기반 설정 저장소. 앱 전체에서 하나의 인스턴스를 쓴다.
 * 접근성 서비스처럼 동기적으로 값을 읽어야 하는 곳은 [current], 화면은 [state]를 쓴다.
 */
class AppPreferences private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    fun setSaveFolderUri(uri: Uri?) = update { putString(KEY_FOLDER_URI, uri?.toString()) }

    fun setExportFormat(format: ExportFormat) = update { putString(KEY_FORMAT, format.name) }

    fun setKeywords(keywords: UiKeywords) = update { putString(KEY_KEYWORDS, keywords.toJson()) }

    fun resetKeywords() = update { remove(KEY_KEYWORDS) }

    fun setMonitoringEnabled(enabled: Boolean) = update { putBoolean(KEY_MONITORING, enabled) }

    fun setRequireRecording(enabled: Boolean) = update { putBoolean(KEY_REQUIRE_RECORDING, enabled) }

    private inline fun update(crossinline block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit { block() }
        _state.value = load()
    }

    private fun load(): AppSettings = AppSettings(
        saveFolderUri = prefs.getString(KEY_FOLDER_URI, null)?.toUri(),
        exportFormat = ExportFormat.fromName(prefs.getString(KEY_FORMAT, null)),
        keywords = UiKeywords.fromJson(prefs.getString(KEY_KEYWORDS, null)),
        monitoringEnabled = prefs.getBoolean(KEY_MONITORING, true),
        requireRecording = prefs.getBoolean(KEY_REQUIRE_RECORDING, false),
    )

    companion object {
        private const val FILE_NAME = "calltexttrigger_prefs"
        private const val KEY_FOLDER_URI = "save_folder_uri"
        private const val KEY_FORMAT = "export_format"
        private const val KEY_KEYWORDS = "ui_keywords_json"
        private const val KEY_MONITORING = "monitoring_enabled"
        private const val KEY_REQUIRE_RECORDING = "require_recording"

        @Volatile
        private var instance: AppPreferences? = null

        fun get(context: Context): AppPreferences =
            instance ?: synchronized(this) {
                instance ?: AppPreferences(context).also { instance = it }
            }
    }
}
