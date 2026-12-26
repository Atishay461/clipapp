package com.orvansi.codebridge

import com.orvansi.codebridge.capture.CodeBlockExtractor
import com.orvansi.codebridge.capture.CodeNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CodeBlockExtractorTest {

    private class FakeNode(
        override val text: CharSequence? = null,
        override val contentDescription: CharSequence? = null,
        override val viewIdResourceName: String? = null,
        override val className: CharSequence? = "android.view.View",
        override val isClickable: Boolean = false,
        override val isScrollable: Boolean = false,
        val children: MutableList<FakeNode> = mutableListOf()
    ) : CodeNode {
        override var parent: FakeNode? = null

        init {
            children.forEach { it.parent = this }
        }

        fun addChild(child: FakeNode): FakeNode {
            child.parent = this
            children.add(child)
            return child
        }

        override val childCount: Int get() = children.size
        override fun childAt(index: Int): CodeNode? = children.getOrNull(index)
        override fun nodeIdentity(): Any = this
    }

    @Test
    fun extractsGeminiCodeBlockAndExcludesHeaderChromeAndDisclaimers() {
        val codeText = "class Demo {\n    fun greet() {\n        println(\"hi\")\n    }\n}"
        val iconNode = FakeNode(className = "android.widget.ImageView")
        val copyButton = FakeNode(
            contentDescription = "Copy code",
            className = "android.widget.Button",
            isClickable = true,
            children = mutableListOf(iconNode)
        )
        val header = FakeNode(
            className = "android.widget.LinearLayout",
            children = mutableListOf(
                FakeNode(text = "kotlin", className = "android.widget.TextView"),
                copyButton
            )
        )
        val body = FakeNode(
            className = "android.widget.HorizontalScrollView",
            isScrollable = true,
            children = mutableListOf(
                FakeNode(text = codeText, className = "android.widget.TextView")
            )
        )
        val disclaimer = FakeNode(
            text = "Use code with caution.",
            className = "android.widget.TextView"
        )
        val codeBlockContainer = FakeNode(
            className = "android.widget.LinearLayout",
            children = mutableListOf(header, body, disclaimer)
        )
        val chatList = FakeNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            isScrollable = true,
            children = mutableListOf(
                FakeNode(text = "Unrelated user prompt", className = "android.widget.TextView"),
                codeBlockContainer
            )
        )
        assertNotNull(chatList)

        val resolved = CodeBlockExtractor.resolveCopyButtonNode(iconNode, "com.google.android.apps.bard")
        assertNotNull(resolved)
        val extracted = CodeBlockExtractor.extractCodeChunks(resolved!!).joinToString("")
        assertEquals(codeText, extracted)
    }

    @Test
    fun ignoresGenericCopyLinkButtons() {
        val copyLink = FakeNode(
            contentDescription = "Copy link",
            isClickable = true
        )
        val resolved = CodeBlockExtractor.resolveCopyButtonNode(copyLink, "com.google.android.apps.bard")
        assertNull(resolved)
    }

    @Test
    fun joinsMultipleLineNodesWithNewlinesAndPreservesLeadingSpaces() {
        val copyButton = FakeNode(text = "Copy code", isClickable = true)
        val body = FakeNode(
            className = "android.widget.HorizontalScrollView",
            isScrollable = true,
            children = mutableListOf(
                FakeNode(text = "def solve(x):"),
                FakeNode(text = "    return x * 2")
            )
        )
        FakeNode(
            className = "android.widget.FrameLayout",
            children = mutableListOf(copyButton, body)
        )

        val resolved = CodeBlockExtractor.resolveCopyButtonNode(copyButton, "com.google.android.apps.bard")
        assertNotNull(resolved)
        val extracted = CodeBlockExtractor.extractCodeChunks(resolved!!).joinToString("")
        assertEquals("def solve(x):\n    return x * 2", extracted)
    }
}
