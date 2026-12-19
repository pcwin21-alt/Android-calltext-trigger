package com.spectacle.calltexttrigger.util

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.spectacle.calltexttrigger.service.TranscriptBotService

/** 설정 화면 체크리스트에 쓰는 권한 상태 스냅샷. */
data class PermissionSnapshot(
    val phoneState: Boolean,
    val mediaAudio: Boolean,
    val notifications: Boolean,
    val overlay: Boolean,
    /** 시스템 설정에서 접근성 서비스가 켜져 있는가 */
    val accessibilityEnabled: Boolean,
    /** 켜진 서비스가 실제로 바인드되어 동작 중인가 */
    val accessibilityConnected: Boolean,
    /** 배터리 최적화 제외(권장, 필수 아님) */
    val batteryUnrestricted: Boolean,
) {
    val requiredItems: List<Boolean>
        get() = listOf(phoneState, mediaAudio, notifications, overlay, accessibilityEnabled)
}

/** 저장 폴더 접근 상태. */
data class FolderAccess(val displayName: String?, val writable: Boolean)

object PermissionChecker {

    val audioPermission: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    /** 런타임 대화상자로 요청하는 권한 전체. */
    val runtimePermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            add(audioPermission)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

    fun snapshot(context: Context): PermissionSnapshot {
        val power = context.getSystemService(PowerManager::class.java)
        return PermissionSnapshot(
            phoneState = isGranted(context, Manifest.permission.READ_PHONE_STATE),
            mediaAudio = isGranted(context, audioPermission),
            notifications = areNotificationsAllowed(context),
            overlay = Settings.canDrawOverlays(context),
            accessibilityEnabled = isAccessibilityServiceEnabled(context),
            accessibilityConnected = TranscriptBotService.isConnected,
            batteryUnrestricted = power?.isIgnoringBatteryOptimizations(context.packageName) == true,
        )
    }

    fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun areNotificationsAllowed(context: Context): Boolean {
        val runtimeOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            isGranted(context, Manifest.permission.POST_NOTIFICATIONS)
        return runtimeOk && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, TranscriptBotService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    /** 저장된 트리 URI에 대한 영구 권한이 살아 있는지, 폴더 이름은 무엇인지. */
    fun folderAccess(context: Context, treeUri: Uri?): FolderAccess? {
        if (treeUri == null) return null
        val persisted = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }
        val dir = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
        val name = runCatching { dir?.name }.getOrNull()
        val writable = persisted && runCatching { dir?.canWrite() == true }.getOrDefault(false)
        return FolderAccess(displayName = name, writable = writable)
    }
}

/** 시스템 설정 화면으로 보내는 인텐트 모음. */
object SettingsIntents {

    fun overlay(context: Context) = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.fromParts("package", context.packageName, null),
    )

    fun accessibility() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun appDetails(context: Context) = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )

    fun batteryOptimization(context: Context) = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.fromParts("package", context.packageName, null),
    )

    fun batteryOptimizationList() = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}

/** 설정 화면이 없는 기기/버전에 대비해 실패하면 대체 인텐트를 연다. */
fun Context.startActivitySafely(intent: Intent, fallback: Intent? = null) {
    val flagged = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { startActivity(flagged) }.onFailure {
        if (fallback != null) {
            runCatching { startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}
