package com.lensmax.camera.feature.viewfinder

import android.Manifest
import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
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
import com.lensmax.camera.ui.theme.Studio
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private val Accent = Studio.Lime
private val HudBg = Studio.Scrim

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
    // Resposta para o app que pediu a foto/vídeo → encerra a tela
    LaunchedEffect(Unit) {
        vm.externalResult.collect { r ->
            (context as? Activity)?.run {
                setResult(if (r.ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, r.data)
                finish()
            }
        }
    }
    val external = ui.external != ExternalRequest.None
    BackHandler(enabled = external || ui.recording) {
        if (external) vm.cancelExternal() else vm.onShutter() // voltar durante gravação = parar
    }

    // Microfone: pedido ao entrar no modo vídeo; sem ele, grava sem som
    var audioGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val audioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { audioGranted = it }
    LaunchedEffect(ui.mode) {
        if (ui.mode == CamMode.VIDEO && !audioGranted) audioLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    LaunchedEffect(lifecycleOwner, ui.lensFacing, ui.format, ui.mode) {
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

        ThirdsGrid(aspect = if (ui.mode == CamMode.VIDEO) 16f / 9f else 4f / 3f)

        if (ui.recording) RecordTimer(ui.recordSeconds, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 84.dp))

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

            ui.offerRetouchUri?.takeIf { !external }?.let { offered ->
                Text(
                    "Aprimorar esta foto  →",
                    color = Studio.Ink,
                    fontSize = 14.sp,
                    fontFamily = Studio.Body,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(24.dp))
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

            ModeRow(
                mode = ui.mode,
                external = ui.external,
                recording = ui.recording,
                onMode = vm::setMode,
                proActive = ui.showProPanel,
                raw = ui.format == CaptureFormat.RAW_DNG,
                rawAvailable = caps?.supportsRawCapture == true,
                onTogglePro = vm::toggleProPanel,
                onToggleRaw = vm::toggleFormat,
            )

            BottomBar(
                lastUri = ui.lastSavedUri,
                external = external,
                onCancelExternal = vm::cancelExternal,
                onOpenLast = {
                    ui.lastSavedUri?.let { uri ->
                        val type = context.contentResolver.getType(uri).orEmpty()
                        if (type.startsWith("video")) {
                            // vídeo abre no player do sistema
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                )
                            }
                        } else onOpenReview(uri, ui.lastEnhancedUri, false)
                    }
                },
                video = ui.mode == CamMode.VIDEO,
                recording = ui.recording,
                onShutter = { vm.onShutter(audioGranted) },
                onToggleLens = vm::toggleLens,
            )
        }

        ui.confirmPreview?.let { bmp ->
            ConfirmPhoto(bmp, ui.delivering, onRetake = vm::retakeExternal, onUse = vm::useExternalPhoto)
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
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Stat("ISO", telemetry.iso?.toString() ?: "—", manual.iso != null)
                Stat("SHUTTER", formatShutter(telemetry.exposureNs), manual.exposureNs != null)
                Stat("FOCO", formatFocus(telemetry.focusDiopters).removePrefix("F "), manual.focusDiopters != null)
            }
            Text(
                listOfNotNull(
                    if (manual.isManualExposure) "MANUAL" else if (telemetry.aeLocked) "AE TRAVADA" else "AUTO",
                    caps?.hardwareLevelLabel,
                    if (format == CaptureFormat.RAW_DNG) "RAW DNG" else "JPEG 100",
                ).joinToString("  ·  "),
                color = Studio.Ash,
                fontSize = 10.sp,
                fontFamily = Studio.Body,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val aiOn = aiEnabled && aiAvailable
            Text(
                "IA",
                color = if (aiOn) Studio.Ink else Studio.Ash,
                fontSize = 12.sp,
                fontFamily = Studio.Body,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (aiOn) Accent else HudBg)
                    .clickable(enabled = aiAvailable && format == CaptureFormat.JPEG, onClick = onToggleAi)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            HistogramView(histogram)
        }
    }
}

