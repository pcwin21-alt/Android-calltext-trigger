package com.spectacle.calltexttrigger.util

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.spectacle.calltexttrigger.MainActivity
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.export.ExportResult
import com.spectacle.calltexttrigger.service.FloatingPromptService
import com.spectacle.calltexttrigger.service.QueueActionReceiver

object NotificationHelper {

    const val CHANNEL_MONITOR = "monitor"
    const val CHANNEL_PROMPT = "prompt"
    const val CHANNEL_RESULT = "result"
    const val CHANNEL_QUEUE = "queue"

    const val ID_MONITOR = 1
    private const val ID_PROMPT = 2
    private const val ID_RESULT = 3
    private const val ID_QUEUE = 4

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_MONITOR, "통화 감시(상시)", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "통화 종료를 감지하는 동안 표시되는 고정 알림"
                    setShowBadge(false)
                },
                NotificationChannel(CHANNEL_PROMPT, "전사 요청", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "화면이 꺼졌거나 잠겨 있을 때 통화 전사 여부를 묻는 알림"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
                NotificationChannel(CHANNEL_RESULT, "전사 결과", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "저장 완료, 실패, 시간 초과 알림"
                },
                NotificationChannel(CHANNEL_QUEUE, "전사 대기", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "폰을 쓰지 않는 틈을 기다리는 전사 대기 건수"
                    setShowBadge(false)
                },
            ),
        )
    }

    /** 포그라운드 서비스용 상시 알림. */
    fun monitorNotification(context: Context): Notification {
        ensureChannels(context)
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("통화 종료 감지 중")
            .setContentText("녹음된 통화가 끝나면 전사 여부를 묻습니다.")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
    }

    /** 잠금/화면 꺼짐 폴백: 누르면(잠금 해제 후) 메모 입력이 있는 플로팅 카드를 띄운다. */
    fun notifyPrompt(context: Context, call: CallInfo) {
        val intent = FloatingPromptService.promptIntent(context, call)
        val pending = PendingIntent.getService(
            context, 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = "${call.contactName} 통화 전사·저장하기"
        val text = listOfNotNull(call.durationText?.let { "통화 $it" }, "눌러서 전사 여부와 메모를 입력하세요").joinToString(" · ")
        post(
            context, ID_PROMPT,
            NotificationCompat.Builder(context, CHANNEL_PROMPT)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pending)
                .addAction(0, "전사·저장", pending)
                .setAutoCancel(true)
                .setTimeoutAfter(10 * 60 * 1000L)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH),
        )
    }

    /** 대기 중인 전사 건수 알림. 0이면 지운다. */
    fun updateQueue(context: Context, count: Int) {
        if (count <= 0) {
            NotificationManagerCompat.from(context).cancel(ID_QUEUE)
            return
        }
        val open = PendingIntent.getActivity(
            context, 10,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            context, ID_QUEUE,
            NotificationCompat.Builder(context, CHANNEL_QUEUE)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setContentTitle("대기 중 전사 ${count}건")
                .setContentText("폰을 내려놓으면 3초 카운트다운 후 처리합니다. 만지면 미룹니다.")
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(open)
                .addAction(0, "지금 처리", queueAction(context, QueueActionReceiver.ACTION_NOW, 11))
                .addAction(0, "모두 취소", queueAction(context, QueueActionReceiver.ACTION_CLEAR, 12)),
        )
    }

    private fun queueAction(context: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, code,
            Intent(context, QueueActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun cancelPrompt(context: Context) {
        NotificationManagerCompat.from(context).cancel(ID_PROMPT)
    }

    fun notifySuccess(context: Context, result: ExportResult, lineCount: Int) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(result.uri, result.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            context, 2, view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            context, ID_RESULT,
            NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("전사 저장 완료 (${lineCount}줄)")
                .setContentText(result.displayName)
                .setContentIntent(pending)
                .setAutoCancel(true),
        )
    }

    fun notifyFailure(context: Context, message: String) {
        post(
            context, ID_RESULT,
            NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("전사 저장 실패")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true),
        )
    }

    fun notifyTimeout(context: Context, message: String) {
        post(
            context, ID_RESULT,
            NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("전사가 길어지고 있습니다")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true),
        )
    }

    @SuppressLint("MissingPermission")
    private fun post(context: Context, id: Int, builder: NotificationCompat.Builder) {
        ensureChannels(context)
        if (!PermissionChecker.isGranted(context, Manifest.permission.POST_NOTIFICATIONS) &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
        ) return
        NotificationManagerCompat.from(context).notify(id, builder.build())
    }
}
