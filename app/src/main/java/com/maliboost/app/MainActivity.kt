package com.maliboost.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.maliboost.app.lsfg.Lsfg
import com.maliboost.app.overlay.OverlayService
import com.maliboost.app.ui.Card
import com.maliboost.app.ui.GradientButton
import com.maliboost.app.ui.MaliBoostTheme
import com.maliboost.app.ui.Mb
import com.maliboost.app.ui.OutlineButton
import com.maliboost.app.ui.SectionLabel
import com.maliboost.app.ui.Segmented
import com.maliboost.app.ui.Stat
import com.maliboost.app.ui.StepRow
import com.maliboost.app.ui.ToggleRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Settings.init(this)
        setContent { MaliBoostTheme { HomeScreen() } }
    }
}

@Composable
private fun HomeScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by Settings.config.collectAsState()
    val status by Status.state.collectAsState()
    var gpu by remember { mutableStateOf(Gpu.info) }
    var overlayOn by remember { mutableStateOf(OverlayService.instance != null) }
    var notifOn by remember { mutableStateOf(false) }
    var lsfgImported by remember { mutableStateOf(Lsfg.isImported(ctx)) }
    var importing by remember { mutableStateOf(false) }
    var importMsg by remember { mutableStateOf<String?>(null) }
    var vulkan by remember { mutableStateOf<Lsfg.VulkanInfo?>(null) }
    var shellMode by remember { mutableStateOf(Shell.mode) }
    var lastError by remember { mutableStateOf(CrashLog.read()) }
    var shellMsg by remember { mutableStateOf<String?>(null) }

    // Refresh permission state whenever we come back to the app.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                overlayOn = OverlayService.instance != null
                notifOn = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                lsfgImported = Lsfg.isImported(ctx)
                lastError = CrashLog.read()
                if (shellMode == Shell.Mode.NONE && Shell.shizukuGranted())
                    shellMode = withContext(Dispatchers.IO) { Shell.detect(false) }
                delay(1000)
            }
        }
    }
    LaunchedEffect(Unit) {
        gpu = withContext(Dispatchers.Default) { Gpu.ensure() }
        vulkan = withContext(Dispatchers.Default) { Lsfg.vulkan }
    }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notifOn = it }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == android.app.Activity.RESULT_OK && data != null) {
            ctx.startForegroundService(
                Intent(ctx, CaptureService::class.java)
                    .setAction(CaptureService.ACTION_START)
                    .putExtra(CaptureService.EXTRA_CODE, r.resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, data)
            )
        }
    }
    val dllPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        importMsg = null
        scope.launch {
            val err = Lsfg.import(ctx, uri)
            importing = false
            lsfgImported = Lsfg.isImported(ctx)
            importMsg = err ?: "Lossless Scaling shaders imported. The DLL copy was deleted."
        }
    }

    fun startCapture() {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice()))
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Mb.Bg)
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // ---------------------------------------------------------------- hero
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF221A4D), Color(0xFF0E2A3A))))
                .padding(20.dp)
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painterResource(R.drawable.ic_app_badge), contentDescription = null,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(15.dp)),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("MaliBoost", color = Mb.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        Text("Frame generation for Mali GPUs", color = Mb.Muted, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(16.dp))
                val g = gpu
                Text(
                    when {
                        g == null -> "Detecting GPU…"
                        g.isMali -> "${g.renderer.substringBefore(" ")} ${g.model} · ${g.architecture}"
                        else -> g.renderer
                    },
                    color = Mb.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    when {
                        g == null -> ""
                        g.isMali -> "Auto preset: ${g.autoPreset().label}"
                        else -> "Not a Mali GPU — works, but presets are tuned for Mali"
                    },
                    color = Mb.Accent, fontSize = 12.sp,
                )
            }
        }

        // ---------------------------------------------------------------- last error
        lastError?.let { err ->
            Card {
                Text("Something went wrong last time", color = Mb.Warn, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Screenshot or copy this and send it over. It shows exactly what failed.",
                    color = Mb.Muted, fontSize = 12.sp,
                )
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        err.take(1800), color = Mb.Text, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                        lineHeight = 13.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Mb.Surface2)
                            .padding(10.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row {
                    OutlineButton("Copy") {
                        ctx.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("MaliBoost error", err))
                    }
                    Spacer(Modifier.width(10.dp))
                    OutlineButton("Dismiss") { CrashLog.clear(); lastError = null }
                }
            }
        }

        // ---------------------------------------------------------------- run card
        Card {
            if (status.running) {
                Row(Modifier.fillMaxWidth()) {
                    Stat("%.0f".format(status.srcFps), "GAME FPS", Modifier.weight(1f))
                    Stat("→", "", Modifier.width(30.dp))
                    Stat("%.0f".format(status.outFps), "OUTPUT FPS", Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "${status.backend.label} · ${"%.0f".format(status.displayHz)} Hz screen · capture ${status.capture} · ${"%.1f".format(status.workMs)} ms",
                    color = Mb.Muted, fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Spacer(Modifier.height(14.dp))
                OutlineButton("Stop frame generation", Modifier.fillMaxWidth()) {
                    ctx.startService(Intent(ctx, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                }
            } else {
                Text("Ready to boost", color = Mb.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Tap start, choose \"A single app\" and pick your game. Settings live in the ⚡ bubble in-game.",
                    color = Mb.Muted, fontSize = 13.sp,
                )
                Spacer(Modifier.height(14.dp))
                GradientButton("Start", Modifier.fillMaxWidth(), enabled = overlayOn) { startCapture() }
                if (!overlayOn) Text(
                    "Finish setup below first.", color = Mb.Warn, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).align(Alignment.CenterHorizontally),
                )
            }
        }

        // ---------------------------------------------------------------- setup
        if (!overlayOn || !notifOn) Card {
            Text("Setup", color = Mb.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            StepRow(overlayOn, "Game overlay", "Accessibility → MaliBoost overlay", "Enable") {
                ctx.startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            if (!overlayOn) Text(
                "Greyed out? Open App info → ⋮ → Allow restricted settings, then try again.",
                color = Mb.Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 22.dp),
            )
            StepRow(notifOn, "Notifications", "Shows the Stop control while running", "Allow") {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // ---------------------------------------------------------------- settings
        Card {
            Text("Frame generation", color = Mb.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            ToggleRow("Enabled", "Turn off to see the game directly", config.enabled) { on ->
                Settings.update(ctx) { it.copy(enabled = on) }
            }
            SectionLabel("Multiplier")
            val mults = listOf(2, 3, 4, 0)
            Segmented(listOf("2×", "3×", "4×", "Max"), mults.indexOf(config.multiplier).coerceAtLeast(0), { i ->
                Settings.update(ctx) { it.copy(multiplier = mults[i]) }
            })
            SectionLabel("Quality")
            val presets = listOf<Preset?>(null) + Preset.entries
            Segmented(listOf("Auto", "Perf", "Bal", "High", "Ultra"), presets.indexOf(config.preset), { i ->
                Settings.update(ctx) { it.copy(preset = presets[i]) }
            })
            Text(
                config.effectivePreset().let { "${it.label}: ${(it.captureScale * 100).toInt()}% capture resolution" },
                color = Mb.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
            )
            SectionLabel("Latency")
            Segmented(Latency.entries.map { it.label }, config.latency.ordinal, { i ->
                Settings.update(ctx) { it.copy(latency = Latency.entries[i]) }
            })
            Spacer(Modifier.height(6.dp))
            ToggleRow("FPS counter", null, config.showFps) { on -> Settings.update(ctx) { it.copy(showFps = on) } }
            ToggleRow("In-game ⚡ menu bubble", "Tap it while playing to tweak settings", config.showBubble) { on ->
                Settings.update(ctx) { it.copy(showBubble = on) }
            }
        }

        // ---------------------------------------------------------------- engine
        Card {
            Text("Engine", color = Mb.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            val lsfgReady = Lsfg.available && lsfgImported
            Segmented(
                listOf("MaliBoost", "Lossless Scaling"), config.backend.ordinal,
                { i -> Settings.update(ctx) { it.copy(backend = Backend.entries[i]) } },
                enabled = listOf(true, lsfgReady),
            )
            Spacer(Modifier.height(12.dp))
            Text("Lossless.dll (optional)", color = Mb.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                if (!Lsfg.available) "This build doesn't include the Lossless Scaling engine."
                else "Use LSFG from your own copy of Lossless Scaling (Steam). Copy Lossless.dll to your phone and import it. " +
                    "Only the converted shaders are kept, and nothing is uploaded.",
                color = Mb.Muted, fontSize = 12.sp,
            )
            vulkan?.let { v ->
                Text(
                    "Vulkan: ${v.device} · AHB ${if (v.ahb) "✓" else "✗"} · robustness2 ${if (v.robustness2) "✓" else "fallback"}",
                    color = Mb.Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (Lsfg.available) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (importing) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Mb.Accent)
                        Spacer(Modifier.width(10.dp))
                        Text("Converting shaders…", color = Mb.Muted, fontSize = 13.sp)
                    } else {
                        OutlineButton(if (lsfgImported) "Re-import DLL" else "Import Lossless.dll") {
                            dllPicker.launch(arrayOf("*/*"))
                        }
                        if (lsfgImported) {
                            Spacer(Modifier.width(10.dp))
                            OutlineButton("Remove") {
                                Lsfg.remove(ctx)
                                lsfgImported = false
                                if (config.backend == Backend.LSFG) Settings.update(ctx) { it.copy(backend = Backend.MALIBOOST) }
                            }
                        }
                    }
                }
                importMsg?.let { Text(it, color = Mb.Accent, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
                if (config.backend == Backend.LSFG) {
                    SectionLabel("Flow scale")
                    val scales = listOf(0.25f, 0.5f, 0.75f, 1f)
                    Segmented(listOf("25%", "50%", "75%", "100%"), scales.indexOf(config.flowScale).coerceAtLeast(0), { i ->
                        Settings.update(ctx) { it.copy(flowScale = scales[i]) }
                    })
                    ToggleRow("Performance mode", "Lighter LSFG model, better for mid-range Mali", config.lsfgPerformance) { on ->
                        Settings.update(ctx) { it.copy(lsfgPerformance = on) }
                    }
                }
            }
        }

        // ---------------------------------------------------------------- boosts
        Card {
            Text("System boosts", color = Mb.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(
                "Uses Shizuku (no root needed) or root. These stop Android from limiting frame gen. " +
                    "They can't remove a cap that's built into a game. Everything is restored when you stop.",
                color = Mb.Muted, fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (shellMode == Shell.Mode.NONE) {
                Row {
                    OutlineButton("Use Shizuku") {
                        if (!Shell.shizukuRunning()) {
                            shellMsg = "Start Shizuku first (Shizuku app → Start), then tap again."
                            ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                ?.let { ctx.startActivity(it) }
                                ?: run { shellMsg = "Shizuku isn't installed. Get it from GitHub or Google Play." }
                        } else if (!Shell.shizukuGranted()) {
                            Shell.requestShizuku()
                        } else scope.launch { shellMode = withContext(Dispatchers.IO) { Shell.detect(false) } }
                    }
                    Spacer(Modifier.width(10.dp))
                    OutlineButton("Use root") {
                        scope.launch {
                            shellMode = withContext(Dispatchers.IO) { Shell.detect(true) }
                            if (shellMode == Shell.Mode.NONE) shellMsg = "Root not available on this phone."
                        }
                    }
                }
                shellMsg?.let { Text(it, color = Mb.Warn, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
            } else {
                Text("Connected via ${shellMode.label} ✓", color = Mb.Good, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                ToggleRow("Lock max refresh rate", "Keep the screen at ${RootBoost.maxRefresh(ctx)} Hz", config.rootMaxRefresh) { on ->
                    Settings.update(ctx) { it.copy(rootMaxRefresh = on) }
                }
                ToggleRow("Remove Android FPS throttling", "Clears Game Mode FPS limits and requests performance mode for the game", config.gameUnthrottle) { on ->
                    Settings.update(ctx) { it.copy(gameUnthrottle = on) }
                }
                if (Shell.canTuneGpu) ToggleRow("GPU max clock", "Pins the Mali GPU at its top frequency. Runs warmer.", config.rootGpuBoost) { on ->
                    Settings.update(ctx) { it.copy(rootGpuBoost = on) }
                } else Text("GPU max clock needs root, or Shizuku started with root.", color = Mb.Muted, fontSize = 11.sp)
            }
        }

        // ---------------------------------------------------------------- tips
        Card {
            Text("Tips for the best result", color = Mb.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            listOf(
                "Cap the game at a steady 30–60 fps. Frame gen needs GPU headroom.",
                "Pick \"A single app\" in the capture prompt, never the entire screen.",
                "Frame gen adds roughly one game frame of input lag. Use Low latency for shooters.",
                "If game fps drops, try a lower Quality preset.",
            ).forEach { Text("•  $it", color = Mb.Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp)) }
        }

        Text(
            "MaliBoost ${BuildConfig.VERSION_NAME} · github.com/RJ22256/MaliBoost",
            color = Mb.Muted, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp),
        )
    }
}