@Composable
private fun Stat(label: String, value: String, manual: Boolean) {
    Column {
        Text(label, color = Studio.Ash, fontSize = 10.sp, fontFamily = Studio.Body, fontWeight = FontWeight.Medium, letterSpacing = 0.8.sp)
        Text(
            value,
            color = if (manual) Accent else Color.White,
            fontSize = 22.sp,
            fontFamily = Studio.Display,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Regra dos terços sobre a área 4:3 que será capturada (o preview está em FIT_CENTER). */
@Composable
private fun ThirdsGrid(aspect: Float) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = (w * aspect).coerceAtMost(size.height)
        val top = (size.height - h) / 2f
        val c = Color.White.copy(alpha = 0.28f)
        val sw = 1.dp.toPx()
        for (i in 1..2) {
            drawLine(c, Offset(w * i / 3f, top), Offset(w * i / 3f, top + h), sw)
            drawLine(c, Offset(0f, top + h * i / 3f), Offset(w, top + h * i / 3f), sw)
        }
    }
}

/** Cronômetro de gravação: ponto vermelho + mm:ss. */
@Composable
private fun RecordTimer(seconds: Long, modifier: Modifier) {
    Row(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(HudBg)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(Studio.Danger))
        Text(
            String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60),
            color = Color.White,
            fontSize = 16.sp,
            fontFamily = Studio.Display,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Confirmação para pedido de outro app: "Tirar de novo" ou "Usar foto". */
@Composable
private fun ConfirmPhoto(bmp: android.graphics.Bitmap, delivering: Boolean, onRetake: () -> Unit, onUse: () -> Unit) {
    val image = remember(bmp) { bmp.asImageBitmap() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Image(
            bitmap = image,
            contentDescription = "Foto capturada",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Studio.Paper, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Tirar de novo",
                color = Studio.Ink,
                fontSize = 15.sp,
                fontFamily = Studio.Body,
                modifier = Modifier.clickable(enabled = !delivering, onClick = onRetake).padding(vertical = 12.dp),
            )
            Text(
                if (delivering) "Enviando…" else "Usar foto",
                color = Studio.Ink,
                fontSize = 15.sp,
                fontFamily = Studio.Body,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(Studio.Lime)
                    .clickable(enabled = !delivering, onClick = onUse)
                    .padding(horizontal = 22.dp, vertical = 12.dp),
            )
        }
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
        .clip(RoundedCornerShape(14.dp))
        .background(if (active && enabled) Color.White else HudBg)
    Text(
        text = text,
        color = when {
            !enabled -> Studio.Ash.copy(alpha = 0.6f)
            active -> Studio.Ink
            else -> Color.White
        },
        fontSize = 12.sp,
        fontFamily = Studio.Body,
        fontWeight = FontWeight.SemiBold,
        modifier = (if (onClick != null && enabled) base.clickable(onClick = onClick) else base)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun HistogramView(h: Histogram) {
    Canvas(Modifier.size(width = 96.dp, height = 36.dp)) {
        val bw = size.width / h.bins.size
        val max = h.max.toFloat()
        drawLine(Color.White.copy(alpha = 0.4f), Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        for (i in h.bins.indices) {
            val bh = size.height * (h.bins[i] / max)
            drawRect(
                color = if (i == h.bins.lastIndex || i == 0) Accent else Color.White.copy(alpha = 0.75f),
                topLeft = Offset(i * bw, size.height - bh),
                size = Size(bw * 0.8f, bh),
            )
        }
    }
}

@Composable
private fun FocusRing(center: Offset) {
    val box = 64.dp
    Canvas(
        Modifier
            .offset {
                val r = box.roundToPx() / 2
                IntOffset(center.x.roundToInt() - r, center.y.roundToInt() - r)
            }
            .size(box)
    ) {
        // quadrado fino com cantos em limão
        val sw = 1.dp.toPx()
        drawRect(Color.White, style = Stroke(sw))
        val l = size.width * 0.22f
        val t = 2.5.dp.toPx()
        for ((x, y) in listOf(0f to 0f, size.width to 0f, 0f to size.height, size.width to size.height)) {
            val dx = if (x == 0f) 1f else -1f
            val dy = if (y == 0f) 1f else -1f
            drawLine(Accent, Offset(x, y), Offset(x + dx * l, y), t)
            drawLine(Accent, Offset(x, y), Offset(x, y + dy * l), t)
        }
    }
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
    Text(text, color = Color.White, fontSize = 12.sp, fontFamily = Studio.Body, modifier = modifier)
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
                    "  PROCESSANDO ${pending + inFlight}",
                    color = Studio.Ash,
                    fontSize = 10.sp,
                    fontFamily = Studio.Body,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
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
        Modifier.padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        presets.forEach { p ->
            val active = kotlin.math.abs(p - zoom.ratio) < 0.05f
            Box(
                Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (active) Color.White else HudBg)
                    .clickable { onZoom(p) }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatZoom(p) + if (active) "×" else "",
                    color = if (active) Studio.Ink else Studio.Ash,
                    fontSize = 12.sp,
                    fontFamily = Studio.Body,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (!matched) {
            Text(
                formatZoom(zoom.ratio) + "×",
                color = Accent,
                fontSize = 12.sp,
                fontFamily = Studio.Display,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}

/** Linha de modos: PRO abre os controles manuais; FOTO/VÍDEO trocam a sessão; RAW alterna o formato. */
@Composable
private fun ModeRow(
    mode: CamMode,
    external: ExternalRequest,
    recording: Boolean,
    onMode: (CamMode) -> Unit,
    proActive: Boolean,
    raw: Boolean,
    rawAvailable: Boolean,
    onTogglePro: () -> Unit,
    onToggleRaw: () -> Unit,
) {
    @Composable
    fun Mode(text: String, active: Boolean, enabled: Boolean, onClick: (() -> Unit)?) {
        Text(
            text,
            color = when {
                !enabled -> Studio.Line
                active -> Accent
                else -> Studio.Ash
            },
            fontSize = 12.sp,
            fontFamily = Studio.Body,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 10.dp, vertical = 12.dp),
        )
    }
    val photo = mode == CamMode.PHOTO
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (external) {
            is ExternalRequest.Photo -> Mode("FOTO", true, true, null)
            is ExternalRequest.Video -> Mode("VÍDEO", true, true, null)
            ExternalRequest.None -> {
                Mode("PRO", proActive && photo, photo && !recording, onTogglePro)
                Mode("FOTO", photo && !proActive && !raw, !recording) { onMode(CamMode.PHOTO) }
                Mode("VÍDEO", !photo, !recording || !photo) { onMode(CamMode.VIDEO) }
                Mode("RAW", raw && photo, photo && (rawAvailable || raw), onToggleRaw)
            }
        }
    }
}

private fun formatZoom(r: Float): String =
    if (r < 1f || r % 1f > 0.05f) String.format(Locale.US, "%.1f", r) else r.roundToInt().toString()

@Composable
private fun BottomBar(
    lastUri: Uri?,
    external: Boolean,
    onCancelExternal: () -> Unit,
    onOpenLast: () -> Unit,
    video: Boolean,
    recording: Boolean,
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
        if (external) {
            Text(
                "Cancelar",
                color = Color.White,
                fontSize = 14.sp,
                fontFamily = Studio.Body,
                modifier = Modifier
                    .size(width = 76.dp, height = 50.dp)
                    .clickable(onClick = onCancelExternal)
                    .padding(top = 15.dp),
            )
        } else if (recording) {
            Spacer(Modifier.size(50.dp))
        } else {
            LastPhotoThumb(lastUri, onOpenLast)
        }
        ShutterButton(video = video, recording = recording, onClick = onShutter)
        if (recording) Spacer(Modifier.size(50.dp)) else RoundTextButton("Trocar câmera", onClick = onToggleLens)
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
            .size(50.dp)
            .clip(CircleShape)
            .background(Studio.Line)
            .border(1.dp, Color.White, CircleShape)
            .clickable(enabled = uri != null, onClickLabel = "Abrir última foto", onClick = onClick),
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
private fun ShutterButton(video: Boolean, recording: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.86f else 1f, tween(80), label = "shutter")
    // foto: círculo branco; vídeo: círculo vermelho; gravando: quadrado vermelho menor
    val innerSize by animateFloatAsState(if (recording) 28f else 62f, tween(160), label = "rec-size")
    val corner by animateFloatAsState(if (recording) 6f else 31f, tween(160), label = "rec-corner")

    Box(
        Modifier
            .size(76.dp)
            .border(2.dp, Color.White, CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = when {
                    recording -> "Parar gravação"
                    video -> "Gravar vídeo"
                    else -> "Tirar foto"
                },
            ) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick() // retorna imediatamente; captura e IA seguem em background
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(innerSize.dp)
                .scale(scale)
                .clip(RoundedCornerShape(corner.dp))
                .background(if (video) Studio.Danger else Color.White)
        )
    }
}

@Composable
private fun RoundTextButton(text: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .size(50.dp)
            .clip(CircleShape)
            .border(1.dp, Studio.Line, CircleShape)
            .clickable(onClickLabel = text, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // ícone de "trocar câmera" (duas setas em arco), traço fino
        Canvas(Modifier.size(22.dp)) {
            val sw = 1.6.dp.toPx()
            val c = if (active) Accent else Color.White
            val r = size.minDimension / 2f - sw
            drawArc(c, startAngle = 200f, sweepAngle = 130f, useCenter = false, style = Stroke(sw), topLeft = Offset(sw, sw), size = Size(r * 2, r * 2))
            drawArc(c, startAngle = 20f, sweepAngle = 130f, useCenter = false, style = Stroke(sw), topLeft = Offset(sw, sw), size = Size(r * 2, r * 2))
            val head = 4.dp.toPx()
            val cx = size.width / 2f
            val cy = size.height / 2f
            // pontas de seta no fim de cada arco
            fun arrow(angleDeg: Float, dir: Float) {
                val a = Math.toRadians(angleDeg.toDouble())
                val px = cx + r * kotlin.math.cos(a).toFloat()
                val py = cy + r * kotlin.math.sin(a).toFloat()
                val p = Path().apply {
                    moveTo(px - head, py - head * dir)
                    lineTo(px, py)
                    lineTo(px + head, py - head * dir)
                }
                drawPath(p, c, style = Stroke(sw))
            }
            arrow(330f, 1f)
            arrow(150f, -1f)
        }
    }
}

// =====================================================================================  permissão

@Composable
private fun PermissionRequest(onRequest: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Studio.Paper)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Lensmax", color = Studio.Ink, fontSize = 44.sp, fontFamily = Studio.Display, fontWeight = FontWeight.Bold, letterSpacing = (-1.5).sp)
        Spacer(Modifier.height(12.dp))
        Text("Para fotografar, o app precisa da câmera.", color = Studio.Mute, fontSize = 16.sp, fontFamily = Studio.Body)
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onRequest,
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Studio.Lime, contentColor = Studio.Ink),
            modifier = Modifier.height(52.dp),
        ) { Text("Permitir câmera", fontFamily = Studio.Body, fontWeight = FontWeight.SemiBold) }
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
