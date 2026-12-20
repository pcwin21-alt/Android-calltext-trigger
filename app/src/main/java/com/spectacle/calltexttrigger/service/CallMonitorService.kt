package com.spectacle.calltexttrigger.service

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import com.spectacle.calltexttrigger.core.EventLog
import com.spectacle.calltexttrigger.core.TranscriptQueue
import com.spectacle.calltexttrigger.core.RecordingFinder
import com.spectacle.calltexttrigger.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var pendingCall: CallInfo? = null
    private var pendingUntil = 0L
    private var unlockRegistered = false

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
            EventLog.add(this, "통화 감시 시작 실패: ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        registerCallState()
        _running.value = callback != null
        if (!unlockRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ContextCompat.registerReceiver(this, unlockReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            unlockRegistered = true
        }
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
            EventLog.add(this, "통화 감시 시작")
        } catch (e: SecurityException) {
            EventLog.add(this, "통화 감시 실패: 전화 상태 권한 없음")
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
                EventLog.add(this, "통화 연결 감지")
            }
            TelephonyManager.CALL_STATE_IDLE -> if (previous == TelephonyManager.CALL_STATE_OFFHOOK) {
                // 통화가 연결됐다가 끝난 경우만(부재중·거절은 OFFHOOK을 거치지 않는다)
                onCallEnded(offhookAt)
            }
        }
    }

    private fun onCallEnded(callStart: Long) {
        val callEnd = System.currentTimeMillis()
        TranscriptQueue.markCallEnded(this, callEnd)
        val talkedSec = (callEnd - callStart) / 1000
        EventLog.add(this, "통화 종료 감지 (연결 후 약 ${talkedSec}초)")
        lookupJob?.cancel()
        lookupJob = scope.launch {
            delay(BotTimings.RECORDING_QUERY_DELAY_MS)
            val requireRecording = AppPreferences.get(this@CallMonitorService).current.requireRecording
            // 녹음 파일은 이름·통화 시간을 채우는 데 쓴다. 기본 설정에서는 없어도 묻는다.
            val attempts = if (requireRecording) RECORDING_ATTEMPTS else 2
            var recording: RecordingFinder.Recording? = null
            for (attempt in 0 until attempts) {
                recording = withContext(Dispatchers.IO) { RecordingFinder.findRecent(this@CallMonitorService, callStart) }
                if (recording != null) break
                delay(RECORDING_RETRY_MS)
            }
            if (recording != null) {
                EventLog.add(this@CallMonitorService, "통화 녹음 파일 확인됨 (${recording.relativePath})")
            } else {
                EventLog.add(this@CallMonitorService, "통화 녹음 파일을 찾지 못함 (자동 녹음이 꺼져 있거나 아직 저장 전)")
                if (requireRecording) {
                    EventLog.add(this@CallMonitorService, "'녹음 있을 때만 묻기'가 켜져 있어 묻지 않음")
                    return@launch
                }
            }
            BotStateStore.clearStaleForNewCall()?.let { EventLog.add(this@CallMonitorService, it) }
            if (BotStateStore.state.value != BotState.IDLE) {
                EventLog.add(this@CallMonitorService, "다른 작업 진행 중(${BotStateStore.state.value})이라 건너뜀")
                return@launch
            }
            val call = recording?.let { RecordingFinder.toCallInfo(it, LocalDateTime.now()) }
                ?: CallInfo(
                    contactName = CallInfo.UNKNOWN_CONTACT,
                    callTime = LocalDateTime.now().minusSeconds(talkedSec),
                    durationText = RecordingFinder.formatDuration(callEnd - callStart),
                    audioFileName = null,
                )
            present(call.copy(endedAt = callEnd))
        }
    }

    /**
     * 화면이 켜져 있고 잠금 해제 상태면 바로 플로팅 카드.
     * 아니면 알림을 띄우고, 3분 안에 잠금을 풀면 그때 카드를 띄운다
     * (통화 중 근접 센서로 화면이 꺼지거나 잠긴 상태에서 받은 전화가 흔하다).
     */
    private fun present(call: CallInfo) {
        if (isScreenUsable()) {
            showCard(call)
        } else {
            EventLog.add(this, "화면이 꺼졌거나 잠김 → 알림 표시, 잠금 해제하면 카드 표시")
            NotificationHelper.notifyPrompt(this, call)
            pendingCall = call
            pendingUntil = System.currentTimeMillis() + PENDING_WINDOW_MS
        }
    }

    private fun showCard(call: CallInfo) {
        pendingCall = null
        runCatching { startService(FloatingPromptService.promptIntent(this, call)) }
            .onFailure {
                EventLog.add(this, "카드 서비스 시작 실패(${it.javaClass.simpleName}) → 알림으로 대체")
                NotificationHelper.notifyPrompt(this, call)
            }
    }

    private fun isScreenUsable(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val call = pendingCall ?: return
            if (System.currentTimeMillis() > pendingUntil) {
                pendingCall = null
                return
            }
            if (!isScreenUsable()) return
            BotStateStore.clearStaleForNewCall()?.let { EventLog.add(this@CallMonitorService, it) }
            if (BotStateStore.state.value != BotState.IDLE) return
            EventLog.add(this@CallMonitorService, "잠금 해제 감지 → 카드 표시")
            // 잠금 해제 애니메이션이 끝난 뒤 띄운다.
            scope.launch {
                delay(600)
                showCard(call)
            }
        }
    }

    override fun onDestroy() {
        callback?.let { cb -> runCatching { telephony?.unregisterTelephonyCallback(cb) } }
        callback = null
        if (unlockRegistered) runCatching { unregisterReceiver(unlockReceiver) }
        unlockRegistered = false
        EventLog.add(this, "통화 감시 종료")
        _running.value = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CallMonitor"
        private const val ACTION_STOP = "com.spectacle.calltexttrigger.STOP_MONITOR"
        private const val RECORDING_ATTEMPTS = 5
        private const val RECORDING_RETRY_MS = 2_000L
        private const val PENDING_WINDOW_MS = 3 * 60 * 1000L

        private val _running = MutableStateFlow(false)
        /** 이 프로세스에서 감시 서비스가 실제로 통화 상태를 듣고 있는지 */
        val running: StateFlow<Boolean> = _running.asStateFlow()

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CallMonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CallMonitorService::class.java))
        }

        /** 설정이 켜져 있으면 시작(앱 실행·부팅·업데이트 시). */
        fun startIfEnabled(context: Context) {
            val hasPhoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
            if (AppPreferences.get(context).current.monitoringEnabled && hasPhoneState) {
                runCatching { start(context) }.onFailure { Log.w(TAG, "감시 서비스 시작 실패", it) }
            }
        }
    }
}
