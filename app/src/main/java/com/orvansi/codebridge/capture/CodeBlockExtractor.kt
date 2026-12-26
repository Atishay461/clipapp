package com.orvansi.codebridge.capture

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable
import java.util.Locale

interface CodeNode {
    val text: CharSequence?
    val contentDescription: CharSequence?
    val viewIdResourceName: String?
    val className: CharSequence?
    val isClickable: Boolean
    val isScrollable: Boolean
    val childCount: Int
    fun childAt(index: Int): CodeNode?
    val parent: CodeNode?
    fun nodeIdentity(): Any
}

/**
 * Pure extraction logic that detects Copy / Copy code button clicks inside Gemini
 * (or compatible apps), climbs to the enclosing code-block container, and extracts
 * exact raw code text preserving indentation, newlines, and special characters.
 */
object CodeBlockExtractor {

    private val PRIORITY_SOURCE_PACKAGES = setOf(
        "com.google.android.apps.bard",
        "com.google.android.googlequicksearchbox"
    )

    private val COPY_LABEL_REGEX = Regex(
        pattern = "^\\s*(copy(\\s+code|\\s+snippet|\\s+block|\\s+text)?|copied|copy\\s+to\\s+.*)[^a-zA-Z0-9]*$",
        option = RegexOption.IGNORE_CASE
    )

    private val GENERIC_NON_CODE_COPY_REGEX = Regex(
        pattern = "\\b(link|url|address|image|response|message|conversation|prompt)\\b",
        option = RegexOption.IGNORE_CASE
    )

    private val COPY_VIEW_ID_HINTS = listOf(
        "copy_code",
        "copy_button",
        "btn_copy",
        "code_copy",
        "action_copy",
        "copy_icon"
    )

    private val CHROME_TEXT_IGNORE = setOf(
        "copy",
        "copy code",
        "copy snippet",
        "copied",
        "copied!",
        "run",
        "run code",
        "export",
        "download",
        "share",
        "collapse",
        "expand",
        "wrap",
        "raw",
        "use code with caution.",
        "use code with caution"
    )

    private val KNOWN_LANGUAGE_LABELS = setOf(
        "bash", "sh", "shell", "zsh", "fish", "powershell", "pwsh", "cmd", "batch",
        "kotlin", "java", "scala", "groovy", "gradle", "kt",
        "python", "py", "javascript", "js", "typescript", "ts", "jsx", "tsx",
        "c", "cpp", "c++", "csharp", "c#", "go", "golang", "rust", "rs", "swift",
        "dart", "ruby", "rb", "php", "perl", "lua", "r", "elixir", "erlang",
        "html", "xml", "css", "scss", "sass", "less", "svg",
        "json", "yaml", "yml", "toml", "ini", "properties", "conf", "csv",
        "sql", "sqlite", "postgres", "postgresql", "mysql", "graphql",
        "markdown", "md", "latex", "tex", "plaintext", "plain text", "text", "txt",
        "dockerfile", "docker", "makefile", "cmake", "nix", "hcl", "terraform", "proto",
        "protobuf", "diff", "patch", "log", "regex"
    )

    private val LIST_CONTAINER_HINTS = listOf(
        "RecyclerView",
        "ListView",
        "GridView"
    )

    private const val MAX_BUTTON_ANCESTOR_DEPTH = 3
    private const val MAX_CONTAINER_CLIMB_DEPTH = 10
    private const val MAX_DFS_NODES = 6000
    private const val MAX_COPY_BUTTON_COUNT_IN_CONTAINER = 2

    fun isPriorityPackage(packageName: String?): Boolean {
        return packageName != null && packageName in PRIORITY_SOURCE_PACKAGES
    }

    /**
     * Checks whether the clicked node (or one of its immediate clickable parents) represents
     * a Copy / Copy code button rather than a generic "Copy link" or unrelated button.
     */
    fun resolveCopyButtonNode(clickedNode: CodeNode, packageName: String?): CodeNode? {
        var current: CodeNode? = clickedNode
        var depth = 0
        val priority = isPriorityPackage(packageName)

        while (current != null && depth <= MAX_BUTTON_ANCESTOR_DEPTH) {
            if (matchesCopyButton(current, allowPlainCopy = priority || depth == 0)) {
                return current
            }
            // If current is a clickable container with a child saying "Copy code", accept it too
            if (current.isClickable && hasDirectCopyLabelChild(current)) {
                return current
            }
            current = current.parent
            depth++
        }
        return null
    }

