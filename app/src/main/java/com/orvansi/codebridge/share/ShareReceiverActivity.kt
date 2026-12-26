package com.orvansi.codebridge.share

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.orvansi.codebridge.inject.Haptics
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.vault.PayloadVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fallback ACTION_SEND receiver that streams shared text/plain or text file streams directly
 * into filesDir/payloads/active_payload.txt without touching any system clipboard API.
 */
class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val incoming = intent
        if (incoming == null || incoming.action != Intent.ACTION_SEND) {
            finish()
            return
        }

        val vault = PayloadVault.getInstance(this)
        val sourcePkg = referrer?.host ?: "share_intent"

        lifecycleScope.launch {
            val resultMessage = withContext(Dispatchers.IO) {
                try {
                    val streamUri = readStreamUri(incoming)
                    val status = when {
                        streamUri != null -> {
                            val input = contentResolver.openInputStream(streamUri)
                                ?: return@withContext "Unable to open shared stream"
                            input.use { vault.writeFromInputStream(it, sourcePkg) }
                        }

                        else -> {
                            val sharedText = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)
                                ?: return@withContext "No text payload found in share intent"
                            vault.writeFromCharSequence(sharedText, sourcePkg)
                        }
                    }

                    if (!status.isReady) {
                        "Shared payload was empty"
                    } else {
                        BridgeState.updateVaultStatus(status)
                        BridgeState.updateInjectionProgress(InjectionProgress.Idle)
                        BridgeState.showOverlayToast(status.compactBadge())
                        BridgeState.appendLog(
                            "SHARE",
                            "Buffered ${status.lineCount} lines (${status.formattedSize()}) via ACTION_SEND"
                        )
                        "Vault ready: ${status.compactBadge()} (${status.formattedSize()})"
                    }
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    BridgeState.appendLog("SHARE", "Failed: $msg", isError = true)
                    "Share capture failed: $msg"
                }
            }

            if (resultMessage.startsWith("Vault ready")) {
                Haptics.confirmCapture(this@ShareReceiverActivity)
            } else {
                Haptics.notifyError(this@ShareReceiverActivity)
            }

            Toast.makeText(this@ShareReceiverActivity, resultMessage, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun readStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }
}
