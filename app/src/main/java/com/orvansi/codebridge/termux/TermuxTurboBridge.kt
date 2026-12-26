package com.orvansi.codebridge.termux

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.vault.PayloadVault
import java.io.File
import java.io.FileOutputStream

data class TermuxEnvironmentStatus(
    val isTermuxInstalled: Boolean,
    val hasRunCommandPermission: Boolean,
    val notes: String
)

sealed class TurboDispatchResult {
    data class Dispatched(val targetPath: String, val handoffUriString: String?) : TurboDispatchResult()
    data class Failed(val reason: String) : TurboDispatchResult()
}

/**
 * Secondary Turbo Path: streams active_payload.txt to a temporary shared Downloads handoff file
 * and triggers Termux via com.termux.RUN_COMMAND to copy it directly into Termux home and wipe
 * the handoff copy in under a second with zero PTY rendering lag.
 */
object TermuxTurboBridge {
    const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    const val TERMUX_SERVICE_CLASS = "com.termux.app.RunCommandService"
    const val TERMUX_SH_PATH = "/data/data/com.termux/files/usr/bin/sh"
    const val TERMUX_HOME = "/data/data/com.termux/files/home"

    const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

    const val EXTRA_HANDOFF_URI = "orvansi_handoff_uri"
    const val EXTRA_HANDOFF_PATH = "orvansi_handoff_path"
    const val EXTRA_TARGET_PATH = "orvansi_target_path"
    const val EXTRA_TERMUX_RESULT = "result"

    private const val HANDOFF_SUBDIR = "OrvansiBridge"

    @Volatile
    var lastPendingHandoffUri: Uri? = null

    @Volatile
    var lastPendingHandoffFile: File? = null