    /**
     * Climbs from the resolved Copy button node to the enclosing code-block container and
     * returns the extracted raw text chunks in deterministic document order.
     */
    fun extractCodeChunks(copyButtonNode: CodeNode): List<String> {
        val copyButtonIds = collectSubtreeIdentities(copyButtonNode)
        val container = findEnclosingCodeContainer(copyButtonNode) ?: return emptyList()

        val rawLeaves = mutableListOf<LeafCandidate>()
        val visited = HashSet<Any>()
        var nodeVisits = 0

        fun dfs(node: CodeNode, insideScrollable: Boolean) {
            if (nodeVisits++ > MAX_DFS_NODES) return
            val id = node.nodeIdentity()
            if (!visited.add(id)) return
            if (id in copyButtonIds) return

            val nowScrollable = insideScrollable || node.isScrollable
            val childCount = node.childCount
            val hasChildren = childCount > 0

            val childNodes = if (hasChildren) {
                buildList(childCount) {
                    for (i in 0 until childCount) {
                        node.childAt(i)?.let { add(it) }
                    }
                }
            } else {
                emptyList()
            }

            val nodeText = node.text
            var childHasText = false
            if (hasChildren) {
                for (child in childNodes) {
                    if (subtreeHasAnyText(child, copyButtonIds, maxDepth = 4)) {
                        childHasText = true
                        break
                    }
                }
            }

            if (!nodeText.isNullOrEmpty() && !childHasText) {
                rawLeaves.add(
                    LeafCandidate(
                        text = nodeText.toString(),
                        insideScrollable = nowScrollable,
                        className = node.className?.toString().orEmpty(),
                        viewId = node.viewIdResourceName.orEmpty()
                    )
                )
            }

            for (child in childNodes) {
                dfs(child, nowScrollable)
            }
        }

        dfs(container, insideScrollable = container.isScrollable)

        if (rawLeaves.isEmpty()) return emptyList()

        val filtered = filterCodeChrome(rawLeaves)
        if (filtered.isEmpty()) return emptyList()

        val chunks = ArrayList<String>(filtered.size * 2)
        for (i in filtered.indices) {
            val part = filtered[i].text
            if (i > 0) {
                val prev = filtered[i - 1].text
                if (!prev.endsWith('\n') && !part.startsWith('\n')) {
                    chunks.add("\n")
                }
            }
            chunks.add(part)
        }
        return chunks
    }

    private fun findEnclosingCodeContainer(copyButtonNode: CodeNode): CodeNode? {
        val copyButtonIds = collectSubtreeIdentities(copyButtonNode)
        var current: CodeNode? = copyButtonNode.parent
        var depth = 0
        var bestCandidate: CodeNode? = null
        var bestScore = Int.MIN_VALUE

        while (current != null && depth < MAX_CONTAINER_CLIMB_DEPTH) {
            val className = current.className?.toString().orEmpty()
            val isListRoot = LIST_CONTAINER_HINTS.any { className.contains(it, ignoreCase = true) }

            // Stop before climbing into the entire chat RecyclerView / ListView
            if (isListRoot && bestCandidate != null) {
                break
            }

            val copyButtonCount = countCopyButtons(current, maxCount = MAX_COPY_BUTTON_COUNT_IN_CONTAINER + 1)
            if (copyButtonCount > MAX_COPY_BUTTON_COUNT_IN_CONTAINER && bestCandidate != null) {
                break
            }

            val stats = inspectContainerCandidate(current, copyButtonIds)
            if (stats.nonChromeChars > 0) {
                var score = 0
                if (stats.hasScrollableCodeArea) score += 100
                if (stats.hasNewline) score += 60
                if (stats.hasCodeSyntaxChars) score += 30
                if (stats.hasLanguageHeader) score += 25
                if (copyButtonCount == 1) score += 40
                score -= depth * 4

                // Strongly prefer the tightest container that already contains substantial code text
                if (score > bestScore && stats.nonChromeChars >= 4) {
                    bestScore = score
                    bestCandidate = current
                }

                // If we already found a tight container with a scrollable code body and newline, stop climbing
                if (stats.hasScrollableCodeArea && stats.hasNewline && copyButtonCount <= 1) {
                    return current
                }
            }

            if (isListRoot) break
            current = current.parent
            depth++
        }

        return bestCandidate
    }

