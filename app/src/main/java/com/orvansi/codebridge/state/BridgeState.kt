package com.orvansi.codebridge.state

import com.orvansi.codebridge.vault.VaultStatus
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class InjectionProgress {
    data object Idle : InjectionProgress()
    data class Streaming(
        val bytesSent: Long,
        val totalBytes: Long,
        val chunksSent: Int
    ) : InjectionProgress() {
        val percent: Int
            get() = if (totalBytes <= 0L) 0 else ((bytesSent * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    data class TurboDispatched(val targetPath: String) : InjectionProgress()
    data class Completed(val message: String, val timestampMs: Long = System.currentTimeMillis()) : InjectionProgress()
    data class Error(val message: String, val timestampMs: Long = System.currentTimeMillis()) : InjectionProgress()
}

sealed class ImeCommand {
    data class StartChunkedPaste(
        val chunkSizeBytes: Int,
        val chunkDelayMs: Long
    ) : ImeCommand()

    data object CancelPaste : ImeCommand()
}

data class BridgeLogEntry(
    val timestampLabel: String,
    val tag: String,
    val message: String,
    val isError: Boolean = false
)

/**
 * In-memory reactive coordination bus holding only metadata and commands—never payload contents.
 */
object BridgeState {
    const val TERMUX_PACKAGE = "com.termux"
    const val GEMINI_PACKAGE = "com.google.android.apps.bard"
    const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"

    private const val MAX_LOG_ENTRIES = 14

    private val _vaultStatus = MutableStateFlow(VaultStatus.EMPTY)
    val vaultStatus: StateFlow<VaultStatus> = _vaultStatus.asStateFlow()

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    private val _accessibilityConnected = MutableStateFlow(false)
    val accessibilityConnected: StateFlow<Boolean> = _accessibilityConnected.asStateFlow()

    private val _imeConnected = MutableStateFlow(false)
    val imeConnected: StateFlow<Boolean> = _imeConnected.asStateFlow()

    private val _injectionProgress = MutableStateFlow<InjectionProgress>(InjectionProgress.Idle)
    val injectionProgress: StateFlow<InjectionProgress> = _injectionProgress.asStateFlow()

    private val _overlayToast = MutableStateFlow<String?>(null)
    val overlayToast: StateFlow<String?> = _overlayToast.asStateFlow()

    private val _logs = MutableStateFlow<List<BridgeLogEntry>>(emptyList())
    val logs: StateFlow<List<BridgeLogEntry>> = _logs.asStateFlow()

    private val _imeCommands = MutableSharedFlow<ImeCommand>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val imeCommands: SharedFlow<ImeCommand> = _imeCommands.asSharedFlow()

    fun updateVaultStatus(status: VaultStatus) {
        _vaultStatus.value = status
    }

    fun updateForegroundPackage(pkg: String?) {
        _foregroundPackage.value = pkg
    }

    fun updateAccessibilityConnected(connected: Boolean) {
        _accessibilityConnected.value = connected
    }

    fun updateImeConnected(connected: Boolean) {
        _imeConnected.value = connected
    }

    fun updateInjectionProgress(progress: InjectionProgress) {
        _injectionProgress.value = progress
    }

    fun showOverlayToast(message: String?) {
        _overlayToast.value = message
    }

    fun emitImeCommand(command: ImeCommand): Boolean {
        return _imeCommands.tryEmit(command)
    }

    fun appendLog(tag: String, message: String, isError: Boolean = false) {
        val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
        val entry = BridgeLogEntry(
            timestampLabel = formatter.format(Date()),
            tag = tag,
            message = message,
            isError = isError
        )
        val current = _logs.value
        _logs.value = (listOf(entry) + current).take(MAX_LOG_ENTRIES)
    }
}