    fun inspectEnvironment(context: Context): TermuxEnvironmentStatus {
        val installed = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    BridgeState.TERMUX_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(BridgeState.TERMUX_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        val permissionGranted = ContextCompat.checkSelfPermission(
            context,
            PERMISSION_RUN_COMMAND
        ) == PackageManager.PERMISSION_GRANTED

        val notes = when {
            !installed -> "Termux (com.termux) not installed"
            !permissionGranted -> "Grant RUN_COMMAND permission in App Info or enable allow-external-apps=true"
            else -> "Ready — ensure allow-external-apps=true in ~/.termux/termux.properties"
        }

        return TermuxEnvironmentStatus(
            isTermuxInstalled = installed,
            hasRunCommandPermission = permissionGranted,
            notes = notes
        )
    }

    fun dispatch(
        context: Context,
        vault: PayloadVault,
        outputFileName: String
    ): TurboDispatchResult {
        val env = inspectEnvironment(context)
        if (!env.isTermuxInstalled) {
            return TurboDispatchResult.Failed("Termux is not installed")
        }
        if (!env.hasRunCommandPermission) {
            return TurboDispatchResult.Failed("RUN_COMMAND permission denied — check App Info")
        }
        if (!vault.inspectDiskStatus().isReady) {
            return TurboDispatchResult.Failed("Vault is empty")
        }

        val safeFileName = sanitizeFileName(outputFileName)
        val handoffName = "orvansi_handoff_${System.currentTimeMillis()}.txt"
        val handoff = writeHandoffFile(context, vault, handoffName)
            ?: return TurboDispatchResult.Failed("Failed to create shared handoff file in Downloads/$HANDOFF_SUBDIR")

        lastPendingHandoffUri = handoff.mediaStoreUri
        lastPendingHandoffFile = handoff.rawFile

        val targetPath = "$TERMUX_HOME/$safeFileName"
        val script = buildCopyAndCleanupScript()

        val resultIntent = Intent(context, TermuxResultReceiver::class.java).apply {
            putExtra(EXTRA_TARGET_PATH, targetPath)
            handoff.mediaStoreUri?.let { putExtra(EXTRA_HANDOFF_URI, it.toString()) }
            handoff.rawFile?.let { putExtra(EXTRA_HANDOFF_PATH, it.absolutePath) }
        }

        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            (System.currentTimeMillis() and 0x7FFF_FFFF).toInt(),
            resultIntent,
            pendingFlags
        )

        val runIntent = Intent().apply {
            setClassName(BridgeState.TERMUX_PACKAGE, TERMUX_SERVICE_CLASS)
            action = ACTION_RUN_COMMAND
            putExtra(EXTRA_COMMAND_PATH, TERMUX_SH_PATH)
            putExtra(
                EXTRA_ARGUMENTS,
                arrayOf("-c", script, "orvansi", handoff.termuxReadablePath, targetPath)
            )
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(runIntent)
            } else {
                context.startService(runIntent)
            }
            TurboDispatchResult.Dispatched(targetPath, handoff.mediaStoreUri?.toString())
        } catch (se: SecurityException) {
            cleanupHandoff(context, handoff.mediaStoreUri, handoff.rawFile)
            TurboDispatchResult.Failed("Termux blocked RUN_COMMAND (${se.message ?: "check allow-external-apps=true"})")
        } catch (t: Throwable) {
            cleanupHandoff(context, handoff.mediaStoreUri, handoff.rawFile)
            TurboDispatchResult.Failed("RUN_COMMAND failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun cleanupHandoff(context: Context, mediaUri: Uri?, rawFile: File?) {
        if (mediaUri != null) {
            try {
                context.contentResolver.delete(mediaUri, null, null)
            } catch (_: Throwable) {
                // Best-effort cleanup
            }
        }
        if (rawFile != null && rawFile.exists()) {
            try {
                FileOutputStream(rawFile, false).use { it.channel.truncate(0L) }
            } catch (_: Throwable) {
                // Continue unlink
            }
            rawFile.delete()
        }
        if (lastPendingHandoffUri == mediaUri) lastPendingHandoffUri = null
        if (lastPendingHandoffFile == rawFile) lastPendingHandoffFile = null
    }

    private fun buildCopyAndCleanupScript(): String {
        return "SRC=\"\$1\"; DST=\"\$2\"; " +
            "ALT=\"\$HOME/storage/downloads/$HANDOFF_SUBDIR/\$(basename \"\$SRC\")\"; " +
            "if [ -f \"\$SRC\" ]; then IN=\"\$SRC\"; elif [ -f \"\$ALT\" ]; then IN=\"\$ALT\"; else echo \"Handoff not readable — run termux-setup-storage\" >&2; exit 2; fi; " +
            "cp \"\$IN\" \"\$DST\" && rm -f \"\$IN\" && printf \"OK:%s\" \"\$DST\""
    }

    private fun writeHandoffFile(
        context: Context,
        vault: PayloadVault,
        fileName: String
    ): HandoffHandle? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$HANDOFF_SUBDIR")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                val out = resolver.openOutputStream(uri, "w") ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
                val copied = out.use { vault.copyToOutputStream(it) }
                if (copied <= 0L) {
                    resolver.delete(uri, null, null)
                    return null
                }
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                HandoffHandle(
                    mediaStoreUri = uri,
                    rawFile = null,
                    termuxReadablePath = "/sdcard/Download/$HANDOFF_SUBDIR/$fileName"
                )
            } catch (_: Throwable) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dir = File(downloads, HANDOFF_SUBDIR)
            if (!dir.exists() && !dir.mkdirs()) return null
            val file = File(dir, fileName)
            try {
                val copied = FileOutputStream(file, false).use { vault.copyToOutputStream(it) }
                if (copied <= 0L) {
                    file.delete()
                    return null
                }
                HandoffHandle(
                    mediaStoreUri = null,
                    rawFile = file,
                    termuxReadablePath = file.absolutePath
                )
            } catch (_: Throwable) {
                file.delete()
                null
            }
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return if (cleaned.isEmpty()) "orvansi_payload.txt" else cleaned
    }

    private data class HandoffHandle(
        val mediaStoreUri: Uri?,
        val rawFile: File?,
        val termuxReadablePath: String
    )
}
