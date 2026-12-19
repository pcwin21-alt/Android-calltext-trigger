package com.spectacle.calltexttrigger.export

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.spectacle.calltexttrigger.config.ExportFormat
import com.spectacle.calltexttrigger.core.SpeakerSide
import com.spectacle.calltexttrigger.core.TranscriptLine
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class ExportRequest(
    val contactName: String,
    val callTime: LocalDateTime,
    val durationText: String?,
    val audioFileName: String?,
    val memo: String?,
    val lines: List<TranscriptLine>,
    val format: ExportFormat,
)

data class ExportResult(val displayName: String, val uri: Uri, val mimeType: String)

object FileExporter {

    private val FILE_TS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private val META_TS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val ILLEGAL = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

    const val DEBUG_DIR = "_debug"

    // ------------------------------------------------------------------ 순수 함수(단위 테스트 대상)

    fun sanitize(name: String): String =
        name.replace(ILLEGAL, "_").trim().trim('.').take(60).ifBlank { "상대방" }

    fun baseName(req: ExportRequest): String = "${req.callTime.format(FILE_TS)}_${sanitize(req.contactName)}"

    fun speakerName(line: TranscriptLine, contactName: String): String = line.label ?: when (line.side) {
        SpeakerSide.ME -> "나"
        SpeakerSide.OTHER -> contactName
        SpeakerSide.UNKNOWN -> "?"
    }

    fun render(req: ExportRequest): String = when (req.format) {
        ExportFormat.MARKDOWN -> renderMarkdown(req)
        ExportFormat.TEXT -> renderText(req)
    }

    private fun yamlQuote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun renderMarkdown(req: ExportRequest): String = buildString {
        appendLine("---")
        appendLine("date: ${req.callTime.format(META_TS)}")
        appendLine("contact: ${yamlQuote(req.contactName)}")
        req.durationText?.let { appendLine("duration: ${yamlQuote(it)}") } // 03:42를 따옴표 없이 쓰면 YAML 1.1에서 숫자로 읽힌다
        req.audioFileName?.let { appendLine("audio_file: ${yamlQuote(it)}") }
        req.memo?.let { appendLine("memo: ${yamlQuote(it)}") }
        appendLine("source: samsung_call_transcript")
        appendLine("---")
        appendLine()
        appendLine("# 통화 기록: ${req.contactName} (${req.callTime.format(DAY)})")
        appendLine()
        req.memo?.let { memo ->
            appendLine("## 메모")
            appendLine()
            appendLine(memo)
            appendLine()
            appendLine("## 전사")
            appendLine()
        }
        req.lines.forEach { line ->
            val time = line.time?.let { "`$it` " }.orEmpty()
            appendLine("- $time**[${speakerName(line, req.contactName)}]** ${line.text}")
        }
    }

    private fun renderText(req: ExportRequest): String = buildString {
        appendLine("통화 기록: ${req.contactName}")
        appendLine("일시: ${req.callTime.format(META_TS)}")
        req.durationText?.let { appendLine("통화 시간: $it") }
        req.audioFileName?.let { appendLine("녹음 파일: $it") }
        req.memo?.let {
            appendLine()
            appendLine("[메모]")
            appendLine(it)
        }
        appendLine()
        appendLine("[전사]")
        req.lines.forEach { line ->
            val time = line.time?.let { "($it) " }.orEmpty()
            appendLine("$time[${speakerName(line, req.contactName)}] ${line.text}")
        }
    }

    // ------------------------------------------------------------------ SAF 쓰기

    @Throws(IOException::class)
    fun write(context: Context, treeUri: Uri, req: ExportRequest): ExportResult =
        writeRaw(context, openDir(context, treeUri), baseName(req), req.format, render(req))

    /** 디버그 덤프는 볼트를 어지럽히지 않도록 _debug 하위 폴더에 저장한다. */
    @Throws(IOException::class)
    fun writeDebug(context: Context, treeUri: Uri, baseName: String, content: String): ExportResult {
        val root = openDir(context, treeUri)
        val dir = root.findFile(DEBUG_DIR)?.takeIf { it.isDirectory }
            ?: root.createDirectory(DEBUG_DIR)
            ?: throw IOException("_debug 폴더를 만들 수 없습니다.")
        return writeRaw(context, dir, baseName, ExportFormat.TEXT, content)
    }

    @Throws(IOException::class)
    fun writeTest(context: Context, treeUri: Uri, baseName: String, format: ExportFormat, content: String): ExportResult =
        writeRaw(context, openDir(context, treeUri), baseName, format, content)

    private fun openDir(context: Context, treeUri: Uri): DocumentFile {
        val dir = DocumentFile.fromTreeUri(context, treeUri) ?: throw IOException("저장 폴더를 열 수 없습니다.")
        if (!dir.canWrite()) throw IOException("저장 폴더에 쓰기 권한이 없습니다. 설정에서 폴더를 다시 선택하세요.")
        return dir
    }

    private fun writeRaw(
        context: Context,
        dir: DocumentFile,
        baseName: String,
        format: ExportFormat,
        content: String,
    ): ExportResult {
        val name = uniqueName(dir, baseName, format.extension)
        val file = dir.createFile(format.mimeType, name) ?: throw IOException("파일을 만들 수 없습니다: $name")
        context.contentResolver.openOutputStream(file.uri, "w")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            ?: throw IOException("파일 스트림을 열 수 없습니다.")
        return ExportResult(file.name ?: name, file.uri, format.mimeType)
    }

    private fun uniqueName(dir: DocumentFile, base: String, ext: String): String {
        var candidate = "$base.$ext"
        var i = 2
        while (dir.findFile(candidate) != null && i < 100) {
            candidate = "${base}_$i.$ext"
            i++
        }
        return candidate
    }
}
