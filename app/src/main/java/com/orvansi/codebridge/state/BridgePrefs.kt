package com.orvansi.codebridge.state

import android.content.Context
import android.content.SharedPreferences
import com.orvansi.codebridge.vault.PayloadVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BridgeSettings(
    val chunkSizeBytes: Int = PayloadVault.DEFAULT_CHUNK_BYTES,
    val chunkDelayMs: Long = PayloadVault.DEFAULT_CHUNK_DELAY_MS,
    val turboModeEnabled: Boolean = false,
    val onlyShowInTermux: Boolean = false,
    val turboOutputFileName: String = "orvansi_payload.txt",
    val overlayX: Int = 24,
    val overlayY: Int = 360
)

class BridgePrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<BridgeSettings> = _settings.asStateFlow()

    private fun load(): BridgeSettings {
        return BridgeSettings(
            chunkSizeBytes = prefs.getInt(KEY_CHUNK_SIZE, PayloadVault.DEFAULT_CHUNK_BYTES)
                .coerceIn(PayloadVault.MIN_CHUNK_BYTES, PayloadVault.MAX_CHUNK_BYTES),
            chunkDelayMs = prefs.getLong(KEY_CHUNK_DELAY, PayloadVault.DEFAULT_CHUNK_DELAY_MS)
                .coerceIn(MIN_DELAY_MS, MAX_DELAY_MS),
            turboModeEnabled = prefs.getBoolean(KEY_TURBO_MODE, false),
            onlyShowInTermux = prefs.getBoolean(KEY_ONLY_TERMUX, false),
            turboOutputFileName = prefs.getString(KEY_TURBO_FILENAME, "orvansi_payload.txt")
                ?.takeIf { it.isNotBlank() } ?: "orvansi_payload.txt",
            overlayX = prefs.getInt(KEY_OVERLAY_X, 24),
            overlayY = prefs.getInt(KEY_OVERLAY_Y, 360)
        )
    }

    fun setChunkSizeBytes(bytes: Int) {
        val clamped = bytes.coerceIn(PayloadVault.MIN_CHUNK_BYTES, PayloadVault.MAX_CHUNK_BYTES)
        prefs.edit().putInt(KEY_CHUNK_SIZE, clamped).apply()
        _settings.value = _settings.value.copy(chunkSizeBytes = clamped)
    }

    fun setChunkDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        prefs.edit().putLong(KEY_CHUNK_DELAY, clamped).apply()
        _settings.value = _settings.value.copy(chunkDelayMs = clamped)
    }

    fun setTurboModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TURBO_MODE, enabled).apply()
        _settings.value = _settings.value.copy(turboModeEnabled = enabled)
    }

    fun setOnlyShowInTermux(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ONLY_TERMUX, enabled).apply()
        _settings.value = _settings.value.copy(onlyShowInTermux = enabled)
    }

    fun setOverlayPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_OVERLAY_X, x).putInt(KEY_OVERLAY_Y, y).apply()
        _settings.value = _settings.value.copy(overlayX = x, overlayY = y)
    }

    companion object {
        private const val PREFS_NAME = "orvansi_bridge_prefs"
        private const val KEY_CHUNK_SIZE = "chunk_size_bytes"
        private const val KEY_CHUNK_DELAY = "chunk_delay_ms"
        private const val KEY_TURBO_MODE = "turbo_mode_enabled"
        private const val KEY_ONLY_TERMUX = "only_show_in_termux"
        private const val KEY_TURBO_FILENAME = "turbo_output_filename"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"

        const val MIN_DELAY_MS = 5L
        const val MAX_DELAY_MS = 60L

        @Volatile
        private var instance: BridgePrefs? = null

        fun getInstance(context: Context): BridgePrefs {
            return instance ?: synchronized(this) {
                instance ?: BridgePrefs(context).also { instance = it }
            }
        }
    }
}
