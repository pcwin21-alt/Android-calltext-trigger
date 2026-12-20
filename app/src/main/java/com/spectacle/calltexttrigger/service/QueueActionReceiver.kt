package com.spectacle.calltexttrigger.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.TranscriptQueue
import com.spectacle.calltexttrigger.util.NotificationHelper

/** "대기 중 전사" 알림의 [지금 처리]/[모두 취소]. */
class QueueActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        TranscriptQueue.load(context)
        when (intent.action) {
            ACTION_NOW -> {
                val bot = TranscriptBotService.instance
                if (bot == null) {
                    Toast.makeText(context, "접근성 서비스가 꺼져 있어 처리할 수 없습니다.", Toast.LENGTH_LONG).show()
                } else {
                    EventLog.add(context, "알림에서 [지금 처리]")
                    bot.processNow()
                }
            }
            ACTION_CLEAR -> {
                val n = TranscriptQueue.jobs.value.size
                TranscriptQueue.clear(context)
                NotificationHelper.updateQueue(context, 0)
                EventLog.add(context, "대기 중 전사 ${n}건 모두 취소")
            }
        }
    }

    companion object {
        const val ACTION_NOW = "com.spectacle.calltexttrigger.QUEUE_NOW"
        const val ACTION_CLEAR = "com.spectacle.calltexttrigger.QUEUE_CLEAR"
    }
}
