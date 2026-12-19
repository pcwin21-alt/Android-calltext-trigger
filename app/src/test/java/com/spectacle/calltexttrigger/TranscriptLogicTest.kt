package com.spectacle.calltexttrigger

import com.spectacle.calltexttrigger.core.RecordingFinder
import com.spectacle.calltexttrigger.core.SpeakerSide
import com.spectacle.calltexttrigger.core.TranscriptLine
import com.spectacle.calltexttrigger.core.TranscriptLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class TranscriptLogicTest {

    private fun me(t: String) = TranscriptLine(SpeakerSide.ME, t)
    private fun other(t: String) = TranscriptLine(SpeakerSide.OTHER, t)

    @Test fun mergeRemovesScrollOverlap() {
        val acc = listOf(me("여보세요"), other("자료 보셨어요?"), me("네 봤습니다"))
        val page = listOf(other("자료 보셨어요?"), me("네 봤습니다"), other("좋습니다"))
        assertEquals(acc + other("좋습니다"), TranscriptLogic.merge(acc, page))
    }

    @Test fun mergeAppendsWhenNoOverlap() {
        assertEquals(listOf(me("a"), other("b")), TranscriptLogic.merge(listOf(me("a")), listOf(other("b"))))
    }

    @Test fun mergeIgnoresFullyRepeatedPage() {
        val acc = listOf(me("a"), other("b"))
        assertEquals(acc, TranscriptLogic.merge(acc, listOf(me("a"), other("b"))))
    }

    @Test fun sideIsRelativeToContainerNotScreen() {
        // 폴드 메인 화면 오른쪽 절반(1100~2200)에 전사 목록이 있을 때
        assertEquals(SpeakerSide.OTHER, TranscriptLogic.sideOf(1130, 1600, 1100, 2200))
        assertEquals(SpeakerSide.ME, TranscriptLogic.sideOf(1700, 2170, 1100, 2200))
        assertEquals(SpeakerSide.UNKNOWN, TranscriptLogic.sideOf(1120, 2180, 1100, 2200))
    }

    @Test fun parsesSamsungRecordingName() {
        val (name, time) = RecordingFinder.parseFileName("통화 녹음 홍길동_261220_143012.m4a")!!
        assertEquals("홍길동", name)
        assertEquals(LocalDateTime.of(2026, 12, 20, 14, 30, 12), time)
        assertEquals("010-1234-5678", RecordingFinder.parseFileName("통화 녹음 010-1234-5678_261220_143012.m4a")!!.first)
        assertNull(RecordingFinder.parseFileName("memo.m4a"))
    }

    @Test fun formatsDuration() {
        assertEquals("03:42", RecordingFinder.formatDuration(222_000))
        assertEquals("1:02:03", RecordingFinder.formatDuration(3_723_000))
        assertNull(RecordingFinder.formatDuration(0))
    }
}
