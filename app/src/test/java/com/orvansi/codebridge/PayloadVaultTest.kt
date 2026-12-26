package com.orvansi.codebridge

import com.orvansi.codebridge.vault.PayloadVault
import com.orvansi.codebridge.vault.StreamResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PayloadVaultTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeStreamAndWipePreservesIndentationAndDeletesFile() = runTest {
        val vault = PayloadVault(tempFolder.newFolder("files"))
        val code = buildString {
            append("fun demo() {\n")
            append("    val indent = \"    tabs\\tkept\"\n")
            append("    // Unicode + emoji boundary test: 🚀🔥 café λ Ω\n")
            append("    println(indent)\n")
            append("}\n")
        }

        val status = vault.writeFromCharSequence(code, "com.google.android.apps.bard")
        assertTrue(status.isReady)
        assertEquals(5L, status.lineCount)
        assertTrue(vault.activePayloadFile.exists())

        val reassembled = StringBuilder()
        val result = vault.streamChunks(maxChunkBytes = 512) { chunk, _, _ ->
            reassembled.append(chunk)
            true
        }
        assertTrue(result is StreamResult.Success)
        assertEquals(code, reassembled.toString())

        val wiped = vault.wipe()
        assertFalse(wiped.isReady)
        assertFalse(vault.activePayloadFile.exists())
    }

    @Test
    fun chunkingNeverSplitsSurrogatePairsOrMultibyteChars() = runTest {
        val vault = PayloadVault(tempFolder.newFolder("files_utf8"))
        val payload = ("A".repeat(509) + "🚀" + "λ" + "B".repeat(512)).repeat(4)
        vault.writeFromCharSequence(payload, "com.google.android.apps.bard")

        val chunks = mutableListOf<String>()
        val result = vault.streamChunks(maxChunkBytes = 512) { chunk, _, _ ->
            assertTrue(
                "Chunk exceeded byte budget",
                chunk.toByteArray(Charsets.UTF_8).size <= 512
            )
            assertFalse(
                "Chunk ended with dangling high surrogate",
                Character.isHighSurrogate(chunk.last())
            )
            assertFalse(
                "Chunk started with dangling low surrogate",
                Character.isLowSurrogate(chunk.first())
            )
            chunks.add(chunk)
            true
        }

        assertTrue(result is StreamResult.Success)
        assertEquals(payload, chunks.joinToString(""))
    }

    @Test
    fun boundedEditableFallbackRejectsOversizedPayload() {
        val vault = PayloadVault(tempFolder.newFolder("files_large"))
        val big = "x".repeat((PayloadVault.MAX_EDITABLE_FALLBACK_BYTES + 1024).toInt())
        vault.writeFromCharSequence(big, "share_intent")

        assertNull(vault.readBoundedForEditableField(PayloadVault.MAX_EDITABLE_FALLBACK_BYTES))
    }

    @Test
    fun streamCancellationPreservesPayloadOnDisk() = runTest {
        val vault = PayloadVault(tempFolder.newFolder("files_cancel"))
        val code = ("line of code\n").repeat(200)
        vault.writeFromCharSequence(code, "com.google.android.apps.bard")

        var calls = 0
        val result = vault.streamChunks(maxChunkBytes = 512) { _, _, _ ->
            calls++
            calls < 2
        }

        assertTrue(result is StreamResult.Cancelled)
        assertTrue(vault.activePayloadFile.exists())
        assertTrue(vault.inspectDiskStatus().isReady)
    }
}
