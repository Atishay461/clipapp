package com.orvansi.codebridge

import android.app.Application
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.vault.PayloadVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OrvansiBridgeApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        val vault = PayloadVault.getInstance(this)
        appScope.launch(Dispatchers.IO) {
            val status = vault.inspectDiskStatus()
            BridgeState.updateVaultStatus(status)
            if (status.isReady) {
                BridgeState.appendLog("VAULT", "Restored ${status.lineCount} lines (${status.formattedSize()}) from disk")
            }
        }
    }
}
