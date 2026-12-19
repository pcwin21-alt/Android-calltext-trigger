package com.spectacle.calltexttrigger.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 재부팅·앱 업데이트 후 통화 감시를 다시 켠다(설정에서 켜 둔 경우만). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> CallMonitorService.startIfEnabled(context)
        }
    }
}
