package com.lensmax.camera.feature.viewfinder

import android.Manifest
import android.net.Uri
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.view.HapticFeedbackConstants
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lensmax.camera.core.camera.CameraCapabilities
import com.lensmax.camera.core.camera.CaptureFormat
import com.lensmax.camera.core.camera.ExposureTelemetry
import com.lensmax.camera.core.camera.Histogram
import com.lensmax.camera.core.camera.ManualSettings
import com.lensmax.camera.core.camera.ZoomInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private val Accent = Color(0xFFFFC94D)
private val HudBg = Color.Black.copy(alpha = 0.45f)

// =====================================================================================  entrada

@Composable
fun CameraScreen(
    onOpenReview: (uri: Uri, enhancedUri: Uri?, startRetouch: Boolean) -> Unit,
    vm: CameraViewModel = viewModel(),
) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    if (granted) Viewfinder(vm, onOpenReview) else PermissionRequest { launcher.launch(Manifest.permission.CAMERA) }
}

// =====================================================================================  visor

@Composable
private fun Viewfinder(
    vm: CameraViewModel,
    onOpenReview: (uri: Uri, enhancedUri: Uri?, startRetouch: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val ui by vm.ui.collectAsStateWithLifecycle()
    val caps by vm.capabilities.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val histogram by vm.histogram.collectAsStateWithLifecycle()
    val manual by vm.manual.collectAsStateWithLifecycle()
    val pending by vm.pendingProcessing.collectAsStateWithLifecycle()
    val zoom by vm.zoom.collectAsStateWithLifecycle()

    // Oferta "Aprimorar" some sozinha depois de alguns segundos
    LaunchedEffect(ui.offerRetouchUri) {
        if (ui.offerRetouchUri != null) { delay(5000); vm.dismissRetouchOffer() }
    }

    // PreviewView em modo PERFORMANCE (SurfaceView): o preview vai direto ao compositor, sem passar pela UI.
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FIT_CENTER // mostra o quadro 4:3 inteiro = o que será capturado
        }
    }

    // (Re)bind quando muda lente ou formato. O owner vem da composição, nunca fica guardado no VM.
    LaunchedEffect(lifecycleOwner, ui.lensFacing, ui.format) {
        vm.bindCamera(lifecycleOwner, previewView.surfaceProvider)
    }
    DisposableEffect(Unit) { onDispose { vm.unbindCamera() } }

    // UI travada em retrato; a rotação física vai só para os metadados da captura.
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                vm.setTargetRotation(
                    when (orientation) {
                        in 45 until 135 -> Surface.ROTATION_270
                        in 135 until 225 -> Surface.ROTATION_180
                        in 225 until 315 -> Surface.ROTATION_90
                        else -> Surface.ROTATION_0
                    }
                )
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }

    // Flash do obturador
    val flash = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        vm.shutterEvents.collect {
            flash.snapTo(0.75f)
            flash.animateTo(0f, tween(durationMillis = 160))
        }
    }

    // Anel de foco
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(1200)
            focusPoint = null
        }
    }

    // Mensagens temporárias
    LaunchedEffect(ui.message) {
        if (ui.message != null) {
            delay(2500)
            vm.consumeMessage()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        // Camada de toque (abaixo do HUD): tap-to-focus/exposure
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    // Pinça = zoom óptico/digital do CameraX
                    detectTransformGestures { _, _, z, _ -> if (z != 1f) vm.zoomBy(z) }
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (vm.onTap(previewView.meteringPointFactory, offset.x, offset.y)) {
                            focusPoint = offset
                        }
                    }
                }
        )

        focusPoint?.let { FocusRing(it) }

        // Flash (não consome toques)
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = flash.value }
                .background(Color.Black)
        )

        TopHud(
            caps = caps,
            telemetry = telemetry,
            histogram = histogram,
            manual = manual,
            format = ui.format,
            aiEnabled = ui.aiEnabled,
            aiAvailable = vm.aiAvailable,
            onToggleAi = vm::toggleAi,
            onToggleFormat = vm::toggleFormat,
            proActive = ui.showProPanel,
            onTogglePro = vm::toggleProPanel,
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding(),
        )

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ui.message?.let {
                Text(
                    it,
                    color = Color.White,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .padding(bottom = 8.dp)
                        .background(HudBg, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }

            if (ui.showProPanel) {
                caps?.let {
                    ProPanel(
                        caps = it,
                        telemetry = telemetry,
                        manual = manual,
                        evIndex = ui.evIndex,
                        vm = vm,
                    )
                }
            }

            ui.offerRetouchUri?.let { offered ->
                Text(
                    "✨  Aprimorar esta foto",
                    color = Color.Black,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Accent)
                        .clickable {
                            vm.dismissRetouchOffer()
                            onOpenReview(offered, ui.lastEnhancedUri, true)
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            ProcessingStatus(pending = pending, inFlight = ui.inFlightCaptures)

            ZoomBar(zoom = zoom, onZoom = vm::setZoom)

            BottomBar(
                lastUri = ui.lastSavedUri,
                onOpenLast = { ui.lastSavedUri?.let { onOpenReview(it, ui.lastEnhancedUri, false) } },
                onShutter = vm::onShutter,
                onToggleLens = vm::toggleLens,
            )
        }
    }
}

// =====================================================================================  HUD

@Composable
private fun TopHud(
    caps: CameraCapabilities?,
    telemetry: ExposureTelemetry,
    histogram: Histogram,
    manual: ManualSettings,
    format: CaptureFormat,
    aiEnabled: Boolean,
    aiAvailable: Boolean,
    onToggleAi: () -> Unit,
    onToggleFormat: () -> Unit,
    proActive: Boolean,
    onTogglePro: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HudChip(
                    text = if (manual.isManualExposure) "M" else if (telemetry.aeLocked) "AE-L" else "A",
                    active = manual.isManualExposure || telemetry.aeLocked,
                )
                HudChip("ISO ${telemetry.iso ?: "—"}")
                HudChip(formatShutter(telemetry.exposureNs))
                HudChip(formatFocus(telemetry.focusDiopters))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                caps?.let { HudChip(it.hardwareLevelLabel) }
                HudChip(
                    text = if (format == CaptureFormat.RAW_DNG) "RAW" else "JPEG 100",
                    active = format == CaptureFormat.RAW_DNG,
                    enabled = caps?.supportsRawCapture == true || format == CaptureFormat.RAW_DNG,
                    onClick = onToggleFormat,
                )
                HudChip(
                    text = if (aiAvailable) (if (aiEnabled) "IA ●" else "IA ○") else "IA —",
                    active = aiEnabled && aiAvailable,
                    enabled = format == CaptureFormat.JPEG,
                    onClick = onToggleAi,
                )
                HudChip("PRO", active = proActive, onClick = onTogglePro)
            }
        }
        HistogramView(histogram)
    }
}