    private fun filterCodeChrome(leaves: List<LeafCandidate>): List<LeafCandidate> {
        val hasScrollableCandidates = leaves.any { it.insideScrollable && !isChromeLabel(it.text) }
        val base = if (hasScrollableCandidates) {
            leaves.filter { candidate ->
                candidate.insideScrollable || (!isChromeLabel(candidate.text) && !isLikelyLanguageBadge(candidate.text))
            }
        } else {
            leaves
        }

        val result = ArrayList<LeafCandidate>(base.size)
        for (idx in base.indices) {
            val candidate = base[idx]
            val trimmedLower = candidate.text.trim().lowercase(Locale.US)
            if (trimmedLower.isEmpty()) continue
            if (trimmedLower in CHROME_TEXT_IGNORE) continue

            // Drop a leading single-word language badge (e.g. "kotlin", "python") if there is more text after it
            val isLeadingBadge = idx <= 1 &&
                base.size > 1 &&
                !candidate.insideScrollable &&
                isLikelyLanguageBadge(candidate.text)
            if (isLeadingBadge) continue

            // Drop trailing "Use code with caution." disclaimer line if present
            if (idx >= base.size - 2 && trimmedLower.startsWith("use code with caution")) continue

            result.add(candidate)
        }

        // If aggressive filtering emptied everything, return raw non-chrome leaves
        if (result.isEmpty()) {
            return leaves.filterNot { isChromeLabel(it.text) }
        }
        return result
    }

    private fun matchesCopyButton(node: CodeNode, allowPlainCopy: Boolean): Boolean {
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.lowercase(Locale.US).orEmpty()

        val combined = "$desc $text"
        if (GENERIC_NON_CODE_COPY_REGEX.containsMatchIn(combined)) {
            return false
        }

        if (COPY_VIEW_ID_HINTS.any { viewId.contains(it) }) {
            return true
        }

        if (desc.isNotEmpty() && COPY_LABEL_REGEX.matches(desc)) {
            if (allowPlainCopy || desc.contains("code", ignoreCase = true) || desc.contains("snippet", ignoreCase = true)) {
                return true
            }
        }

        if (text.isNotEmpty() && COPY_LABEL_REGEX.matches(text)) {
            if (allowPlainCopy || text.contains("code", ignoreCase = true) || text.contains("snippet", ignoreCase = true)) {
                return true
            }
        }

        return false
    }

    private fun hasDirectCopyLabelChild(node: CodeNode): Boolean {
        val count = node.childCount.coerceAtMost(6)
        for (i in 0 until count) {
            val child = node.childAt(i) ?: continue
            val desc = child.contentDescription?.toString()?.trim().orEmpty()
            val text = child.text?.toString()?.trim().orEmpty()
            val combined = "$desc $text"
            if (GENERIC_NON_CODE_COPY_REGEX.containsMatchIn(combined)) continue
            if ((desc.isNotEmpty() && COPY_LABEL_REGEX.matches(desc)) ||
                (text.isNotEmpty() && COPY_LABEL_REGEX.matches(text))
            ) {
                return true
            }
        }
        return false
    }

