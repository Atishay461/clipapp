package com.orvansi.codebridge

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.orvansi.codebridge.capture.GeminiCodeCaptureService
import com.orvansi.codebridge.ime.OrvansiBridgeIme
import com.orvansi.codebridge.inject.Haptics
import com.orvansi.codebridge.state.BridgeLogEntry
import com.orvansi.codebridge.state.BridgePrefs
import com.orvansi.codebridge.state.BridgeSettings
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.termux.TermuxEnvironmentStatus
import com.orvansi.codebridge.termux.TermuxTurboBridge
import com.orvansi.codebridge.ui.theme.BridgeColors
import com.orvansi.codebridge.ui.theme.OrvansiBridgeTheme
import com.orvansi.codebridge.vault.PayloadVault
import com.orvansi.codebridge.vault.VaultStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OrvansiBridgeTheme {
                BridgeDashboardScreen()
            }
        }
    }
}

private data class SystemDiagnostics(
    val accessibilityEnabled: Boolean = false,
    val imeEnabled: Boolean = false,
    val imeSelected: Boolean = false,
    val termux: TermuxEnvironmentStatus = TermuxEnvironmentStatus(false, false, "Checking…")
)

@Composable
private fun BridgeDashboardScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val vault = remember { PayloadVault.getInstance(context) }
    val prefs = remember { BridgePrefs.getInstance(context) }

    val vaultStatus by BridgeState.vaultStatus.collectAsStateWithLifecycle()
    val settings by prefs.settings.collectAsStateWithLifecycle()
    val injectionProgress by BridgeState.injectionProgress.collectAsStateWithLifecycle()
    val logs by BridgeState.logs.collectAsStateWithLifecycle()
    val a11yLive by BridgeState.accessibilityConnected.collectAsStateWithLifecycle()

    var diagnostics by remember { mutableStateOf(readSystemDiagnostics(context)) }

    fun refreshAll() {
        diagnostics = readSystemDiagnostics(context)
        scope.launch(Dispatchers.IO) {
            val status = vault.inspectDiskStatus()
            BridgeState.updateVaultStatus(status)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = BridgeColors.Void
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DashboardHeader(onRefresh = { refreshAll() })

            VaultStatusCard(
                vaultStatus = vaultStatus,
                vaultPathLabel = vault.relativePathLabel(),
                progress = injectionProgress,
                onWipeNow = {
                    scope.launch(Dispatchers.IO) {
                        val wiped = vault.wipe()
                        withContext(Dispatchers.Main.immediate) {
                            BridgeState.updateVaultStatus(wiped)
                            BridgeState.updateInjectionProgress(InjectionProgress.Idle)
                            BridgeState.showOverlayToast("Wiped")
                            BridgeState.appendLog("VAULT", "Manual wipe completed")
                            Haptics.confirmInjectAndWipe(context)
                        }
                    }
                }
            )

            SystemReadinessCard(
                diagnostics = diagnostics.copy(
                    accessibilityEnabled = diagnostics.accessibilityEnabled || a11yLive
                ),
                onOpenAccessibility = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                onOpenImeSettings = {
                    context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                },
                onPickIme = {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showInputMethodPicker()
                },
                onOpenAppInfo = {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                    context.startActivity(intent)
                },
                onOpenTermux = {
                    val launch = context.packageManager.getLaunchIntentForPackage(BridgeState.TERMUX_PACKAGE)
                    if (launch != null) {
                        context.startActivity(launch)
                    } else {
                        BridgeState.appendLog("TERMUX", "Termux not installed", isError = true)
                    }
                }
            )

            InjectionTuningCard(
                settings = settings,
                onToggleTurbo = { prefs.setTurboModeEnabled(it) },
                onToggleOnlyTermux = { prefs.setOnlyShowInTermux(it) },
                onChunkSizeChange = { prefs.setChunkSizeBytes(it) },
                onDelayChange = { prefs.setChunkDelayMs(it) }
            )

            ActivityLogCard(logs = logs)

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DashboardHeader(onRefresh: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "ORVANSI BRIDGE",
                    color = BridgeColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.2.sp
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(BridgeColors.EmeraldBg)
                        .border(1.dp, BridgeColors.Emerald.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "0-IPC",
                        color = BridgeColors.Emerald,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(
                text = "Gemini → filesDir → Termux · zero system buffer",
                color = BridgeColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        IconButton(onClick = onRefresh) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = "Refresh status",
                tint = BridgeColors.TextSecondary
            )
        }
    }
}

@Composable
private fun VaultStatusCard(
    vaultStatus: VaultStatus,
    vaultPathLabel: String,
    progress: InjectionProgress,
    onWipeNow: () -> Unit
) {
    val accent = if (vaultStatus.isReady) BridgeColors.Emerald else BridgeColors.BorderStrong
    IndustrialCard(borderColor = if (vaultStatus.isReady) BridgeColors.Emerald.copy(alpha = 0.45f) else BridgeColors.Border) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "PRIVATE VAULT",
                    color = BridgeColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.sp
                )
            }
            Text(
                text = if (vaultStatus.isReady) "ARMED" else "EMPTY",
                color = if (vaultStatus.isReady) BridgeColors.Emerald else BridgeColors.TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (vaultStatus.isReady) {
            Text(
                text = "Buffered: ${vaultStatus.lineCount} lines (${vaultStatus.formattedSize()})",
                color = BridgeColors.TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            val timeLabel = remember(vaultStatus.capturedAtEpochMs) {
                SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(vaultStatus.capturedAtEpochMs))
            }
            val srcLabel = vaultStatus.sourcePackage.ifBlank { "internal" }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Source: $srcLabel · $timeLabel",
                color = BridgeColors.TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            Text(
                text = "Empty",
                color = BridgeColors.TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Tap Copy inside Gemini or Share text to stage code",
                color = BridgeColors.TextMuted,
                fontSize = 11.sp
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = vaultPathLabel,
            color = BridgeColors.TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )

        when (progress) {
            is InjectionProgress.Streaming -> {
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { progress.percent / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = BridgeColors.Amber,
                    trackColor = BridgeColors.Border
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Streaming ${progress.percent}% · chunk #${progress.chunksSent} (${progress.bytesSent}/${progress.totalBytes} B)",
                    color = BridgeColors.Amber,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            is InjectionProgress.TurboDispatched -> {
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = BridgeColors.Amber,
                    trackColor = BridgeColors.Border
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Turbo dispatched → ${progress.targetPath}",
                    color = BridgeColors.Amber,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            is InjectionProgress.Completed -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "✓ ${progress.message}",
                    color = BridgeColors.Emerald,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            is InjectionProgress.Error -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "! ${progress.message}",
                    color = BridgeColors.Red,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            InjectionProgress.Idle -> Unit
        }

        Spacer(modifier = Modifier.height(12.dp))
        OutlinedButton(
            onClick = onWipeNow,
            enabled = vaultStatus.isReady,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(
                1.dp,
                if (vaultStatus.isReady) BridgeColors.Red else BridgeColors.Border
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = BridgeColors.Red,
                disabledContentColor = BridgeColors.TextMuted
            ),
            contentPadding = PaddingValues(vertical = 10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.DeleteForever,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "WIPE NOW",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun SystemReadinessCard(
    diagnostics: SystemDiagnostics,
    onOpenAccessibility: () -> Unit,
    onOpenImeSettings: () -> Unit,
    onPickIme: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenTermux: () -> Unit
) {
    IndustrialCard {
        SectionTitle(icon = Icons.Rounded.Security, label = "SYSTEM READINESS")
        Spacer(modifier = Modifier.height(10.dp))

        StatusRow(
            title = "Accessibility Service",
            subtitle = if (diagnostics.accessibilityEnabled) "Active · listening for Copy taps" else "Off · required for capture & floating PASTE",
            isOk = diagnostics.accessibilityEnabled,
            actionLabel = if (diagnostics.accessibilityEnabled) "MANAGE" else "ENABLE",
            onAction = onOpenAccessibility
        )

        RowDivider()

        val imeOk = diagnostics.imeEnabled
        val imeStatusText = when {
            diagnostics.imeSelected -> "Selected · ready for Termux cursor stream"
            diagnostics.imeEnabled -> "Enabled · tap PICK inside Termux"
            else -> "Disabled · needed for chunked Termux streaming"
        }
        StatusRow(
            title = "Orvansi Bridge IME",
            subtitle = imeStatusText,
            isOk = imeOk,
            isWarning = diagnostics.imeEnabled && !diagnostics.imeSelected,
            actionLabel = if (diagnostics.imeEnabled) "PICK" else "ENABLE",
            onAction = if (diagnostics.imeEnabled) onPickIme else onOpenImeSettings
        )
        if (diagnostics.imeEnabled && !diagnostics.imeSelected) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.End
            ) {
                OutlinedButton(
                    onClick = onOpenImeSettings,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, BridgeColors.Border),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Icon(Icons.Rounded.Keyboard, contentDescription = null, modifier = Modifier.size(13.dp), tint = BridgeColors.TextSecondary)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("IME SETTINGS", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = BridgeColors.TextSecondary)
                }
            }
        }

        RowDivider()

        val termuxReady = diagnostics.termux.isTermuxInstalled && diagnostics.termux.hasRunCommandPermission
        StatusRow(
            title = "Termux RUN_COMMAND",
            subtitle = diagnostics.termux.notes,
            isOk = termuxReady,
            isWarning = diagnostics.termux.isTermuxInstalled && !diagnostics.termux.hasRunCommandPermission,
            actionLabel = if (termuxReady) "TERMUX" else "PERMS",
            onAction = if (termuxReady) onOpenTermux else onOpenAppInfo
        )

        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(BridgeColors.Void)
                .border(1.dp, BridgeColors.Border, RoundedCornerShape(6.dp))
                .padding(8.dp)
        ) {
            Text(
                text = "Turbo setup in Termux:\necho \"allow-external-apps=true\" >> ~/.termux/termux.properties && termux-reload-settings",
                color = BridgeColors.TextSecondary,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun InjectionTuningCard(
    settings: BridgeSettings,
    onToggleTurbo: (Boolean) -> Unit,
    onToggleOnlyTermux: (Boolean) -> Unit,
    onChunkSizeChange: (Int) -> Unit,
    onDelayChange: (Long) -> Unit
) {
    IndustrialCard {
        SectionTitle(icon = Icons.Rounded.Tune, label = "INJECTION ENGINE")
        Spacer(modifier = Modifier.height(10.dp))

        ToggleSettingRow(
            icon = Icons.Rounded.Bolt,
            title = "Termux Turbo Mode",
            subtitle = "Instant file inject via RUN_COMMAND → ~/${settings.turboOutputFileName}",
            checked = settings.turboModeEnabled,
            activeColor = BridgeColors.Amber,
            onCheckedChange = onToggleTurbo
        )

        RowDivider()

        ToggleSettingRow(
            icon = Icons.Rounded.Visibility,
            title = "Only show PASTE in Termux",
            subtitle = "Hide floating button outside com.termux",
            checked = settings.onlyShowInTermux,
            activeColor = BridgeColors.Emerald,
            onCheckedChange = onToggleOnlyTermux
        )

        RowDivider()

        val estBytesPerSec = ((settings.chunkSizeBytes.toFloat() / settings.chunkDelayMs.coerceAtLeast(1L)) * 1000f) / 1024f
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Chunk Size",
                color = BridgeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${settings.chunkSizeBytes} bytes",
                color = BridgeColors.Emerald,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = settings.chunkSizeBytes.toFloat(),
            onValueChange = { raw ->
                val snapped = ((raw / 256f).roundToInt() * 256)
                    .coerceIn(PayloadVault.MIN_CHUNK_BYTES, PayloadVault.MAX_CHUNK_BYTES)
                onChunkSizeChange(snapped)
            },
            valueRange = PayloadVault.MIN_CHUNK_BYTES.toFloat()..PayloadVault.MAX_CHUNK_BYTES.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = BridgeColors.Emerald,
                activeTrackColor = BridgeColors.Emerald,
                inactiveTrackColor = BridgeColors.Border
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Adaptive Chunk Delay",
                color = BridgeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "${settings.chunkDelayMs} ms",
                color = BridgeColors.Emerald,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = settings.chunkDelayMs.toFloat(),
            onValueChange = { raw ->
                onDelayChange(raw.roundToInt().toLong().coerceIn(BridgePrefs.MIN_DELAY_MS, BridgePrefs.MAX_DELAY_MS))
            },
            valueRange = BridgePrefs.MIN_DELAY_MS.toFloat()..BridgePrefs.MAX_DELAY_MS.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = BridgeColors.Emerald,
                activeTrackColor = BridgeColors.Emerald,
                inactiveTrackColor = BridgeColors.Border
            )
        )

        Text(
            text = String.format(Locale.US, "Estimated safe PTY stream: ~%.0f KB/s", estBytesPerSec),
            color = BridgeColors.TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun ActivityLogCard(logs: List<BridgeLogEntry>) {
    IndustrialCard {
        SectionTitle(icon = Icons.Rounded.Terminal, label = "DIAGNOSTIC LOG (METADATA ONLY)")
        Spacer(modifier = Modifier.height(8.dp))

        if (logs.isEmpty()) {
            Text(
                text = "No events yet. Payload contents are never logged.",
                color = BridgeColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                logs.take(8).forEach { entry ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = entry.timestampLabel,
                            color = BridgeColors.TextMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "[${entry.tag}]",
                            color = if (entry.isError) BridgeColors.Red else BridgeColors.Emerald,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = entry.message,
                            color = if (entry.isError) BridgeColors.Red.copy(alpha = 0.9f) else BridgeColors.TextSecondary,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IndustrialCard(
    borderColor: Color = BridgeColors.Border,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BridgeColors.Surface)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .padding(14.dp)
    ) {
        content()
    }
}

@Composable
private fun SectionTitle(icon: ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = BridgeColors.TextSecondary,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            color = BridgeColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 1.sp
        )
    }
}

@Composable
private fun StatusRow(
    title: String,
    subtitle: String,
    isOk: Boolean,
    isWarning: Boolean = false,
    actionLabel: String,
    onAction: () -> Unit
) {
    val dotColor = when {
        isWarning -> BridgeColors.Amber
        isOk -> BridgeColors.Emerald
        else -> BridgeColors.Red
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = BridgeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                color = BridgeColors.TextMuted,
                fontSize = 11.sp,
                lineHeight = 14.sp
            )
        }
        Button(
            onClick = onAction,
            shape = RoundedCornerShape(6.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BridgeColors.SurfaceElevated,
                contentColor = BridgeColors.TextPrimary
            ),
            border = BorderStroke(1.dp, BridgeColors.BorderStrong),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.height(30.dp)
        ) {
            Text(
                text = actionLabel,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun ToggleSettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    activeColor: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (checked) activeColor else BridgeColors.TextMuted,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = BridgeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                color = BridgeColors.TextMuted,
                fontSize = 11.sp,
                lineHeight = 14.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = BridgeColors.Void,
                checkedTrackColor = activeColor,
                uncheckedThumbColor = BridgeColors.TextSecondary,
                uncheckedTrackColor = BridgeColors.SurfaceElevated,
                uncheckedBorderColor = BridgeColors.BorderStrong
            )
        )
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 10.dp),
        thickness = 1.dp,
        color = BridgeColors.Border
    )
}

private fun readSystemDiagnostics(context: Context): SystemDiagnostics {
    val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    val targetServiceClass = GeminiCodeCaptureService::class.java.name
    val a11yEnabled = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        ?.any { info ->
            val si = info.resolveInfo?.serviceInfo
            si?.packageName == context.packageName && si?.name == targetServiceClass
        } == true

    return SystemDiagnostics(
        accessibilityEnabled = a11yEnabled,
        imeEnabled = OrvansiBridgeIme.isImeEnabled(context),
        imeSelected = OrvansiBridgeIme.isImeSelected(context),
        termux = TermuxTurboBridge.inspectEnvironment(context)
    )
}
