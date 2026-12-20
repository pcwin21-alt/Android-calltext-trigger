package com.spectacle.calltexttrigger.core

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** 접근성 노드 탐색 헬퍼. 모든 함수는 화면을 읽기만 한다. */

internal fun AccessibilityNodeInfo.boundsOnScreen(): Rect = Rect().also { getBoundsInScreen(it) }

/** text가 없으면 contentDescription(아이콘 버튼)까지 본다. */
internal fun AccessibilityNodeInfo.label(): String? =
    (text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        ?: contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() })

internal fun AccessibilityNodeInfo.textOnly(): String? = text?.toString()?.trim()?.takeIf { it.isNotEmpty() }

/** 전위 순회(화면 위→아래 순서에 가깝다). */
internal fun AccessibilityNodeInfo.descendants(maxNodes: Int = 4000): List<AccessibilityNodeInfo> {
    val out = ArrayList<AccessibilityNodeInfo>()
    val stack = ArrayDeque<AccessibilityNodeInfo>()
    stack.addLast(this)
    while (stack.isNotEmpty() && out.size < maxNodes) {
        val node = stack.removeLast()
        out.add(node)
        for (i in node.childCount - 1 downTo 0) {
            node.getChild(i)?.let { stack.addLast(it) }
        }
    }
    return out
}

/** 키워드 앞쪽 우선, 완전 일치 → 짧은 부분 일치 순. */
internal fun AccessibilityNodeInfo.findByKeywords(keywords: List<String>): AccessibilityNodeInfo? {
    if (keywords.isEmpty()) return null
    val candidates = descendants().filter { it.isVisibleToUser && it.label() != null }
    for (keyword in keywords) {
        candidates.firstOrNull { it.label().equals(keyword, ignoreCase = true) }?.let { return it }
    }
    for (keyword in keywords) {
        candidates.firstOrNull { node ->
            val label = node.label().orEmpty()
            label.contains(keyword, ignoreCase = true) && label.length <= keyword.length + 12
        }?.let { return it }
    }
    return null
}

internal fun AccessibilityNodeInfo.containsAnyText(hints: List<String>): Boolean {
    if (hints.isEmpty()) return false
    return descendants().any { node ->
        node.isVisibleToUser && node.label()?.let { label -> hints.any { label.contains(it) } } == true
    }
}

/** 자신 또는 가까운 조상 중 클릭 가능한 노드. */
internal fun AccessibilityNodeInfo.clickTarget(maxUp: Int = 4): AccessibilityNodeInfo? {
    var current: AccessibilityNodeInfo? = this
    var steps = 0
    while (current != null && steps <= maxUp) {
        if (current.isClickable && current.isEnabled) return current
        current = current.parent
        steps++
    }
    return null
}

private fun AccessibilityNodeInfo.isLikelyList(): Boolean {
    val cls = className?.toString().orEmpty()
    if (!isScrollable) return false
    if (cls.contains("Horizontal") || cls.contains("ViewPager")) return false
    return cls.contains("RecyclerView") || cls.contains("ListView") || cls.contains("ScrollView")
}

/** 화면에서 가장 넓은 세로 스크롤 목록. */
internal fun AccessibilityNodeInfo.largestList(): AccessibilityNodeInfo? =
    descendants()
        .filter { it.isVisibleToUser && it.isLikelyList() }
        .maxByOrNull { val r = it.boundsOnScreen(); r.width().toLong() * r.height() }

/** 목록의 "실제 항목"들(날짜 헤더처럼 클릭할 수 없는 줄은 건너뜀), 위에서 아래 순서. */
internal fun AccessibilityNodeInfo.entries(minHeightPx: Int): List<AccessibilityNodeInfo> =
    (0 until childCount)
        .mapNotNull { getChild(it) }
        .filter { it.isVisibleToUser }
        .sortedBy { it.boundsOnScreen().top }
        .filter { item ->
            val nodes = item.descendants(100)
            item.boundsOnScreen().height() >= minHeightPx &&
                nodes.any { it.isClickable } &&
                nodes.any { it.textOnly() != null }
        }

internal fun AccessibilityNodeInfo.firstEntry(minHeightPx: Int): AccessibilityNodeInfo? = entries(minHeightPx).firstOrNull()

/** 항목 안의 모든 글자(text와 설명)를 한 줄로. */
internal fun AccessibilityNodeInfo.allText(): String =
    descendants(200).mapNotNull { it.label() }.joinToString(" ")

private val DANGEROUS_EXACT = setOf(
    "통화", "전화", "발신", "통화하기", "전화하기", "음성 통화", "영상 통화", "전화 걸기",
    "call", "voice call", "video call", "삭제", "delete", "차단", "block",
)

/** 안전 장치: 전화를 걸거나 기록을 지울 수 있는 버튼은 절대 누르지 않는다. */
internal fun AccessibilityNodeInfo.isDangerous(): Boolean {
    val label = label()?.lowercase() ?: return false
    if (label in DANGEROUS_EXACT) return true
    return label.startsWith("전화 걸기") || label.startsWith("영상 통화") || label.startsWith("음성 통화") ||
        label.endsWith("에게 전화") || label.contains("삭제")
}

/** 전사 화면 한 페이지를 읽어 줄 단위로 만든다. */
internal object TranscriptScraper {

    fun readPage(container: AccessibilityNodeInfo): List<TranscriptLine> {
        val containerRect = container.boundsOnScreen()
        // ScrollView > LinearLayout > 말풍선들 같은 구조면 자식이 여럿인 곳까지 내려간다.
        var parent = container
        repeat(4) {
            if (parent.childCount == 1) parent.getChild(0)?.let { parent = it }
        }
        return (0 until parent.childCount)
            .mapNotNull { parent.getChild(it) }
            .filter { it.isVisibleToUser }
            .sortedBy { it.boundsOnScreen().top }
            .mapNotNull { lineFrom(it, containerRect) }
    }

    private fun lineFrom(item: AccessibilityNodeInfo, containerRect: Rect): TranscriptLine? {
        val texts = item.descendants(400)
            .filter { it.isVisibleToUser }
            .mapNotNull { node -> node.textOnly()?.let { node to it } }
        if (texts.isEmpty()) return null
        val time = texts.firstOrNull { TranscriptLogic.isTimeText(it.second) }?.second
        val others = texts.filterNot { TranscriptLogic.isTimeText(it.second) }
        if (others.isEmpty()) return null
        val main = others.maxBy { it.second.length }
        val labelPair = others.firstOrNull { it !== main && it.second.length <= 12 }
        val body = others.filter { it !== labelPair }.joinToString(" ") { it.second }
        val r = main.first.boundsOnScreen()
        val side = TranscriptLogic.sideOf(r.left, r.right, containerRect.left, containerRect.right)
        // 가운데 정렬된 짧은 한 줄(날짜 헤더 등)은 발화가 아니다.
        if (side == SpeakerSide.UNKNOWN && labelPair == null && others.size == 1 && body.length <= 20) return null
        return TranscriptLine(side = side, text = body, time = time, label = labelPair?.second)
    }
}
