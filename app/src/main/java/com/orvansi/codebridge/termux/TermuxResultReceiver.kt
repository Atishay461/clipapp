package com.orvansi.codebridge.termux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.orvansi.codebridge.inject.Haptics
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.vault.PayloadVault
import java.io.File

/**
 * Receives completion results from Termux's RUN_COMMAND PendingIntent.
 * Immediately wipes both the internal vault and any remaining handoff file on exitCode 0.
 */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val resultBundle: Bundle? = intent.getBundleExtra(TermuxTurboBridge.EXTRA_TERMUX_RESULT)
        val exitCode = resultBundle?.getInt("exitCode", -1) ?: -1
        val errCode = resultBundle?.getInt("err", 0) ?: 0
        val stderr = resultBundle?.getString("stderr")?.trim().orEmpty()
        val errmsg = resultBundle?.getString("errmsg")?.trim().orEmpty()

        val handoffUri = intent.getStringExtra(TermuxTurboBridge.EXTRA_HANDOFF_URI)?.let { Uri.parse(it) }
        val handoffFile = intent.getStringExtra(TermuxTurboBridge.EXTRA_HANDOFF_PATH)?.let { File(it) }
        val targetPath = intent.getStringExtra(TermuxTurboBridge.EXTRA_TARGET_PATH)
            ?: "${TermuxTurboBridge.TERMUX_HOME}/orvansi_payload.txt"

        // Always clean up the external handoff file so zero stale code lingers in shared Downloads
        TermuxTurboBridge.cleanupHandoff(context, handoffUri, handoffFile)

        if (exitCode == 0 && errCode == 0) {
            val vault = PayloadVault.getInstance(context)
            val wiped = vault.wipe()
            BridgeState.updateVaultStatus(wiped)
            BridgeState.updateInjectionProgress(InjectionProgress.Completed("Turbo injected → $targetPath & wiped"))
            BridgeState.showOverlayToast("✓ Turbo wiped")
            BridgeState.appendLog("TURBO", "Injected → $targetPath & wiped vault")
            Haptics.confirmInjectAndWipe(context)
        } else {
            val detail = when {
                errmsg.isNotEmpty() -> errmsg
                stderr.isNotEmpty() -> stderr
                else -> "exit=$exitCode err=$errCode (check allow-external-apps & termux-setup-storage)"
            }
            BridgeState.updateInjectionProgress(InjectionProgress.Error(detail))
            BridgeState.showOverlayToast("Turbo error")
            BridgeState.appendLog("TURBO", "Failed: $detail", isError = true)
            Haptics.notifyError(context)
        }
    }
}
