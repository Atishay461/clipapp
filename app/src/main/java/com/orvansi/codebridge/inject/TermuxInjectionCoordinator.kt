package com.orvansi.codebridge.inject

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import com.orvansi.codebridge.ime.OrvansiBridgeIme
import com.orvansi.codebridge.state.BridgePrefs
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.ImeCommand
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.termux.TermuxTurboBridge
import com.orvansi.codebridge.termux.TurboDispatchResult
import com.orvansi.codebridge.vault.PayloadVault

/**
 * Coordinates the dual-path zero-clipboard injector:
 * 1) Optional Termux Turbo Mode (com.termux.RUN_COMMAND file handoff)
 * 2) Primary Path: Chunked Micro-IME (OrvansiBridgeIme InputConnection stream)
 * 3) Fallback Path: Direct ACTION_SET_TEXT splice for standard editable fields
 *
 * Uses zero system clipboard APIs.
 */
object TermuxInjectionCoordinator {

    fun triggerPaste(
        service: AccessibilityService,
        vault: PayloadVault,
        prefs: BridgePrefs
    ) {
        val status = vault.inspectDiskStatus()
        if (!status.isReady) {
            BridgeState.updateVaultStatus(status)
            BridgeState.showOverlayToast("Vault empty")
            return
        }

        val settings = prefs.settings.value
        val foregroundPkg = BridgeState.foregroundPackage.value
            ?: service.rootInActiveWindow?.packageName?.toString()
        val isTermux = foregroundPkg == BridgeState.TERMUX_PACKAGE

        // Path 1: Termux Turbo Mode (instant file bridge via RUN_COMMAND)
        if (isTermux && settings.turboModeEnabled) {
            BridgeState.updateInjectionProgress(
                InjectionProgress.TurboDispatched("${TermuxTurboBridge.TERMUX_HOME}/${settings.turboOutputFileName}")
            )
            val result = TermuxTurboBridge.dispatch(service, vault, settings.turboOutputFileName)
            when (result) {
                is TurboDispatchResult.Dispatched -> {
                    BridgeState.appendLog("TURBO", "Dispatched RUN_COMMAND → ${result.targetPath}")
                }
                is TurboDispatchResult.Failed -> {
                    BridgeState.updateInjectionProgress(InjectionProgress.Error(result.reason))
                    BridgeState.showOverlayToast("Turbo failed")
                    BridgeState.appendLog("TURBO", result.reason, isError = true)
                    Haptics.notifyError(service)
                }
            }
            return
        }

        // Path 2: Primary Chunked Micro-IME Stream
        if (isTermux || BridgeState.imeConnected.value) {
            if (BridgeState.imeConnected.value && OrvansiBridgeIme.isImeSelected(service)) {
                val dispatched = BridgeState.emitImeCommand(
                    ImeCommand.StartChunkedPaste(
                        chunkSizeBytes = settings.chunkSizeBytes,
                        chunkDelayMs = settings.chunkDelayMs
                    )
                )
                if (!dispatched) {
                    BridgeState.appendLog("IME", "Command queue busy", isError = true)
                }
                return
            }

            // Orvansi IME is enabled or needs selection — pop the system IME picker
            if (isTermux) {
                val message = if (OrvansiBridgeIme.isImeEnabled(service)) {
                    "Pick Orvansi IME"
                } else {
                    "Enable Orvansi IME"
                }
                BridgeState.showOverlayToast(message)
                BridgeState.appendLog(
                    "IME",
                    "Select Orvansi Bridge IME to stream directly into Termux cursor"
                )
                val imm = service.getSystemService(AccessibilityService.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
                return
            }
        }

        // Path 3: Standard editable field fallback via ACTION_SET_TEXT (no system clipboard)
        val injected = tryInjectEditableField(service, vault)
        if (!injected) {
            if (OrvansiBridgeIme.isImeEnabled(service)) {
                BridgeState.showOverlayToast("Pick Orvansi IME")
                val imm = service.getSystemService(AccessibilityService.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            } else {
                BridgeState.showOverlayToast("No editable field")
            }
        }
    }

    private fun tryInjectEditableField(
        service: AccessibilityService,
        vault: PayloadVault
    ): Boolean {
        val focused = findFocusedEditableNode(service) ?: return false
        try {
            val payload = vault.readBoundedForEditableField(PayloadVault.MAX_EDITABLE_FALLBACK_BYTES)
            if (payload == null) {
                BridgeState.updateInjectionProgress(
                    InjectionProgress.Error("Payload >256 KB — use Orvansi Bridge IME to avoid Binder limit")
                )
                BridgeState.showOverlayToast("Use Orvansi IME")
                BridgeState.appendLog("INJECT", "Skipped ACTION_SET_TEXT (>256 KB); switch to Orvansi IME", isError = true)
                Haptics.notifyError(service)
                return true
            }

            val showingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focused.isShowingHintText
            } else {
                false
            }
            val existing = if (showingHint) "" else focused.text?.toString().orEmpty()
            val selStart = focused.textSelectionStart
            val selEnd = focused.textSelectionEnd

            val merged = if (selStart >= 0 && selEnd >= selStart && selEnd <= existing.length) {
                existing.substring(0, selStart) + payload + existing.substring(selEnd)
            } else {
                existing + payload
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
            }

            val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                val wiped = vault.wipe()
                BridgeState.updateVaultStatus(wiped)
                BridgeState.updateInjectionProgress(InjectionProgress.Completed("Injected via ACTION_SET_TEXT & wiped"))
                BridgeState.showOverlayToast("✓ Pasted & wiped")
                BridgeState.appendLog("INJECT", "Injected ${payload.length} chars via ACTION_SET_TEXT & wiped vault")
                Haptics.confirmInjectAndWipe(service)
            } else {
                BridgeState.appendLog("INJECT", "Target field rejected ACTION_SET_TEXT", isError = true)
                BridgeState.showOverlayToast("Use Orvansi IME")
                Haptics.notifyError(service)
            }
            return ok
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try {
                    @Suppress("DEPRECATION")
                    focused.recycle()
                } catch (_: Throwable) {
                    // Safe ignore
                }
            }
        }
    }

    private fun findFocusedEditableNode(service: AccessibilityService): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        val inputFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocus != null && inputFocus.isEditable) {
            return inputFocus
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && inputFocus != null) {
            try {
                @Suppress("DEPRECATION")
                inputFocus.recycle()
            } catch (_: Throwable) {
            }
        }
        return if (root.isEditable) root else null
    }
}
