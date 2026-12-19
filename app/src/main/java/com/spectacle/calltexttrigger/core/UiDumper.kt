package com.spectacle.calltexttrigger.core

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.time.LocalDateTime

/**
 * 현재 화면의 모든 창 UI 트리를 텍스트로 만든다(Logcat + 파일).
 * PC 없이 휴대폰만으로 삼성 전화 앱의 버튼 문구·구조를 확인하기 위한 도구.
 */
object UiDumper {

    private const val TAG = "UiDump"
    private const val MAX_NODES = 6000

    fun dump(service: AccessibilityService): String {
        val sb = StringBuilder()
        sb.appendLine("# CallTextTrigger UI dump  ${LocalDateTime.now()}")
        sb.appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("dialer: ${versionOf(service, "com.samsung.android.dialer")}")
        val screen = service.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
        sb.appendLine("screen: $screen")
        sb.appendLine("※ 통화 내용·연락처가 들어 있을 수 있습니다. 공유하기 전에 확인하고 가리세요.")
        sb.appendLine("범례: [C]클릭 [L]길게누름 [S]스크롤 [SEL]선택됨 [!E]비활성 [!V]안보임")

        var budget = MAX_NODES
        service.windows.forEachIndexed { index, window ->
            val root = window.root
            val pkg = root?.packageName
            val rect = Rect().also { window.getBoundsInScreen(it) }
            sb.appendLine()
            sb.appendLine(
                "## window[$index] type=${typeName(window.type)} pkg=$pkg active=${window.isActive} " +
                    "focused=${window.isFocused} title=${window.title} bounds=$rect",
            )
            when {
                root == null -> sb.appendLine("(root 없음)")
                pkg == service.packageName -> sb.appendLine("(이 앱의 오버레이: 생략)")
                else -> budget = appendNode(root, 0, sb, budget)
            }
        }
        return sb.toString()
    }

    fun logChunks(text: String) {
        val chunk = StringBuilder()
        text.lineSequence().forEach { line ->
            if (chunk.length + line.length > 3500) {
                Log.i(TAG, chunk.toString())
                chunk.clear()
            }
            chunk.appendLine(line)
        }
        if (chunk.isNotEmpty()) Log.i(TAG, chunk.toString())
    }

    private fun appendNode(node: AccessibilityNodeInfo, depth: Int, sb: StringBuilder, budget: Int): Int {
        if (budget <= 0) {
            sb.appendLine("… (노드 수 제한으로 생략)")
            return 0
        }
        var remaining = budget - 1
        val r = node.boundsOnScreen()
        val attrs = buildList {
            node.text?.let { add("text=\"${esc(it)}\"") }
            node.contentDescription?.let { add("desc=\"${esc(it)}\"") }
            node.viewIdResourceName?.let { add("id=${it.substringAfter(":id/")}") }
            add("[${r.left},${r.top}][${r.right},${r.bottom}]")
            if (node.isClickable) add("[C]")
            if (node.isLongClickable) add("[L]")
            if (node.isScrollable) add("[S]")
            if (node.isSelected) add("[SEL]")
            if (!node.isEnabled) add("[!E]")
            if (!node.isVisibleToUser) add("[!V]")
        }
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        sb.append("  ".repeat(depth.coerceAtMost(40))).append(cls).append(' ').appendLine(attrs.joinToString(" "))
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            remaining = appendNode(child, depth + 1, sb, remaining)
            if (remaining <= 0) break
        }
        return remaining
    }

    private fun esc(text: CharSequence): String =
        text.toString().replace("\n", "\\n").replace("\"", "\\\"").take(300)

    private fun typeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "INPUT_METHOD"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "A11Y_OVERLAY"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "SPLIT_DIVIDER"
        AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "MAGNIFICATION"
        else -> "TYPE_$type"
    }

    private fun versionOf(service: AccessibilityService, pkg: String): String =
        runCatching {
            val info = service.packageManager.getPackageInfo(pkg, 0)
            "${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("확인 불가")
}
