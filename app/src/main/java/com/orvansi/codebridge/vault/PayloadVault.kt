package com.orvansi.codebridge.vault

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.util.Locale

data class VaultStatus(
    val exists: Boolean = false,
    val byteSize: Long = 0L,
    val lineCount: Long = 0L,
    val sourcePackage: String = "",
    val capturedAtEpochMs: Long = 0L
) {
    val isReady: Boolean
        get() = exists && byteSize > 0L

    fun compactBadge(): String {
        if (!isReady) return "Idle"
        val formattedLines = formatLineCount(lineCount)
        return "$formattedLines lines ready"
    }

    fun formattedSize(): String {
        if (!isReady) return "0 B"
        return when {
            byteSize < 1024L -> "$byteSize B"
            byteSize < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", byteSize / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", byteSize / (1024.0 * 1024.0))
        }
    }

    companion object {
        val EMPTY = VaultStatus()

        fun formatLineCount(lines: Long): String {
            return when {
                lines >= 1000L -> String.format(Locale.US, "%.1fk", lines / 1000.0)
                else -> lines.toString()
            }
        }
    }
}

sealed class StreamResult {
    data class Success(val bytesSent: Long, val chunksSent: Int) : StreamResult()
    data class Cancelled(val bytesSent: Long, val chunksSent: Int) : StreamResult()
    data class Empty(val message: String = "Vault is empty") : StreamResult()
    data class Failed(val message: String, val bytesSent: Long = 0L) : StreamResult()
}

/**
 * Private disk-backed UTF-8 payload vault rooted at filesDir/payloads/active_payload.txt.
 * Uses buffered streaming I/O exclusively and never retains multi-MB strings in memory.
 */
