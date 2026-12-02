package com.lensmax.camera.feature.preview_review

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import com.lensmax.camera.ui.theme.Studio
import androidx.compose.ui.text.style.TextDecoration
import kotlin.math.min
import kotlin.math.roundToInt

private val Accent = Studio.Lime
private val PanelBg = Studio.Paper

@Composable
fun ReviewScreen(
    uri: Uri,
    enhancedUri: Uri?,
    startRetouch: Boolean,
    onClose: () -> Unit,
    vm: ReviewViewModel = viewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()

    LaunchedEffect(uri, startRetouch) { vm.open(uri, enhancedUri, startRetouch) }
    LaunchedEffect(state.message) {
        if (state.message != null) { delay(2500); vm.consumeMessage() }
    }

    val close = {
        vm.clear()
        onClose()
    }
    BackHandler {
        if (state.retouchMode) vm.cancelRetouch() else close()
    }

    // Transformação de visualização (pinça/arrasto), compartilhada com o mapeamento do toque.
    var userScale by remember { mutableFloatStateOf(1f) }
    var userOffset by remember { mutableStateOf(Offset.Zero) }
    var brushDp by remember { mutableFloatStateOf(22f) }
    var lastMark by remember { mutableStateOf<Offset?>(null) }
    var comparing by remember { mutableStateOf(false) }
    val density = LocalDensity.current

    LaunchedEffect(lastMark) { if (lastMark != null) { delay(500); lastMark = null } }

    val silhouette = state.retouchMode && state.tool == RetouchTool.SILHOUETTE
    val bitmap: Bitmap? = when {
        silhouette && state.engine == SilEngine.GEMINI && comparing -> vm.edit
        silhouette && state.engine == SilEngine.GEMINI -> vm.geminiResult ?: vm.edit
        silhouette && comparing -> vm.previewBase
        silhouette -> vm.previewOut ?: vm.edit
        state.retouchMode && comparing -> vm.original
        state.retouchMode -> vm.edit
        state.showEnhanced -> vm.enhanced
        else -> vm.original
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (bitmap != null) {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val c = Offset(size.width / 2f, size.height / 2f)
                            val newScale = (userScale * zoom).coerceIn(1f, 10f)
                            val k = newScale / userScale
                            userOffset = (userOffset - (centroid - c)) * k + (centroid - c) + pan
                            userScale = newScale
                        }
                    }
                    .pointerInput(state.retouchMode, state.tool) {
                        detectTapGestures(
                            onDoubleTap = { userScale = 1f; userOffset = Offset.Zero },
                            onTap = { p ->
                                if (!state.retouchMode || state.tool != RetouchTool.HEAL) return@detectTapGestures
                                val bmp = vm.edit ?: return@detectTapGestures
                                val m = mapping(size.width.toFloat(), size.height.toFloat(), bmp, userScale, userOffset)
                                val ix = (p.x - m.left) / m.scale
                                val iy = (p.y - m.top) / m.scale
                                if (ix < 0 || iy < 0 || ix >= bmp.width || iy >= bmp.height) return@detectTapGestures
                                val radiusImg = with(density) { brushDp.dp.toPx() } / m.scale
                                vm.healAt(ix, iy, radiusImg)
                                lastMark = p
                            },
                        )
                    }
            ) {
                @Suppress("UNUSED_VARIABLE")
                val v = state.version // lido no draw: cada retoque redesenha
                val m = mapping(size.width, size.height, bitmap, userScale, userOffset)
                drawImage(
                    image = image,
                    dstOffset = IntOffset(m.left.roundToInt(), m.top.roundToInt()),
                    dstSize = IntSize((bitmap.width * m.scale).roundToInt(), (bitmap.height * m.scale).roundToInt()),
                    filterQuality = FilterQuality.Medium,
                )
                lastMark?.let {
                    drawCircle(Accent, radius = brushDp.dp.toPx(), center = it, style = Stroke(2.dp.toPx()))
                }
            }
        }

        if (state.loading || state.preparingRetouch || state.saving || state.applying || state.geminiBusy) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(36.dp), color = Accent)
        }

        // ---------- barra superior
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DarkPill("←  Voltar", onClick = { if (state.retouchMode) vm.cancelRetouch() else close() })
            if (!state.retouchMode && state.enhancedUri != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DarkPill("Original", active = !state.showEnhanced, onClick = { if (state.showEnhanced) vm.toggleEnhanced() })
                    DarkPill("IA", active = state.showEnhanced, onClick = { if (!state.showEnhanced) vm.toggleEnhanced() })
                }
            }
        }

        state.message?.let {
            Text(
                it,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        if (state.showKeyDialog) GeminiKeyDialog(state, vm)

        // ---------- painel inferior
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            if (state.retouchMode) {
                RetouchPanel(
                    state = state,
                    onTool = vm::selectTool,
                    onWeights = vm::setWeights,
                    onFaceOnly = vm::setFaceOnly,
                    onApplySilhouette = vm::applySilhouette,
                    vm = vm,
                    brushDp = brushDp,
                    onBrush = { brushDp = it },
                    undoCount = state.undoCount,
                    saved = state.savedUri != null,
                    onUndo = vm::undo,
                    onCompare = { comparing = it },
                    onCancel = vm::cancelRetouch,
                    onSave = vm::saveRetouch,
                )
            } else if (!state.loading) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Pill("Aprimorar foto", primary = true, onClick = vm::enterRetouch)
                }
            }
        }
    }
}

