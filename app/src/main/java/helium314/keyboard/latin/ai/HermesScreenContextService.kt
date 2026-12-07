// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lightweight screen-context reader for Hermes Keyboard.
 *
 * When enabled in Android Accessibility (`settings put secure enabled_accessibility_services`),
 * it allows the Hermes AI Assist button to read the active chat thread on screen when the
 * compose field is empty, so tapping the Hermes button drafts a reply in one click without
 * copying any message first.
 */
class HermesScreenContextService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand traversal happens when the user taps the Hermes button.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: HermesScreenContextService? = null

        private val IGNORED_EXACT = setOf(
            "Send", "SMS", "MMS", "RCS", "Text message", "RCS message",
            "Write a message", "Message", "Type a message", "Add attachment",
            "Emoji", "Voice message", "More options", "Navigate up", "Search",
            "Call", "Video call", "Delivered", "Read", "Sent", "Now"
        )

        private val SEND_EXACT_LABELS = setOf(
            "send", "send sms", "send mms", "send rcs", "send message", "send text",
            "send reply", "send chat", "send comment", "send direct message", "send dm",
            "post", "post reply", "reply", "tweet"
        )

        private val SEND_EXCLUDED_SUBSTRINGS = listOf(
            "feedback", "money", "location", "photo", "image", "voice", "audio",
            "file", "attach", "gift", "sticker", "gif", "repost", "create post",
            "new post", "share post", "video", "camera", "contact", "poll"
        )

        @JvmStatic
        fun isConnected(): Boolean = instance != null

        @JvmStatic
        fun isSendOrPostLabel(label: String?): Boolean {
            val norm = label?.trim()?.lowercase()?.replace(Regex("\\s+"), " ") ?: return false
            if (norm.isEmpty() || norm.length > 32) return false
            if (SEND_EXCLUDED_SUBSTRINGS.any { norm.contains(it) }) return false
            if (norm in SEND_EXACT_LABELS) return true
            if (norm.startsWith("send sms") || norm.startsWith("send rcs") || norm.startsWith("send mms")
                || norm.startsWith("send message") || norm.startsWith("send to ")
                || norm.startsWith("post ")
            ) {
                return true
            }
            return false
        }

        @JvmStatic
        fun clickSendOrPostButton(targetPackage: String?): Boolean {
            val svc = instance ?: return false
            return try {
                val roots = mutableListOf<AccessibilityNodeInfo>()
                svc.rootInActiveWindow?.let { roots.add(it) }
                try {
                    for (win in svc.windows) {
                        val r = win.root ?: continue
                        val pkg = r.packageName?.toString() ?: ""
                        if (pkg.startsWith("helium314.keyboard") || pkg == "com.android.systemui") continue
                        if (roots.none { it == r }) roots.add(r)
                    }
                } catch (_: Exception) {}

                val prioritized = if (!targetPackage.isNullOrBlank()) {
                    roots.sortedByDescending { it.packageName?.toString() == targetPackage }
                } else {
                    roots
                }

                val candidates = mutableListOf<SendCandidate>()
                for (root in prioritized) {
                    val pkg = root.packageName?.toString() ?: ""
                    if (pkg.startsWith("helium314.keyboard") || pkg == "com.android.systemui") continue
                    collectSendCandidates(root, pkg == targetPackage, candidates)
                }
                val best = candidates.maxByOrNull { it.score } ?: return false
                best.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Exception) {
                false
            }
        }

        private fun collectSendCandidates(
            node: AccessibilityNodeInfo?,
            packageMatches: Boolean,
            out: MutableList<SendCandidate>
        ) {
            if (node == null || !node.isVisibleToUser) return
            val desc = node.contentDescription?.toString()?.trim()
            val text = node.text?.toString()?.trim()
            val matchedLabel = when {
                isSendOrPostLabel(desc) -> desc!!
                isSendOrPostLabel(text) -> text!!
                else -> null
            }
            if (matchedLabel != null && !node.isEditable) {
                val clickable = findClickableSelfOrParent(node)
                if (clickable != null && clickable.isEnabled) {
                    val rect = Rect()
                    clickable.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        val norm = matchedLabel.lowercase()
                        var score = 0
                        if (packageMatches) score += 1000
                        if (norm.startsWith("send")) score += 300
                        else if (norm == "post" || norm == "post reply") score += 250
                        else if (norm == "reply") score += 150
                        score += (rect.right / 4)
                        out.add(SendCandidate(clickable, score))
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                collectSendCandidates(node.getChild(i), packageMatches, out)
            }
        }

        private data class SendCandidate(val node: AccessibilityNodeInfo, val score: Int)

        private fun findClickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && depth < 4) {
                if (cur.isClickable && cur.isEnabled) return cur
                cur = cur.parent
                depth++
            }
            return null
        }

        @JvmStatic
        fun captureVisibleConversation(): String? {
            val svc = instance ?: return null
            return try {
                val roots = mutableListOf<AccessibilityNodeInfo>()
                svc.rootInActiveWindow?.let { roots.add(it) }
                try {
                    for (win in svc.windows) {
                        val r = win.root ?: continue
                        val pkg = r.packageName?.toString() ?: ""
                        if (pkg.startsWith("helium314.keyboard") || pkg == "com.android.systemui") continue
                        if (roots.none { it == r }) roots.add(r)
                    }
                } catch (_: Exception) {}

                val items = mutableListOf<Pair<Int, String>>()
                val seen = LinkedHashSet<String>()
                for (root in roots) {
                    val pkg = root.packageName?.toString() ?: ""
                    if (pkg.startsWith("helium314.keyboard") || pkg == "com.android.systemui") continue
                    collectNodes(root, items, seen)
                }
                if (items.isEmpty()) return null
                items.sortBy { it.first }
                val recent = items.takeLast(16).map { it.second }
                recent.joinToString("\n").trim().takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        private fun collectNodes(
            node: AccessibilityNodeInfo?,
            out: MutableList<Pair<Int, String>>,
            seen: MutableSet<String>
        ) {
            if (node == null || !node.isVisibleToUser) return
            if (!node.isEditable) {
                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val candidate = when {
                    rawText.length >= 2 -> rawText
                    rawDesc.length >= 12 -> rawDesc
                    else -> ""
                }
                if (candidate.isNotEmpty() &&
                    candidate !in IGNORED_EXACT &&
                    !candidate.matches(Regex("^\\d{1,2}:\\d{2}(\\s?[AP]M)?$", RegexOption.IGNORE_CASE))
                ) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.height() > 0 && rect.top >= 0 && seen.add(candidate)) {
                        out.add(rect.top to candidate)
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                collectNodes(node.getChild(i), out, seen)
            }
        }
    }
}
