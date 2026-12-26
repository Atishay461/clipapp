package com.orvansi.codebridge.inject

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object Haptics {
    fun confirmCapture(context: Context) {
        vibrate(context, durationMs = 18L, amplitude = 90)
    }

    fun confirmInjectAndWipe(context: Context) {
        vibrate(context, durationMs = 30L, amplitude = 160)
    }

    fun notifyError(context: Context) {
        vibrate(context, durationMs = 45L, amplitude = 220)
    }

    @Suppress("DEPRECATION")
    private fun vibrate(context: Context, durationMs: Long, amplitude: Int) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (!vibrator.hasVibrator()) return

            val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255))
            } else {
                null
            }
            if (effect != null) {
                vibrator.vibrate(effect)
            }
        } catch (_: Throwable) {
            // Haptics are strictly best-effort
        }
    }
}