/** A "caixa" de aprimoramento pós-foto: abas de ferramentas + ações comuns. */
@Composable
private fun RetouchPanel(
    state: ReviewState,
    onTool: (RetouchTool) -> Unit,
    onWeights: (current: Float, target: Float) -> Unit,
    onFaceOnly: (Boolean) -> Unit,
    onApplySilhouette: () -> Unit,
    vm: ReviewViewModel,
    brushDp: Float,
    onBrush: (Float) -> Unit,
    undoCount: Int,
    saved: Boolean,
    onUndo: () -> Unit,
    onCompare: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(PanelBg, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .navigationBarsPadding()
            .padding(start = 22.dp, end = 22.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // abas com sublinhado
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            Tab("Imperfeições", state.tool == RetouchTool.HEAL) { onTool(RetouchTool.HEAL) }
            Tab("Silhueta", state.tool == RetouchTool.SILHOUETTE) { onTool(RetouchTool.SILHOUETTE) }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Studio.Fog))

        when (state.tool) {
            RetouchTool.HEAL -> HealTool(brushDp, onBrush)
            RetouchTool.SILHOUETTE -> {
                Segmented(
                    listOf("IA Gemini", "Local"),
                    selected = if (state.engine == SilEngine.GEMINI) 0 else 1,
                ) { i -> vm.setEngine(if (i == 0) SilEngine.GEMINI else SilEngine.LOCAL) }
                if (state.engine == SilEngine.GEMINI) GeminiTool(state, vm, onWeights, onFaceOnly)
                else SilhouetteTool(state, onWeights, onFaceOnly, onApplySilhouette)
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextAction(if (undoCount > 0) "Desfazer ($undoCount)" else "Desfazer", enabled = undoCount > 0, onClick = onUndo)
            // Segurar = mostra o antes
            Text(
                "Antes",
                color = Studio.Ink,
                fontSize = 14.sp,
                modifier = Modifier
                    .pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            onCompare(true)
                            tryAwaitRelease()
                            onCompare(false)
                        })
                    }
                    .padding(vertical = 12.dp, horizontal = 4.dp),
            )
            TextAction("Cancelar", onClick = onCancel)
            Pill(
                if (saved) "Salvo ✓" else "Salvar cópia",
                active = true,
                enabled = (undoCount > 0 || state.aiApplied) && !saved,
                onClick = onSave,
            )
        }
    }
}

@Composable
private fun Tab(text: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.clickable(onClick = onClick).padding(top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text,
            color = if (selected) Studio.Ink else Studio.Mute,
            fontSize = 19.sp,
            fontFamily = Studio.Display,
            fontWeight = FontWeight.Bold,
        )
        Box(Modifier.width(if (selected) 28.dp else 0.dp).height(2.dp).background(Studio.Ink))
    }
}

