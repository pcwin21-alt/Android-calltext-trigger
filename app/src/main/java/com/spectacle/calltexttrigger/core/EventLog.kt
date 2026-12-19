package com.spectacle.calltexttrigger.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 앱 화면에서 볼 수 있는 감지·실행 기록(최근 40줄). PC 없이 "어디서 멈췄는지" 확인하기 위한 것.
 * 이름·번호는 남기지 않는다.
 */
object EventLog {

    private const val TAG = "EventLog"
    private const val FILE = "calltexttrigger_events"
    private const val KEY = "lines"
    private const val MAX = 40
    private val TS: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val raw = prefs(context).getString(KEY, null).orEmpty()
        _lines.value = raw.lines().filter { it.isNotBlank() }
        loaded = true
    }

    @Synchronized
    fun add(context: Context, message: String) {
        load(context)
        Log.i(TAG, message)
        val line = "${LocalDateTime.now().format(TS)}  $message"
        val next = (listOf(line) + _lines.value).take(MAX)
        _lines.value = next
        prefs(context).edit().putString(KEY, next.joinToString("\n")).apply()
    }

    @Synchronized
    fun clear(context: Context) {
        _lines.value = emptyList()
        prefs(context).edit().remove(KEY).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