class PayloadVault(
    private val filesDir: File
) {
    private val payloadsDir: File = File(filesDir, PAYLOADS_DIR_NAME)
    val activePayloadFile: File = File(payloadsDir, ACTIVE_PAYLOAD_FILE_NAME)
    private val tempPayloadFile: File = File(payloadsDir, TEMP_PAYLOAD_FILE_NAME)
    private val lock = Any()

    @Volatile
    private var lastSourcePackage: String = ""

    @Volatile
    private var lastCapturedAtMs: Long = 0L

    fun relativePathLabel(): String = "filesDir/$PAYLOADS_DIR_NAME/$ACTIVE_PAYLOAD_FILE_NAME"

    private fun ensureDir() {
        if (!payloadsDir.exists()) {
            payloadsDir.mkdirs()
        }
    }

    /**
     * Streams a sequence of CharSequence chunks into active_payload.txt via atomic temp rename.
     */
    fun writeFromChunks(chunks: Sequence<CharSequence>, sourcePackage: String): VaultStatus {
        synchronized(lock) {
            ensureDir()
            var lineCount = 0L
            var hasAnyChar = false
            var lastChar = '\u0000'

            BufferedWriter(
                OutputStreamWriter(FileOutputStream(tempPayloadFile, false), Charsets.UTF_8),
                IO_BUFFER_BYTES
            ).use { writer ->
                for (chunk in chunks) {
                    if (chunk.isEmpty()) continue
                    hasAnyChar = true
                    var idx = 0
                    while (idx < chunk.length) {
                        val c = chunk[idx]
                        if (c == '\n') {
                            lineCount++
                        }
                        lastChar = c
                        idx++
                    }
                    writer.append(chunk)
                }
                writer.flush()
            }

            if (!hasAnyChar) {
                deleteAndTruncate(tempPayloadFile)
                return currentStatusLocked()
            }

            if (lastChar != '\n') {
                lineCount++
            }

            commitTempFileLocked(sourcePackage, lineCount)
            return currentStatusLocked(knownLines = lineCount)
        }
    }

    /**
     * Streams directly from any Reader into active_payload.txt using a fixed char buffer.
     */
    fun writeFromReader(reader: Reader, sourcePackage: String): VaultStatus {
        synchronized(lock) {
            ensureDir()
            var lineCount = 0L
            var hasAnyChar = false
            var lastChar = '\u0000'
            val buffer = CharArray(IO_BUFFER_CHARS)

            BufferedWriter(
                OutputStreamWriter(FileOutputStream(tempPayloadFile, false), Charsets.UTF_8),
                IO_BUFFER_BYTES
            ).use { writer ->
                while (true) {
                    val read = reader.read(buffer)
                    if (read <= 0) break
                    hasAnyChar = true
                    for (i in 0 until read) {
                        if (buffer[i] == '\n') {
                            lineCount++
                        }
                    }
                    lastChar = buffer[read - 1]
                    writer.write(buffer, 0, read)
                }
                writer.flush()
            }

            if (!hasAnyChar) {
                deleteAndTruncate(tempPayloadFile)
                return currentStatusLocked()
            }

            if (lastChar != '\n') {
                lineCount++
            }

            commitTempFileLocked(sourcePackage, lineCount)
            return currentStatusLocked(knownLines = lineCount)
        }
    }

    /**
     * Streams directly from a UTF-8 InputStream (e.g. ACTION_SEND EXTRA_STREAM) into active_payload.txt.
     */
    fun writeFromInputStream(input: InputStream, sourcePackage: String): VaultStatus {
        return BufferedReader(InputStreamReader(input, Charsets.UTF_8), IO_BUFFER_BYTES).use { reader ->
            writeFromReader(reader, sourcePackage)
        }
    }

    /**
     * Writes a CharSequence (such as ACTION_SEND EXTRA_TEXT) in bounded chunks without cloning it.
     */
    fun writeFromCharSequence(text: CharSequence, sourcePackage: String): VaultStatus {
        val seq = sequence {
            var offset = 0
            val total = text.length
            while (offset < total) {
                val end = (offset + IO_BUFFER_CHARS).coerceAtMost(total)
                yield(text.subSequence(offset, end))
                offset = end
            }
        }
        return writeFromChunks(seq, sourcePackage)
    }

    /**
     * Copies active_payload.txt to an external handoff stream (for Termux Turbo Mode) using buffered I/O.
     */
    fun copyToOutputStream(output: java.io.OutputStream): Long {
        synchronized(lock) {
            if (!activePayloadFile.exists() || activePayloadFile.length() == 0L) {
                return 0L
            }
            val buffer = ByteArray(IO_BUFFER_BYTES)
            var copied = 0L
            FileInputStream(activePayloadFile).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    copied += read
                }
            }
            output.flush()
            return copied
        }
    }

    /**
     * Reads active_payload.txt in UTF-8-safe, surrogate-pair-safe chunks bounded by [maxChunkBytes].
     * Never splits a multi-byte UTF-8 sequence or a UTF-16 surrogate pair across chunks.
     *
     * [onChunk] returns true to continue streaming or false to abort early.
     */
    suspend fun streamChunks(
        maxChunkBytes: Int,
        onChunk: suspend (chunk: String, bytesSentSoFar: Long, totalBytes: Long) -> Boolean
    ): StreamResult {
        val safeMaxBytes = maxChunkBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
        val totalBytes: Long
        synchronized(lock) {
            if (!activePayloadFile.exists() || activePayloadFile.length() == 0L) {
                return StreamResult.Empty()
            }
            totalBytes = activePayloadFile.length()
        }

        val reader = withContext(Dispatchers.IO) {
            BufferedReader(
                InputStreamReader(FileInputStream(activePayloadFile), Charsets.UTF_8),
                IO_BUFFER_BYTES
            )
        }

        return try {
            val builder = StringBuilder(safeMaxBytes)
            var chunkUtf8Bytes = 0
            var bytesSent = 0L
            var chunksSent = 0
            var pendingChar: Int = -1

            reader.use { br ->
                while (true) {
                    val nextInt = if (pendingChar != -1) {
                        val c = pendingChar
                        pendingChar = -1
                        c
                    } else {
                        withContext(Dispatchers.IO) { br.read() }
                    }

                    if (nextInt == -1) {
                        break
                    }

                    val ch = nextInt.toChar()
                    val pairLow: Char?
                    val charUtf8Bytes: Int

                    if (Character.isHighSurrogate(ch)) {
                        val lowInt = withContext(Dispatchers.IO) { br.read() }
                        if (lowInt != -1 && Character.isLowSurrogate(lowInt.toChar())) {
                            pairLow = lowInt.toChar()
                            charUtf8Bytes = 4
                        } else {
                            if (lowInt != -1) {
                                pendingChar = lowInt
                            }
                            pairLow = null
                            charUtf8Bytes = 3
                        }
                    } else {
                        pairLow = null
                        charUtf8Bytes = utf8ByteLength(ch)
                    }

                    if (chunkUtf8Bytes > 0 && chunkUtf8Bytes + charUtf8Bytes > safeMaxBytes) {
                        val chunk = builder.toString()
                        builder.setLength(0)
                        bytesSent += chunkUtf8Bytes
                        chunkUtf8Bytes = 0
                        chunksSent++
                        val keepGoing = onChunk(chunk, bytesSent, totalBytes)
                        if (!keepGoing) {
                            return StreamResult.Cancelled(bytesSent, chunksSent)
                        }
                    }

                    builder.append(ch)
                    if (pairLow != null) {
                        builder.append(pairLow)
                    }
                    chunkUtf8Bytes += charUtf8Bytes
                }

                if (builder.isNotEmpty()) {
                    val finalChunk = builder.toString()
                    builder.setLength(0)
                    bytesSent += chunkUtf8Bytes
                    chunksSent++
                    val keepGoing = onChunk(finalChunk, bytesSent.coerceAtMost(totalBytes), totalBytes)
                    if (!keepGoing) {
                        return StreamResult.Cancelled(bytesSent, chunksSent)
                    }
                }
            }

            StreamResult.Success(bytesSent = totalBytes, chunksSent = chunksSent)
        } catch (t: Throwable) {
            StreamResult.Failed(t.message ?: "Streaming read failure")
        }
    }

    /**
     * Reads the payload only when bounded by [maxBytes] for standard editable-field fallback.
     * Returns null when the file exceeds [maxBytes] so Binder IPC limits are never violated.
     */
    fun readBoundedForEditableField(maxBytes: Long): String? {
        synchronized(lock) {
            if (!activePayloadFile.exists() || activePayloadFile.length() == 0L) return null
            if (activePayloadFile.length() > maxBytes) return null
            return BufferedReader(
                InputStreamReader(FileInputStream(activePayloadFile), Charsets.UTF_8),
                IO_BUFFER_BYTES
            ).use { it.readText() }
        }
    }

    /**
     * Scans active_payload.txt from disk without loading it into memory.
     */
    fun inspectDiskStatus(): VaultStatus {
        synchronized(lock) {
            if (!activePayloadFile.exists() || activePayloadFile.length() == 0L) {
                return VaultStatus.EMPTY
            }
            var lines = 0L
            var lastByte = -1
            val buffer = ByteArray(IO_BUFFER_BYTES)
            FileInputStream(activePayloadFile).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    for (i in 0 until read) {
                        if (buffer[i] == '\n'.code.toByte()) {
                            lines++
                        }
                    }
                    lastByte = buffer[read - 1].toInt()
                }
            }
            if (lastByte != -1 && lastByte != '\n'.code) {
                lines++
            }
            return VaultStatus(
                exists = true,
                byteSize = activePayloadFile.length(),
                lineCount = lines,
                sourcePackage = lastSourcePackage,
                capturedAtEpochMs = if (lastCapturedAtMs > 0L) lastCapturedAtMs else activePayloadFile.lastModified()
            )
        }
    }

    /**
     * Immediately truncates and deletes active_payload.txt and any staging temp file.
     */
    fun wipe(): VaultStatus {
        synchronized(lock) {
            deleteAndTruncate(tempPayloadFile)
            deleteAndTruncate(activePayloadFile)
            lastSourcePackage = ""
            lastCapturedAtMs = 0L
            return VaultStatus.EMPTY
        }
    }

    private fun commitTempFileLocked(sourcePackage: String, lineCount: Long) {
        if (activePayloadFile.exists()) {
            deleteAndTruncate(activePayloadFile)
        }
        val renamed = tempPayloadFile.renameTo(activePayloadFile)
        if (!renamed) {
            FileInputStream(tempPayloadFile).use { input ->
                FileOutputStream(activePayloadFile, false).use { output ->
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }
            deleteAndTruncate(tempPayloadFile)
        }
        lastSourcePackage = sourcePackage
        lastCapturedAtMs = System.currentTimeMillis()
        // Touch metadata count via commit return value
        check(lineCount >= 0L)
    }

    private fun currentStatusLocked(knownLines: Long? = null): VaultStatus {
        if (!activePayloadFile.exists() || activePayloadFile.length() == 0L) {
            return VaultStatus.EMPTY
        }
        val lines = knownLines ?: inspectDiskStatus().lineCount
        return VaultStatus(
            exists = true,
            byteSize = activePayloadFile.length(),
            lineCount = lines,
            sourcePackage = lastSourcePackage,
            capturedAtEpochMs = if (lastCapturedAtMs > 0L) lastCapturedAtMs else activePayloadFile.lastModified()
        )
    }

    private fun deleteAndTruncate(file: File) {
        if (!file.exists()) return
        try {
            FileOutputStream(file, false).use { fos ->
                fos.channel.truncate(0L)
                fos.flush()
            }
        } catch (_: Throwable) {
            // Proceed to unlink even if truncate fails
        }
        file.delete()
    }

    companion object {
        const val PAYLOADS_DIR_NAME = "payloads"
        const val ACTIVE_PAYLOAD_FILE_NAME = "active_payload.txt"
        const val TEMP_PAYLOAD_FILE_NAME = "active_payload.tmp"
        const val IO_BUFFER_BYTES = 16 * 1024
        const val IO_BUFFER_CHARS = 8 * 1024
        const val MIN_CHUNK_BYTES = 512
        const val MAX_CHUNK_BYTES = 4096
        const val DEFAULT_CHUNK_BYTES = 2048
        const val DEFAULT_CHUNK_DELAY_MS = 20L
        const val MAX_EDITABLE_FALLBACK_BYTES = 256L * 1024L

        @Volatile
        private var instance: PayloadVault? = null

        fun getInstance(context: Context): PayloadVault {
            return instance ?: synchronized(this) {
                instance ?: PayloadVault(context.applicationContext.filesDir).also {
                    instance = it
                }
            }
        }

        internal fun utf8ByteLength(ch: Char): Int {
            val code = ch.code
            return when {
                code <= 0x7F -> 1
                code <= 0x7FF -> 2
                else -> 3
            }
        }
    }
}
