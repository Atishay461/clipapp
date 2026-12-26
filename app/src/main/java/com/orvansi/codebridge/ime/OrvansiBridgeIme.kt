package com.orvansi.codebridge.ime

import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.orvansi.codebridge.inject.Haptics
import com.orvansi.codebridge.state.BridgePrefs
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.ImeCommand
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.vault.PayloadVault
import com.orvansi.codebridge.vault.StreamResult
import com.orvansi.codebridge.vault.VaultStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Ultra-minimal companion InputMethodService that streams filesDir/payloads/active_payload.txt
 * directly into Termux's TerminalView via InputConnection.commitText in safe UTF-8-aligned chunks
 * with adaptive micro-delays and automatic post-paste deletion.
 */
class OrvansiBridgeIme : InputMethodService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var vault: PayloadVault
    private lateinit var prefs: BridgePrefs

    private var streamJob: Job? = null
    private var statusView: TextView? = null
    private var pasteButton: TextView? = null
    private var progressBar: ProgressBar? = null
    private var barContainer: LinearLayout? = null

    override fun onCreate() {
        super.onCreate()
        vault = PayloadVault.getInstance(this)
        prefs = BridgePrefs.getInstance(this)
        BridgeState.updateImeConnected(true)

        serviceScope.launch {
            BridgeState.imeCommands.collect { command ->
                when (command) {
                    is ImeCommand.StartChunkedPaste -> startStreaming(
                        chunkSizeBytes = command.chunkSizeBytes,
                        baseDelayMs = command.chunkDelayMs
                    )
                    is ImeCommand.CancelPaste -> cancelStreaming("Stream cancelled")
                }
            }
        }

        serviceScope.launch {
            combine(
                BridgeState.vaultStatus,
                BridgeState.injectionProgress
            ) { vaultStatus, progress -> vaultStatus to progress }
                .collect { (vaultStatus, progress) ->
                    renderCompactBar(vaultStatus, progress)
                }
        }
    }

    override fun onDestroy() {
        streamJob?.cancel()
        BridgeState.updateImeConnected(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        BridgeState.updateImeConnected(true)
        attribute?.packageName?.let { pkg ->
            if (pkg != packageName) {
                BridgeState.updateForegroundPackage(pkg)
            }
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        if (streamJob?.isActive == true && currentInputConnection == null) {
            cancelStreaming("Input focus lost")
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#09090B"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }
        barContainer = bar

        val topDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#27272A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            )
        }

        val status = TextView(this).apply {
            text = "ORVANSI IME · IDLE"
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        statusView = status
        bar.addView(status)

        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(8)
            }
        }
        progressBar = spinner
        bar.addView(spinner)

        val pasteBg = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor("#18181B"))
            setStroke(dp(1), Color.parseColor("#22C55E"))
        }
        val pasteBtn = TextView(this).apply {
            text = "PASTE"
            background = pasteBg
            setTextColor(Color.parseColor("#22C55E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                if (streamJob?.isActive == true) {
                    cancelStreaming("Stopped by user")
                } else {
                    val s = prefs.settings.value
                    startStreaming(s.chunkSizeBytes, s.chunkDelayMs)
                }
            }
        }
        pasteButton = pasteBtn
        bar.addView(pasteBtn)

        val switchBg = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor("#18181B"))
            setStroke(dp(1), Color.parseColor("#3F3F46"))
        }
        val switchBtn = TextView(this).apply {
            text = "KEYBD"
            background = switchBg
            setTextColor(Color.parseColor("#D4D4D8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            contentDescription = "Switch keyboard"
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            }
        }
        bar.addView(switchBtn)

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topDivider)
            addView(bar)
        }

        renderCompactBar(BridgeState.vaultStatus.value, BridgeState.injectionProgress.value)
        return wrapper
    }

    private fun startStreaming(chunkSizeBytes: Int, baseDelayMs: Long) {
        if (streamJob?.isActive == true) return
        val ic = currentInputConnection
        if (ic == null) {
            val msg = "No active cursor input connection"
            BridgeState.updateInjectionProgress(InjectionProgress.Error(msg))
            BridgeState.showOverlayToast("Focus cursor")
            BridgeState.appendLog("IME", msg, isError = true)
            Haptics.notifyError(this)
            return
        }

        val initialStatus = vault.inspectDiskStatus()
        if (!initialStatus.isReady) {
            BridgeState.updateVaultStatus(initialStatus)
            BridgeState.showOverlayToast("Vault empty")
            return
        }

        BridgeState.updateInjectionProgress(
            InjectionProgress.Streaming(bytesSent = 0L, totalBytes = initialStatus.byteSize, chunksSent = 0)
        )
        BridgeState.appendLog(
            "IME",
            "Streaming ${initialStatus.lineCount} lines (${initialStatus.formattedSize()}) in ${chunkSizeBytes}B chunks"
        )

        streamJob = serviceScope.launch {
            var lastCommitLatencyMs = 0L
            var chunkCounter = 0
            try {
                val result = vault.streamChunks(chunkSizeBytes) { chunk, bytesSent, totalBytes ->
                    val activeIc = currentInputConnection ?: return@streamChunks false

                    val startMs = SystemClock.elapsedRealtime()
                    val committed = activeIc.commitText(chunk, 1)
                    lastCommitLatencyMs = SystemClock.elapsedRealtime() - startMs

                    if (!committed) {
                        return@streamChunks false
                    }

                    chunkCounter++
                    BridgeState.updateInjectionProgress(
                        InjectionProgress.Streaming(
                            bytesSent = bytesSent,
                            totalBytes = totalBytes,
                            chunksSent = chunkCounter
                        )
                    )

                    if (bytesSent < totalBytes) {
                        val adaptiveDelay = computeAdaptiveDelayMs(
                            baseDelayMs = baseDelayMs,
                            totalBytes = totalBytes,
                            lastCommitLatencyMs = lastCommitLatencyMs
                        )
                        delay(adaptiveDelay)
                    }
                    true
                }

                when (result) {
                    is StreamResult.Success -> {
                        val wiped = vault.wipe()
                        BridgeState.updateVaultStatus(wiped)
                        BridgeState.updateInjectionProgress(
                            InjectionProgress.Completed("Streamed ${result.chunksSent} chunks & wiped vault")
                        )
                        BridgeState.showOverlayToast("✓ Pasted & wiped")
                        BridgeState.appendLog(
                            "IME",
                            "Committed ${result.chunksSent} chunks (${result.bytesSent} B) & wiped active_payload.txt"
                        )
                        Haptics.confirmInjectAndWipe(this@OrvansiBridgeIme)
                    }

                    is StreamResult.Cancelled -> {
                        BridgeState.updateInjectionProgress(
                            InjectionProgress.Error("Stream interrupted at ${result.bytesSent} B (payload preserved)")
                        )
                        BridgeState.showOverlayToast("Paused")
                        BridgeState.appendLog("IME", "Stream stopped at ${result.bytesSent} B; vault kept", isError = true)
                        Haptics.notifyError(this@OrvansiBridgeIme)
                    }

                    is StreamResult.Empty -> {
                        BridgeState.updateVaultStatus(VaultStatus.EMPTY)
                        BridgeState.updateInjectionProgress(InjectionProgress.Idle)
                    }

                    is StreamResult.Failed -> {
                        BridgeState.updateInjectionProgress(InjectionProgress.Error(result.message))
                        BridgeState.showOverlayToast("Stream error")
                        BridgeState.appendLog("IME", "Error: ${result.message}", isError = true)
                        Haptics.notifyError(this@OrvansiBridgeIme)
                    }
                }
            } catch (_: CancellationException) {
                BridgeState.updateInjectionProgress(InjectionProgress.Idle)
            }
        }
    }

    private fun cancelStreaming(reason: String) {
        streamJob?.cancel()
        streamJob = null
        BridgeState.updateInjectionProgress(InjectionProgress.Idle)
        BridgeState.showOverlayToast(reason)
        BridgeState.appendLog("IME", reason)
    }

    private fun computeAdaptiveDelayMs(
        baseDelayMs: Long,
        totalBytes: Long,
        lastCommitLatencyMs: Long
    ): Long {
        var extra = 0L
        if (totalBytes > 512L * 1024L) extra += 4L
        if (totalBytes > 2L * 1024L * 1024L) extra += 6L
        if (lastCommitLatencyMs > 25L) extra += (lastCommitLatencyMs / 2L).coerceAtMost(25L)
        return (baseDelayMs + extra).coerceIn(BridgePrefs.MIN_DELAY_MS, 80L)
    }

    private fun renderCompactBar(vaultStatus: VaultStatus, progress: InjectionProgress) {
        val status = statusView ?: return
        val btn = pasteButton ?: return
        val spinner = progressBar ?: return
        val btnBg = btn.background as? GradientDrawable

        when (progress) {
            is InjectionProgress.Streaming -> {
                spinner.visibility = View.VISIBLE
                status.text = "STREAMING ${progress.percent}%…"
                status.setTextColor(Color.parseColor("#F59E0B"))
                btn.text = "STOP"
                btn.setTextColor(Color.parseColor("#EF4444"))
                btnBg?.setStroke(dp(1), Color.parseColor("#EF4444"))
            }

            else -> {
                spinner.visibility = View.GONE
                if (vaultStatus.isReady) {
                    status.text = "${vaultStatus.compactBadge()} (${vaultStatus.formattedSize()})"
                    status.setTextColor(Color.parseColor("#22C55E"))
                    btn.text = "PASTE"
                    btn.setTextColor(Color.parseColor("#22C55E"))
                    btnBg?.setStroke(dp(1), Color.parseColor("#22C55E"))
                    btn.isEnabled = true
                } else {
                    status.text = "ORVANSI IME · VAULT EMPTY"
                    status.setTextColor(Color.parseColor("#71717A"))
                    btn.text = "EMPTY"
                    btn.setTextColor(Color.parseColor("#52525B"))
                    btnBg?.setStroke(dp(1), Color.parseColor("#27272A"))
                    btn.isEnabled = false
                }
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        fun isImeEnabled(context: Context): Boolean {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                ?: return false
            val targetClass = OrvansiBridgeIme::class.java.name
            return imm.enabledInputMethodList.any { info ->
                info.packageName == context.packageName && info.serviceName == targetClass
            }
        }

        fun isImeSelected(context: Context): Boolean {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            ) ?: return false
            val expected = ComponentName(context, OrvansiBridgeIme::class.java)
            return current == expected.flattenToShortString() || current == expected.flattenToString()
        }
    }
}
