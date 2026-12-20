package com.spectacle.calltexttrigger

import com.spectacle.calltexttrigger.core.CallEntryMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CallEntryMatcherTest {

    private val t = LocalDateTime.of(2026, 12, 20, 16, 46)

    @Test
    fun nameMatchesSubstringAndPhoneDigits() {
        assertTrue(CallEntryMatcher.nameMatches("홍길동 휴대전화 오후 4:46", "홍길동"))
        assertTrue(CallEntryMatcher.nameMatches("010-1234-5678 오후 4:46", "01012345678"))
        assertFalse(CallEntryMatcher.nameMatches("김철수 오후 4:46", "홍길동"))
        assertFalse(CallEntryMatcher.nameMatches("김철수", null))
        assertFalse(CallEntryMatcher.nameMatches("12:34", "1234"))
    }

    @Test
    fun timeMatchesWithinSpreadBothFormats() {
        val keys = CallEntryMatcher.timeKeys(t)
        assertTrue(CallEntryMatcher.timeMatches("오후 4:46", keys))
        assertTrue(CallEntryMatcher.timeMatches("16:48", keys))
        assertTrue(CallEntryMatcher.timeMatches("오후 4:44", keys))
        assertFalse(CallEntryMatcher.timeMatches("오후 4:49", keys))
        assertFalse(CallEntryMatcher.timeMatches("14:46", keys))
        assertTrue(CallEntryMatcher.timeKeys(null).isEmpty())
    }

    @Test
    fun scorePrefersNameThenTime() {
        val keys = CallEntryMatcher.timeKeys(t)
        assertEquals(3, CallEntryMatcher.score("홍길동 오후 4:46", "홍길동", keys).value)
        assertEquals(2, CallEntryMatcher.score("홍길동 오전 9:10", "홍길동", keys).value)
        assertEquals(1, CallEntryMatcher.score("김철수 오후 4:46", "홍길동", keys).value)
    }
}