    private fun collectSubtreeIdentities(root: CodeNode): Set<Any> {
        val ids = HashSet<Any>()
        val stack = ArrayDeque<CodeNode>()
        stack.add(root)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 64) {
            val node = stack.removeLast()
            if (!ids.add(node.nodeIdentity())) continue
            for (i in 0 until node.childCount) {
                node.childAt(i)?.let { stack.add(it) }
            }
        }
        return ids
    }

    private fun subtreeHasAnyText(node: CodeNode, excludedIds: Set<Any>, maxDepth: Int): Boolean {
        if (maxDepth < 0) return false
        if (node.nodeIdentity() in excludedIds) return false
        if (!node.text.isNullOrEmpty()) return true
        for (i in 0 until node.childCount) {
            val child = node.childAt(i) ?: continue
            if (subtreeHasAnyText(child, excludedIds, maxDepth - 1)) return true
        }
        return false
    }

    private fun countCopyButtons(root: CodeNode, maxCount: Int): Int {
        var found = 0
        val stack = ArrayDeque<CodeNode>()
        val visited = HashSet<Any>()
        stack.add(root)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 500) {
            val node = stack.removeLast()
            if (!visited.add(node.nodeIdentity())) continue
            if (matchesCopyButton(node, allowPlainCopy = true)) {
                found++
                if (found >= maxCount) return found
                continue
            }
            for (i in 0 until node.childCount) {
                node.childAt(i)?.let { stack.add(it) }
            }
        }
        return found
    }

    private fun inspectContainerCandidate(container: CodeNode, excludedIds: Set<Any>): ContainerStats {
        var nonChromeChars = 0
        var hasNewline = false
        var hasScrollableCodeArea = false
        var hasCodeSyntaxChars = false
        var hasLanguageHeader = false
        var guard = 0

        val stack = ArrayDeque<Pair<CodeNode, Boolean>>()
        val visited = HashSet<Any>()
        stack.add(container to container.isScrollable)

        while (stack.isNotEmpty() && guard++ < 400) {
            val (node, insideScrollable) = stack.removeLast()
            val id = node.nodeIdentity()
            if (!visited.add(id)) continue
            if (id in excludedIds) continue

            val nowScrollable = insideScrollable || node.isScrollable
            val raw = node.text?.toString()
            if (!raw.isNullOrEmpty()) {
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty() && !isChromeLabel(raw)) {
                    if (isLikelyLanguageBadge(raw)) {
                        hasLanguageHeader = true
                    } else {
                        nonChromeChars += raw.length
                        if (raw.contains('\n')) hasNewline = true
                        if (nowScrollable) hasScrollableCodeArea = true
                        if (looksLikeCodeSyntax(raw)) hasCodeSyntaxChars = true
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.childAt(i)?.let { stack.add(it to nowScrollable) }
            }
        }

        return ContainerStats(
            nonChromeChars = nonChromeChars,
            hasNewline = hasNewline,
            hasScrollableCodeArea = hasScrollableCodeArea,
            hasCodeSyntaxChars = hasCodeSyntaxChars,
            hasLanguageHeader = hasLanguageHeader
        )
    }

    private fun isChromeLabel(text: String): Boolean {
        val normalized = text.trim().lowercase(Locale.US)
        return normalized.isEmpty() || normalized in CHROME_TEXT_IGNORE
    }

    private fun isLikelyLanguageBadge(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.contains('\n') || trimmed.length > 20) return false
        return trimmed.lowercase(Locale.US) in KNOWN_LANGUAGE_LABELS
    }

    private fun looksLikeCodeSyntax(text: String): Boolean {
        var hits = 0
        for (c in text) {
            if (c == '{' || c == '}' || c == '(' || c == ')' || c == ';' || c == '=' || c == '[' || c == ']') {
                hits++
                if (hits >= 2) return true
            }
        }
        return false
    }

    private data class LeafCandidate(
        val text: String,
        val insideScrollable: Boolean,
        val className: String,
        val viewId: String
    )

    private data class ContainerStats(
        val nonChromeChars: Int,
        val hasNewline: Boolean,
        val hasScrollableCodeArea: Boolean,
        val hasCodeSyntaxChars: Boolean,
        val hasLanguageHeader: Boolean
    )
}

/**
 * Tracks AccessibilityNodeInfo wrappers created during a single extraction traversal
 * and recycles them cleanly on API < 33 once extraction completes.
 */
class AccessibilityNodePool : Closeable {
    private val tracked = ArrayList<AccessibilityNodeInfo>()

    fun wrap(node: AccessibilityNodeInfo, recycleOnClose: Boolean): CodeNode {
        if (recycleOnClose) {
            tracked.add(node)
        }
        return WrappedAccessibilityNode(node, this)
    }

    override fun close() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            tracked.clear()
            return
        }
        for (i in tracked.lastIndex downTo 0) {
            try {
                @Suppress("DEPRECATION")
                tracked[i].recycle()
            } catch (_: Throwable) {
                // Safe ignore if framework already recycled node
            }
        }
        tracked.clear()
    }

    private class WrappedAccessibilityNode(
        private val raw: AccessibilityNodeInfo,
        private val pool: AccessibilityNodePool
    ) : CodeNode {
        override val text: CharSequence? get() = raw.text
        override val contentDescription: CharSequence? get() = raw.contentDescription
        override val viewIdResourceName: String? get() = raw.viewIdResourceName
        override val className: CharSequence? get() = raw.className
        override val isClickable: Boolean get() = raw.isClickable
        override val isScrollable: Boolean get() = raw.isScrollable
        override val childCount: Int get() = raw.childCount

        override fun childAt(index: Int): CodeNode? {
            val child = raw.getChild(index) ?: return null
            return pool.wrap(child, recycleOnClose = true)
        }

        override val parent: CodeNode?
            get() {
                val p = raw.parent ?: return null
                return pool.wrap(p, recycleOnClose = true)
            }

        override fun nodeIdentity(): Any = raw
    }
}
