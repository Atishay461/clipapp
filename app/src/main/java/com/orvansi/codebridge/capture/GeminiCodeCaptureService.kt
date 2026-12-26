package com.orvansi.codebridge.capture

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.orvansi.codebridge.inject.Haptics
import com.orvansi.codebridge.inject.TermuxInjectionCoordinator
import com.orvansi.codebridge.overlay.FloatingPasteOverlay
import com.orvansi.codebridge.state.BridgePrefs
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.ImeCommand
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.vault.PayloadVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Core Accessibility Service that intercepts Gemini code-block "Copy" / "Copy code" button
 * taps, extracts exact raw code text directly from the Accessibility tree into private internal
 * storage (filesDir/payloads/active_payload.txt), and manages the floating PASTE overlay.
 */
class GeminiCodeCaptureService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var vault: PayloadVault
    private lateinit var prefs: BridgePrefs
    private var overlay: FloatingPasteOverlay? = null
    private var toastClearJob: Job? = null
    private var lastCaptureEpochMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        vault = PayloadVault.getInstance(this)
        prefs = BridgePrefs.getInstance(this)
        overlay = FloatingPasteOverlay(
            context = this,
            prefs = prefs,
            onPasteClicked = { handlePasteTap() },
            onCancelClicked = { handleCancelOrWipeTap() }
        )

        BridgeState.updateAccessibilityConnected(true)
        BridgeState.appendLog("A11Y", "Capture service connected")

        // Sync persisted disk payload state immediately
        serviceScope.launch(Dispatchers.IO) {
            val status = vault.inspectDiskStatus()
            BridgeState.updateVaultStatus(status)
        }

        // Observe state changes to keep the floating overlay synchronized
        serviceScope.launch {
            combine(
                BridgeState.vaultStatus,
                BridgeState.foregroundPackage,
                BridgeState.injectionProgress,
                BridgeState.overlayToast,
                prefs.settings
            ) { vaultStatus, fgPkg, progress, toast, settings ->
                OverlaySnapshot(vaultStatus, fgPkg, progress, toast, settings.onlyShowInTermux)
            }.collect { snap ->
                overlay?.render(
                    vaultStatus = snap.vaultStatus,
                    foregroundPackage = snap.foregroundPackage,
                    progress = snap.progress,
                    toastMessage = snap.toast,
                    onlyShowInTermux = snap.onlyShowInTermux
                )
            }
        }

        // Auto-clear transient toast messages after a short period
        serviceScope.launch {
            BridgeState.overlayToast.collect { msg ->
                toastClearJob?.cancel()
                if (msg != null) {
                    toastClearJob = serviceScope.launch {
                        delay(2200L)
                        BridgeState.showOverlayToast(null)
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg != null && pkg != packageName) {
                    BridgeState.updateForegroundPackage(pkg)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Keep foreground package tracking accurate inside split-screen / quick-switch flows
                if (pkg == BridgeState.TERMUX_PACKAGE || CodeBlockExtractor.isPriorityPackage(pkg)) {
                    BridgeState.updateForegroundPackage(pkg)
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (pkg != null && pkg != packageName) {
                    BridgeState.updateForegroundPackage(pkg)
                }
                handleViewClicked(event, pkg)
            }
        }
    }

    override fun onInterrupt() {
        BridgeState.appendLog("A11Y", "Service interrupted", isError = true)
    }

    override fun onDestroy() {
        overlay?.detach()
        overlay = null
        BridgeState.updateAccessibilityConnected(false)
        BridgeState.appendLog("A11Y", "Capture service disconnected")
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleViewClicked(event: AccessibilityEvent, packageName: String?) {
        if (packageName == packageNameSelf()) return

        val now = System.currentTimeMillis()
        // Debounce double-click event bursts from nested clickable containers
        if (now - lastCaptureEpochMs < 350L) return

        val sourceNode = event.source ?: return
        val chunks = extractCodeFromClick(sourceNode, packageName)

        if (chunks == null) {
            // Not a Copy button click
            return
        }

        lastCaptureEpochMs = now
        if (chunks.isEmpty()) {
            BridgeState.showOverlayToast("No text — use Share")
            BridgeState.appendLog(
                "CAPTURE",
                "Copy tap detected in ${packageName ?: "unknown"}, but code node exposed no text — use Share",
                isError = true
            )
            Haptics.notifyError(this)
            return
        }

        val src = packageName ?: "unknown"
        serviceScope.launch(Dispatchers.IO) {
            val status = vault.writeFromChunks(chunks.asSequence(), src)
            withContext(Dispatchers.Main.immediate) {
                BridgeState.updateVaultStatus(status)
                BridgeState.updateInjectionProgress(InjectionProgress.Idle)
                BridgeState.showOverlayToast(status.compactBadge())
                BridgeState.appendLog(
                    "CAPTURE",
                    "Captured ${status.lineCount} lines (${status.formattedSize()}) from $src"
                )
                Haptics.confirmCapture(this@GeminiCodeCaptureService)
            }
        }
    }

    /**
     * Returns null when the click was NOT on a Copy button; returns emptyList() when a Copy
     * button was tapped but no code text could be extracted; returns non-empty chunk list on success.
     */
    private fun extractCodeFromClick(
        sourceNode: AccessibilityNodeInfo,
        packageName: String?
    ): List<String>? {
        val pool = AccessibilityNodePool()
        return pool.use {
            val wrappedSource = pool.wrap(sourceNode, recycleOnClose = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
            val copyButton = CodeBlockExtractor.resolveCopyButtonNode(wrappedSource, packageName)
                ?: return@use null
            CodeBlockExtractor.extractCodeChunks(copyButton)
        }
    }

    private fun handlePasteTap() {
        val progress = BridgeState.injectionProgress.value
        if (progress is InjectionProgress.Streaming || progress is InjectionProgress.TurboDispatched) {
            return
        }
        TermuxInjectionCoordinator.triggerPaste(this, vault, prefs)
    }

    private fun handleCancelOrWipeTap() {
        val progress = BridgeState.injectionProgress.value
        if (progress is InjectionProgress.Streaming) {
            BridgeState.emitImeCommand(ImeCommand.CancelPaste)
            return
        }
        if (progress is InjectionProgress.TurboDispatched) {
            com.orvansi.codebridge.termux.TermuxTurboBridge.cleanupHandoff(
                this,
                com.orvansi.codebridge.termux.TermuxTurboBridge.lastPendingHandoffUri,
                com.orvansi.codebridge.termux.TermuxTurboBridge.lastPendingHandoffFile
            )
            BridgeState.updateInjectionProgress(InjectionProgress.Idle)
            BridgeState.showOverlayToast("Cancelled")
            BridgeState.appendLog("TURBO", "Cancelled pending wait (vault kept)")
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            val wiped = vault.wipe()
            withContext(Dispatchers.Main.immediate) {
                BridgeState.updateVaultStatus(wiped)
                BridgeState.updateInjectionProgress(InjectionProgress.Idle)
                BridgeState.showOverlayToast("Wiped")
                BridgeState.appendLog("VAULT", "Cleared via floating × button")
            }
        }
    }

    private fun packageNameSelf(): String = applicationContext.packageName

    private data class OverlaySnapshot(
        val vaultStatus: com.orvansi.codebridge.vault.VaultStatus,
        val foregroundPackage: String?,
        val progress: InjectionProgress,
        val toast: String?,
        val onlyShowInTermux: Boolean
    )
}