/** Controle segmentado contornado (preto quando selecionado). */
@Composable
private fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier
            .border(1.dp, Studio.Ink, RoundedCornerShape(8.dp))
            .padding(2.dp),
    ) {
        options.forEachIndexed { i, label ->
            Text(
                label,
                color = if (i == selected) Studio.Paper else Studio.Ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(if (i == selected) Studio.Ink else Color.Transparent, RoundedCornerShape(6.dp))
                    .clickable { onSelect(i) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun TextAction(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        color = if (enabled) Studio.Ink else Studio.Ash,
        fontSize = 14.sp,
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp),
    )
}

@Composable
private fun HealTool(brushDp: Float, onBrush: (Float) -> Unit) {
    Text(
        "Toque sobre a espinha ou mancha. Dois dedos aproximam; toque duplo volta ao normal.",
        color = Studio.Mute,
        fontSize = 12.sp,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Pincel", color = Studio.Ink, fontSize = 12.sp, modifier = Modifier.width(52.dp))
        Slider(
            value = brushDp,
            onValueChange = onBrush,
            valueRange = 8f..60f,
            colors = SliderDefaults.colors(thumbColor = Studio.Ink, activeTrackColor = Studio.Ink),
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.width(52.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size((brushDp * 0.8f).coerceAtMost(44f).dp)
                    .border(1.5.dp, Studio.Ink, CircleShape)
            )
        }
    }
}

@Composable
private fun SilhouetteTool(
    state: ReviewState,
    onWeights: (current: Float, target: Float) -> Unit,
    onFaceOnly: (Boolean) -> Unit,
    onApply: () -> Unit,
) {
    when (state.silStatus) {
        SilhouetteStatus.IDLE, SilhouetteStatus.ANALYZING -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = Studio.Ink)
                Text("  Analisando corpo e rosto…", color = Studio.Ink, fontSize = 12.sp)
            }
            return
        }
        SilhouetteStatus.NO_PERSON -> {
            Text("Nenhuma pessoa detectada nesta foto.", color = Studio.Ink, fontSize = 12.sp)
            return
        }
        SilhouetteStatus.FAILED -> {
            Text("Não foi possível analisar a foto.", color = Studio.Ink, fontSize = 12.sp)
            return
        }
        SilhouetteStatus.READY -> Unit
    }

    WeightControls(state, onWeights, onFaceOnly)
    val delta = (state.targetKg - state.currentKg).roundToInt()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when {
                delta == 0 -> "Arraste \"Desejado\" para simular"
                delta < 0 -> "Simulando ${delta} kg · aproximado"
                else -> "Simulando +${delta} kg · aproximado"
            },
            color = Studio.Mute,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        Pill("Aplicar", primary = true, enabled = delta != 0 && !state.applying, onClick = onApply)
    }
}

@Composable
private fun WeightControls(
    state: ReviewState,
    onWeights: (current: Float, target: Float) -> Unit,
    onFaceOnly: (Boolean) -> Unit,
) {
    Segmented(
        listOf("Corpo inteiro", "Só rosto"),
        selected = if (state.faceOnly) 1 else 0,
    ) { i ->
        if (i == 0) onFaceOnly(false)
        else if (state.hasFace || state.engine == SilEngine.GEMINI) onFaceOnly(true)
    }

    val cur = state.currentKg
    // números grandes: atual → desejado
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        BigNumber("ATUAL", cur.roundToInt(), Alignment.Start)
        Canvas(Modifier.size(width = 40.dp, height = 20.dp)) {
            val y = size.height / 2
            val sw = 1.6.dp.toPx()
            drawLine(Studio.Ink, Offset(0f, y), Offset(size.width - 2f, y), sw)
            drawLine(Studio.Ink, Offset(size.width - 9.dp.toPx(), y - 7.dp.toPx()), Offset(size.width - 2f, y), sw)
            drawLine(Studio.Ink, Offset(size.width - 9.dp.toPx(), y + 7.dp.toPx()), Offset(size.width - 2f, y), sw)
        }
        BigNumber("DESEJADO", state.targetKg.roundToInt(), Alignment.End)
    }
    val colors = SliderDefaults.colors(
        thumbColor = Studio.Ink,
        activeTrackColor = Studio.Ink,
        inactiveTrackColor = Studio.Fog,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Atual", color = Studio.Mute, fontSize = 12.sp, modifier = Modifier.width(68.dp))
        Slider(
            value = cur,
            onValueChange = { c ->
                val v = c.roundToInt().toFloat()
                // mantém a mesma diferença ao mudar o peso atual
                onWeights(v, v + (state.targetKg - state.currentKg))
            },
            valueRange = 40f..160f,
            colors = colors,
            modifier = Modifier.weight(1f),
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Desejado", color = Studio.Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(68.dp))
        Slider(
            value = state.targetKg,
            onValueChange = { t -> onWeights(cur, t.roundToInt().toFloat()) },
            valueRange = (cur * 0.70f)..(cur * 1.15f),
            colors = colors,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BigNumber(label: String, value: Int, align: Alignment.Horizontal) {
    Column(horizontalAlignment = align) {
        Text(label, color = Studio.Mute, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            Text("$value", color = Studio.Ink, fontSize = 38.sp, fontFamily = Studio.Display, fontWeight = FontWeight.Bold, lineHeight = 40.sp)
            Text(" kg", color = Studio.Ink, fontSize = 14.sp, fontFamily = Studio.Display, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp))
        }
    }
}

/** Silhueta com IA generativa (Gemini / Nano Banana). */
@Composable
private fun GeminiTool(
    state: ReviewState,
    vm: ReviewViewModel,
    onWeights: (current: Float, target: Float) -> Unit,
    onFaceOnly: (Boolean) -> Unit,
) {
    if (!state.geminiConfigured) {
        Text(
            "A IA do Gemini redesenha o corpo de forma realista (gordura, roupa, sombras). " +
                "Precisa de uma chave de API do Google AI Studio com faturamento ativo. A foto é enviada ao Google.",
            color = Studio.Mute,
            fontSize = 12.sp,
        )
        Pill("Conectar Gemini", primary = true, onClick = vm::openKeyDialog)
        return
    }

    if (state.geminiHasResult) {
        Text(
            "Resultado da IA. Segure \"Antes\" para comparar.",
            color = Studio.Mute,
            fontSize = 12.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Aceitar", primary = true, onClick = vm::acceptGemini)
            Pill("Gerar de novo", onClick = vm::generateWithGemini)
            Pill("Descartar", onClick = vm::discardGemini)
        }
        return
    }

    WeightControls(state, onWeights, onFaceOnly)
    val delta = (state.targetKg - state.currentKg).roundToInt()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.geminiBusy) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = Studio.Ink)
            Text("Gerando… (30–90 s)", color = Studio.Ink, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Pill("Parar", onClick = vm::cancelGemini)
        } else {
            Text(
                when {
                    delta == 0 -> "Arraste \"Desejado\""
                    delta < 0 -> "${delta} kg"
                    else -> "+${delta} kg"
                } + " · ${state.geminiModel ?: ""}",
                color = Studio.Mute,
                fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Pill("Gerar com IA", primary = true, enabled = delta != 0, onClick = vm::generateWithGemini)
        }
    }
    Text(
        "Trocar chave/modelo",
        color = Studio.Ink,
        textDecoration = TextDecoration.Underline,
        fontSize = 11.sp,
        modifier = Modifier.clickable(onClick = vm::openKeyDialog),
    )
}