@Composable
private fun HudChip(
    text: String,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val base = Modifier
        .clip(RoundedCornerShape(6.dp))
        .background(HudBg)
    Text(
        text = text,
        color = when {
            !enabled -> Color.White.copy(alpha = 0.35f)
            active -> Accent
            else -> Color.White
        },
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        modifier = (if (onClick != null && enabled) base.clickable(onClick = onClick) else base)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun HistogramView(h: Histogram) {
    Canvas(
        Modifier
            .size(width = 104.dp, height = 44.dp)
            .background(HudBg, RoundedCornerShape(6.dp))
            .padding(4.dp)
    ) {
        val bw = size.width / h.bins.size
        val max = h.max.toFloat()
        for (i in h.bins.indices) {
            val bh = size.height * (h.bins[i] / max)
            drawRect(
                color = if (i == h.bins.lastIndex || i == 0) Accent else Color.White.copy(alpha = 0.85f),
                topLeft = Offset(i * bw, size.height - bh),
                size = Size(bw, bh),
            )
        }
    }
}

@Composable
private fun FocusRing(center: Offset) {
    val ringPx = 72.dp
    Box(
        Modifier
            .offset {
                val r = ringPx.roundToPx() / 2
                IntOffset(center.x.roundToInt() - r, center.y.roundToInt() - r)
            }
            .size(ringPx)
            .border(1.5.dp, Accent, CircleShape)
    )
}

// =====================================================================================  painel PRO

@Composable
private fun ProPanel(
    caps: CameraCapabilities,
    telemetry: ExposureTelemetry,
    manual: ManualSettings,
    evIndex: Int,
    vm: CameraViewModel,
) {
    Column(
        Modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth()
            .background(HudBg, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val isoRange = caps.isoRange
        val expRange = caps.exposureTimeRangeNs

        if (caps.canManualExposure && isoRange != null && expRange != null) {
            // ---- Exposição manual real (Camera2 MANUAL_SENSOR)
            val iso = manual.iso ?: telemetry.iso ?: isoRange.lower
            val expNs = manual.exposureNs ?: telemetry.exposureNs ?: 16_666_666L
            val minNs = maxOf(expRange.lower, 125_000L)          // 1/8000 s
            val maxNs = minOf(expRange.upper, 1_000_000_000L)    // 1 s

            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("ISO ${iso}", Modifier.width(92.dp))
                Slider(
                    value = iso.toFloat(),
                    onValueChange = { vm.setManualExposure(it.roundToInt(), expNs) },
                    valueRange = isoRange.lower.toFloat()..isoRange.upper.toFloat(),
                    colors = sliderColors(),
                    modifier = Modifier.weight(1f),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label(formatShutter(expNs), Modifier.width(92.dp))
                Slider(
                    value = logT(expNs, minNs, maxNs),
                    onValueChange = { vm.setManualExposure(iso, fromLogT(it, minNs, maxNs)) },
                    colors = sliderColors(),
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HudChip("AUTO", active = !manual.isManualExposure, onClick = vm::setAutoExposure)
                HudChip(
                    "AE-LOCK",
                    active = manual.aeLock,
                    enabled = !manual.isManualExposure,
                    onClick = { vm.setAeLock(!manual.aeLock) },
                )
            }
        } else {
            // ---- Fallback suave: compensação de exposição (funciona em qualquer nível de hardware)
            val r = caps.exposureCompensationRange
            if (r.upper > r.lower) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label(String.format(Locale.US, "EV %+.1f", evIndex * caps.exposureCompensationStep), Modifier.width(92.dp))
                    Slider(
                        value = evIndex.toFloat(),
                        onValueChange = { vm.setEv(it.roundToInt()) },
                        valueRange = r.lower.toFloat()..r.upper.toFloat(),
                        steps = (r.upper - r.lower - 1).coerceAtLeast(0),
                        colors = sliderColors(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Label("Exposição manual indisponível (${caps.hardwareLevelLabel})", Modifier)
        }

        if (caps.canManualFocus) {
            val d = manual.focusDiopters ?: telemetry.focusDiopters ?: 0f
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label(if (manual.focusDiopters == null) "AF" else formatFocus(d), Modifier.width(92.dp))
                Slider(
                    value = d.coerceIn(0f, caps.minFocusDistance),
                    onValueChange = { vm.setFocusDistance(it) },
                    valueRange = 0f..caps.minFocusDistance,
                    colors = sliderColors(),
                    modifier = Modifier.weight(1f),
                )
                HudChip("AF", active = manual.focusDiopters == null, onClick = { vm.setFocusDistance(null) })
            }
        }

        if (caps.canManualWhiteBalance) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WB_PRESETS.filter { it.second == null || it.second in caps.awbModes }.forEach { (label, mode) ->
                    HudChip(label, active = manual.awbMode == mode, onClick = { vm.setWhiteBalance(mode) })
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

private val WB_PRESETS: List<Pair<String, Int?>> = listOf(
    "AWB" to null,
    "☀" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
    "☁" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
    "💡" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
    "FL" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
)

@Composable
private fun Label(text: String, modifier: Modifier) {
    Text(text, color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = modifier)
}

@Composable
private fun sliderColors() = SliderDefaults.colors(
    thumbColor = Accent,
    activeTrackColor = Accent,
    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
)

// =====================================================================================  barra inferior

@Composable
private fun ProcessingStatus(pending: Int, inFlight: Int) {
    Box(Modifier.height(28.dp), contentAlignment = Alignment.Center) {
        if (pending > 0 || inFlight > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = Accent,
                )
                Text(
                    "  processando ${pending + inFlight}",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun ZoomBar(zoom: ZoomInfo, onZoom: (Float) -> Unit) {
    if (zoom.max <= zoom.min + 0.01f) return
    val presets = buildList {
        if (zoom.min < 0.95f) add(zoom.min)
        add(1f)
        for (p in floatArrayOf(2f, 5f, 10f)) if (p <= zoom.max + 0.01f) add(p)
    }
    val matched = presets.any { kotlin.math.abs(it - zoom.ratio) < 0.05f }
    Row(
        Modifier
            .padding(bottom = 4.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(HudBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        presets.forEach { p ->
            val active = kotlin.math.abs(p - zoom.ratio) < 0.05f
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (active) Color.White.copy(alpha = 0.18f) else Color.Transparent)
                    .clickable { onZoom(p) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatZoom(p),
                    color = if (active) Accent else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (!matched) {
            Text(
                formatZoom(zoom.ratio) + "×",
                color = Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}

private fun formatZoom(r: Float): String =
    if (r < 1f || r % 1f > 0.05f) String.format(Locale.US, "%.1f", r) else r.roundToInt().toString()

@Composable
private fun BottomBar(
    lastUri: Uri?,
    onOpenLast: () -> Unit,
    onShutter: () -> Unit,
    onToggleLens: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 24.dp, top = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LastPhotoThumb(lastUri, onOpenLast)
        ShutterButton(onShutter)
        RoundTextButton("⟲", onClick = onToggleLens)
    }
}

/** Miniatura da última foto (MediaStore gera a thumbnail; nada de decodificar a foto inteira). */
@Composable
private fun LastPhotoThumb(uri: Uri?, onClick: () -> Unit) {
    val context = LocalContext.current
    val thumb by produceState<android.graphics.Bitmap?>(null, uri) {
        value = uri?.let {
            withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.loadThumbnail(it, android.util.Size(160, 160), null)
                }.getOrNull()
            }
        }
    }
    Box(
        Modifier
            .size(52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(HudBg)
            .border(1.5.dp, Color.White.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
            .clickable(enabled = uri != null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        thumb?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "Última foto",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun ShutterButton(onClick: () -> Unit) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.88f else 1f, tween(80), label = "shutter")

    Box(
        Modifier
            .size(78.dp)
            .scale(scale)
            .border(4.dp, Color.White, CircleShape)
            .padding(7.dp)
            .clip(CircleShape)
            .background(Color.White)
            .clickable(interactionSource = interaction, indication = null) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick() // retorna imediatamente; captura e IA seguem em background
            }
    )
}

@Composable
private fun RoundTextButton(text: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(HudBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (active) Accent else Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

// =====================================================================================  permissão

@Composable
private fun PermissionRequest(onRequest: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("O Lensmax precisa da câmera para funcionar.", color = Color.White, fontSize = 16.sp)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRequest) { Text("Permitir câmera") }
    }
}

// =====================================================================================  formatação

private fun formatShutter(ns: Long?): String = when {
    ns == null || ns <= 0 -> "—"
    ns >= 500_000_000L -> String.format(Locale.US, "%.1fs", ns / 1e9)
    else -> "1/${(1e9 / ns).roundToInt()}"
}

private fun formatFocus(diopters: Float?): String = when {
    diopters == null -> "F —"
    diopters <= 0.01f -> "F ∞"
    else -> String.format(Locale.US, "F %.2fm", 1f / diopters)
}

private fun logT(ns: Long, min: Long, max: Long): Float {
    val v = ns.coerceIn(min, max).toDouble()
    return ((ln(v) - ln(min.toDouble())) / (ln(max.toDouble()) - ln(min.toDouble()))).toFloat()
}

private fun fromLogT(t: Float, min: Long, max: Long): Long {
    val lo = ln(min.toDouble())
    val hi = ln(max.toDouble())
    return exp(lo + t * (hi - lo)).toLong()
}
