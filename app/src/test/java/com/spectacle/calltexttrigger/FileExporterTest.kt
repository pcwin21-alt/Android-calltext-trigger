package com.spectacle.calltexttrigger

import com.spectacle.calltexttrigger.config.ExportFormat
import com.spectacle.calltexttrigger.core.SpeakerSide
import com.spectacle.calltexttrigger.core.TranscriptLine
import com.spectacle.calltexttrigger.export.ExportRequest
import com.spectacle.calltexttrigger.export.FileExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class FileExporterTest {

    private fun request(format: ExportFormat, memo: String? = "견적 다음 주 화요일까지") = ExportRequest(
        contactName = "홍길동",
        callTime = LocalDateTime.of(2026, 12, 20, 14, 30, 12),
        durationText = "03:42",
        audioFileName = "통화 녹음 홍길동_261220_143012.m4a",
        memo = memo,
        lines = listOf(
            TranscriptLine(SpeakerSide.ME, "네, 여보세요.", time = "00:01"),
            TranscriptLine(SpeakerSide.OTHER, "방금 보내드린 자료 확인하셨나요?"),
        ),
        format = format,
    )

    @Test fun fileNameFollowsSpec() {
        assertEquals("20261220_143012_홍길동", FileExporter.baseName(request(ExportFormat.MARKDOWN)))
        assertEquals("a_b_c", FileExporter.sanitize("a/b:c"))
    }

    @Test fun markdownHasFrontmatterMemoAndSpeakers() {
        val md = FileExporter.render(request(ExportFormat.MARKDOWN))
        assertTrue(md.startsWith("---\ndate: 2026-12-20 14:30:12\ncontact: \"홍길동\"\nduration: \"03:42\""))
        assertTrue(md.contains("memo: \"견적 다음 주 화요일까지\""))
        assertTrue(md.contains("## 메모\n\n견적 다음 주 화요일까지\n\n## 전사"))
        assertTrue(md.contains("- `00:01` **[나]** 네, 여보세요."))
        assertTrue(md.contains("- **[홍길동]** 방금 보내드린 자료 확인하셨나요?"))
    }

    @Test fun markdownWithoutMemoHasNoMemoSection() {
        val md = FileExporter.render(request(ExportFormat.MARKDOWN, memo = null))
        assertFalse(md.contains("memo:"))
        assertFalse(md.contains("## 메모"))
    }

    @Test fun textFormat() {
        val txt = FileExporter.render(request(ExportFormat.TEXT))
        assertTrue(txt.contains("[메모]\n견적 다음 주 화요일까지"))
        assertTrue(txt.contains("(00:01) [나] 네, 여보세요."))
    }
}
