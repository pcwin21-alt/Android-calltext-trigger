package com.spectacle.calltexttrigger.service

import android.app.KeyguardManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.spectacle.calltexttrigger.config.AppPreferences
import com.spectacle.calltexttrigger.config.BotTimings
import com.spectacle.calltexttrigger.core.BotState
import com.spectacle.calltexttrigger.core.BotStateStore
import com.spectacle.calltexttrigger.core.CallInfo
import com.spectacle.calltexttrigger.core.RecordingFinder
import com.spectacle.calltexttrigger.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

/**
 * 통화 종료(OFFHOOK → IDLE)를 감지하는 포그라운드 서비스.
 * 녹음 파일이 새로 생긴 통화만 골라 화면 상태에 따라 플로팅 카드 또는 알림으로 전사 여부를 묻는다.
 */
class CallMonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var telephony: TelephonyManager? = null
    private var callback: TelephonyCallback? = null
    private var lastState = TelephonyManager.CALL_STATE_IDLE
    private var offhookAt = 0L
    private var lookupJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.ID_MONITOR,
                NotificationHelper.monitorNotification(this),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 실패", e)
            stopSelf()
            return START_NOT_STICKY
        }
        registerCallState()
        return START_STICKY
    }

    private fun registerCallState() {
        if (callback != null) return
        val tm = getSystemService(TelephonyManager::class.java) ?: return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) = handleCallState(state)
        }
        try {
            tm.registerTelephonyCallback(ContextCompat.getMainExecutor(this), cb)
            telephony = tm
            callback = cb
            Log.i(TAG, "통화 상태 감시 시작")
        } catch (e: SecurityException) {
            Toast.makeText(this, "전화 상태 권한이 없어 통화 감지를 시작하지 못했습니다.", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun handleCallState(state: Int) {
        val previous = lastState
        lastState = state
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> if (previous != TelephonyManager.CALL_STATE_OFFHOOK) {
                offhookAt = System.currentTimeMillis()
            }
            TelephonyManager.CALL_STATE_IDLE -> if (previous == TelephonyManager.CALL_STATE_OFFHOOK) {
                // 통화가 연결됐다가 끝난 경우만(부재중·거절은 OFFHOOK을 거치지 않는다)
                onCallEnded(offhookAt)
            }
        }
    }

    private fun onCallEnded(callStart: Long) {
        lookupJob?.cancel()
        lookupJob = scope.launch {
            delay(BotTimings.RECORDING_QUERY_DELAY_MS)
            // MediaStore 반영이 늦을 수 있어 몇 번 다시 확인한다(최대 약 10초).
            var recording: RecordingFinder.Recording? = null
            for (attempt in 0 until RECORDING_ATTEMPTS) {
                recording = withContext(Dispatchers.IO) { RecordingFinder.findRecent(this@CallMonitorService, callStart) }
                if (recording != null) break
                delay(RECORDING_RETRY_MS)
            }
            if (recording == null) {
                Log.i(TAG, "새 통화 녹음이 없어 묻지 않음")
                return@launch
            }
            if (BotStateStore.state.value != BotState.IDLE) {
                Log.i(TAG, "다른 작업 진행 중이라 건너뜀")
                return@launch
            }
            present(RecordingFinder.toCallInfo(recording, LocalDateTime.now()))
        }
    }

    /** 화면이 켜져 있고 잠금 해제 상태면 플로팅 카드, 아니면 알림으로 묻는다. */
    private fun present(call: CallInfo) {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val usable = power?.isInteractive == true && keyguard?.isKeyguardLocked != true
        if (usable) {
            runCatching { startService(FloatingPromptService.promptIntent(this, call)) }
                .onFailure {
                    Log.w(TAG, "플로팅 카드 실패, 알림으로 대체", it)
                    NotificationHelper.notifyPrompt(this, call)
                }
        } else {
            NotificationHelper.notifyPrompt(this, call)
        }
    }

    override fun onDestroy() {
        callback?.let { cb -> runCatching { telephony?.unregisterTelephonyCallback(cb) } }
        callback = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CallMonitor"
        private const val ACTION_STOP = "com.spectacle.calltexttrigger.STOP_MONITOR"
        private const val RECORDING_ATTEMPTS = 5
        private const val RECORDING_RETRY_MS = 2_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CallMonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CallMonitorService::class.java))
        }

        /** 설정이 켜져 있으면 시작(앱 실행·부팅·업데이트 시). */
        fun startIfEnabled(context: Context) {
            if (AppPreferences.get(context).current.monitoringEnabled) {
                runCatching { start(context) }.onFailure { Log.w(TAG, "감시 서비스 시작 실패", it) }
            }
        }
    }
}