@Composable
private fun GeminiKeyDialog(state: ReviewState, vm: ReviewViewModel) {
    var key by remember { mutableStateOf("") }
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = { if (!state.keyTesting) vm.closeKeyDialog() },
        title = { Text("Conectar Gemini") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "1. Crie uma chave em aistudio.google.com/apikey\n" +
                        "2. Ative o faturamento no AI Studio (edição de imagem não tem cota grátis; " +
                        "o Google AI Pro dá US$ 10/mês em créditos)\n" +
                        "3. Cole a chave aqui.",
                    fontSize = 13.sp,
                )
                Text(
                    "Abrir AI Studio",
                    color = Studio.Ink,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable { uri.openUri("https://aistudio.google.com/apikey") },
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("Chave de API") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    enabled = !state.keyTesting,
                )
                state.keyError?.let { Text(it, color = Studio.Danger, fontSize = 12.sp) }
                if (state.geminiModels.size > 1) {
                    Text("Modelo:", fontSize = 12.sp)
                    state.geminiModels.take(6).forEach { m ->
                        Text(
                            (if (m == state.geminiModel) "● " else "○ ") + m,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable { vm.selectGeminiModel(m) },
                        )
                    }
                }
                Text(
                    "A chave fica cifrada só neste celular. Ao usar a IA, a foto é enviada ao Google para processamento.",
                    fontSize = 11.sp,
                    color = Studio.Mute,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.saveGeminiKey(key) }, enabled = !state.keyTesting && key.isNotBlank()) {
                Text(if (state.keyTesting) "Testando…" else "Testar e salvar")
            }
        },
        dismissButton = {
            Row {
                if (state.geminiConfigured) TextButton(onClick = vm::removeGeminiKey, enabled = !state.keyTesting) { Text("Remover chave") }
                TextButton(onClick = vm::closeKeyDialog, enabled = !state.keyTesting) {
                    Text(if (state.geminiConfigured) "Fechar" else "Cancelar")
                }
            }
        },
    )
}

/** Botão em pílula do painel claro. primary = limão (ação principal); active = preto. */
@Composable
private fun Pill(
    text: String,
    active: Boolean = false,
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> Studio.Fog
        primary -> Studio.Lime
        active -> Studio.Ink
        else -> Studio.Fog
    }
    val fg = when {
        !enabled -> Studio.Mute
        primary -> Studio.Ink
        active -> Studio.Paper
        else -> Studio.Ink
    }
    Text(
        text,
        color = fg,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .background(bg, RoundedCornerShape(24.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
    )
}

/** Pílula sobre a foto (fundo escuro). */
@Composable
private fun DarkPill(text: String, active: Boolean = false, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) Studio.Ink else Color.White,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .background(if (active) Color.White else Studio.Scrim, RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}

private class ImageMapping(val left: Float, val top: Float, val scale: Float)

/** Imagem "fit" centralizada + zoom/offset do usuário. Usado no desenho E no toque (mesma conta). */
private fun mapping(cw: Float, ch: Float, bmp: Bitmap, userScale: Float, userOffset: Offset): ImageMapping {
    val fit = min(cw / bmp.width, ch / bmp.height)
    val s = fit * userScale
    val left = cw / 2f + userOffset.x - bmp.width * s / 2f
    val top = ch / 2f + userOffset.y - bmp.height * s / 2f
    return ImageMapping(left, top, s)
}
