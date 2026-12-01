package com.lensmax.camera.core.ai.body

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * widthFactor: fator de largura "médio" do corpo (√ da razão de pesos). < 1 emagrece, > 1 engorda.
 * Cada região aplica esse fator com a própria sensibilidade (cintura mais, ombro menos...).
 * faceA > 0 afina bochechas/mandíbula, < 0 arredonda.
 */
data class SilhouetteParams(
    val widthFactor: Float,
    val faceA: Float,
    val includeBody: Boolean,
    val includeFace: Boolean,
) {
    val isIdentity: Boolean
        get() = (!includeBody || abs(widthFactor - 1f) < 0.003f) && (!includeFace || abs(faceA) < 0.003f)

    companion object {
        /** Com a altura fixa, a largura do corpo acompanha ~√(massa). Limitado para preservar a identidade. */
        fun fromWeights(currentKg: Float, targetKg: Float, includeBody: Boolean, includeFace: Boolean): SilhouetteParams {
            val f = sqrt(targetKg / currentKg)
            return SilhouetteParams(
                widthFactor = f.coerceIn(0.82f, 1.10f),
                faceA = ((1f - f) * 0.9f).coerceIn(-0.09f, 0.15f),
                includeBody = includeBody,
                includeFace = includeFace,
            )
        }
    }
}

/** Fonte de pixels: um trecho de linhas [y0, y0+height) da foto, largura total. */
class PixelSource(val pixels: IntArray, val width: Int, val y0: Int, val height: Int)

/**
 * Deformação anatômica (mapeamento inverso 2D):
 *
 *  - Cada parte (tronco, braços, antebraços, coxas, panturrilhas, pescoço) tem um eixo (pose) e a largura real
 *    medida na máscara. A parte afina/engorda EM TORNO DO PRÓPRIO EIXO, na perpendicular, com a intensidade
 *    da sensibilidade anatômica naquela altura (cintura ≫ ombro; coxa ≫ joelho; mão/pé ≈ 0).
 *  - Uma faixa curta de fundo ao lado de cada parte absorve a diferença (o resto do cenário não se move).
 *  - Nas articulações os segmentos se sobrepõem com pesos suaves → sem degraus.
 *  - Rosto: bochechas/mandíbula para o eixo do rosto; dos olhos para cima nada muda.
 *  - Sem pose confiável (selfie muito fechada): cai no modo por linha.
 */
object SilhouetteWarper {

    private const val END_FADE = 0.14f

    /** Faixa de linhas alterada. */
    fun affectedRows(a: BodyAnalysis, p: SilhouetteParams, width: Int, height: Int): IntRange? {
        var top = Float.MAX_VALUE
        var bottom = -1f
        if (p.includeBody) {
            if (a.hasTorso) {
                for (s in a.segments) {
                    val m = (s.half.max() * 3.2f + 0.02f) * width / height
                    top = min(top, min(s.ay, s.by) - m)
                    bottom = max(bottom, max(s.ay, s.by) + m)
                }
            } else if (a.hasPerson) {
                top = min(top, rowBodyStart(a))
                bottom = max(bottom, a.personBottom)
            }
        }
        val f = a.face
        if (p.includeFace && f != null) {
            top = min(top, f.eyeY)
            bottom = max(bottom, f.chinY + f.height * 0.35f)
        }
        if (bottom < 0f) return null
        val y0 = (top * height).toInt().coerceIn(0, height - 1)
        val y1 = (bottom * height).toInt().coerceIn(0, height - 1)
        return if (y1 >= y0) y0..y1 else null
    }

    /** Margem de linhas a ler acima/abaixo da faixa alterada (deslocamento máximo + folga). */
    fun sourceMargin(width: Int, height: Int): Int = (0.06f * max(width, height)).roundToInt() + 2

    /**
     * Renderiza as linhas [rows] de [dst] lendo de [src] (que precisa cobrir rows ± sourceMargin).
     * [dst] pode ser a própria foto: a fonte é uma cópia das linhas originais.
     */
    suspend fun render(src: PixelSource, dst: Bitmap, a: BodyAnalysis, p: SilhouetteParams, rows: IntRange) =
        withContext(Dispatchers.Default) {
            require(dst.isMutable && dst.width == src.width)
            val w = dst.width
            val h = dst.height
            val prepared = prepare(a, p, w, h)
            val chunks = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val total = rows.last - rows.first + 1
            val step = (total + chunks - 1) / chunks
            coroutineScope {
                (0 until chunks).map { c ->
                    async {
                        val out = IntArray(w)
                        val rowMap = FloatArray(w)
                        val start = rows.first + c * step
                        val end = min(rows.last, start + step - 1)
                        for (y in start..end) {
                            if (y % 32 == 0) ensureActive()
                            renderRow(y, w, h, src, out, rowMap, prepared, a, p)
                            dst.setPixels(out, 0, w, 0, y, w, 1)
                        }
                    }
                }.awaitAll()
            }
        }

    /** Fonte completa a partir de um bitmap (prévia). */
    fun fullSource(bmp: Bitmap): PixelSource {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return PixelSource(px, bmp.width, 0, bmp.height)
    }

    // ------------------------------------------------------------------ segmentos em pixels

    private class Seg(
        val ax: Float, val ay: Float, val ux: Float, val uy: Float, val nx: Float, val ny: Float,
        val len: Float,
        val center: FloatArray, val half: FloatArray, val k: FloatArray,
        val minX: Float, val maxX: Float, val minY: Float, val maxY: Float,
    )

    private fun prepare(a: BodyAnalysis, p: SilhouetteParams, w: Int, h: Int): List<Seg> {
        if (!p.includeBody || !a.hasTorso) return emptyList()
        return a.segments.map { s ->
            val ax = s.ax * w; val ay = s.ay * h
            val bx = s.bx * w; val by = s.by * h
            val len = max(1f, hypot(bx - ax, by - ay))
            val ux = (bx - ax) / len; val uy = (by - ay) / len
            val center = FloatArray(s.center.size) { s.center[it] * w }
            val half = FloatArray(s.half.size) { s.half[it] * w }
            val k = FloatArray(s.coef.size) { (1f + (p.widthFactor - 1f) * s.coef[it]).coerceIn(0.7f, 1.3f) }
            var maxC = 0f
            for (c in center) maxC = max(maxC, abs(c))
            val reach = half.max() * 2.5f + maxC + 4f + abs(1f - k.min()) * half.max() * 4f
            val ext = len * END_FADE
            Seg(
                ax, ay, ux, uy, -uy, ux, len, center, half, k,
                minX = min(ax, bx) - reach - ext, maxX = max(ax, bx) + reach + ext,
                minY = min(ay, by) - reach - ext, maxY = max(ay, by) + reach + ext,
            )
        }
    }

    private fun renderRow(
        y: Int, w: Int, h: Int, src: PixelSource, out: IntArray, rowMap: FloatArray,
        segs: List<Seg>, a: BodyAnalysis, p: SilhouetteParams,
    ) {
        val fy = y + 0.5f
        val useRowFallback = p.includeBody && !a.hasTorso && a.hasPerson
        val hasRowMap = useRowFallback && buildRowMap(rowMap, y, w, h, a, p.widthFactor)
        val face = if (p.includeFace) a.face else null
        val faceVy = face?.let { faceVerticalWeight(it, fy / h) } ?: 0f
        // segmentos que tocam esta linha (filtro barato)
        val rowSegs = segs.filter { fy >= it.minY && fy <= it.maxY }

        for (x in 0 until w) {
            val fx = x + 0.5f
            var dx = 0f
            var dy = 0f

            if (rowSegs.isNotEmpty()) {
                // Mistura com prioridade: no "miolo" de uma parte manda ela; na faixa de transição
                // de outra parte o peso é baixo. Evita braço sendo esticado pelo tronco (e vice-versa).
                var sx = 0f; var sy = 0f; var wsum = 0f; var esum = 0f
                for (s in rowSegs) {
                    if (fx < s.minX || fx > s.maxX) continue
                    val rx = fx - s.ax; val ry = fy - s.ay
                    val t = (rx * s.ux + ry * s.uy) / s.len
                    if (t < -END_FADE || t > 1f + END_FADE) continue
                    val fi = t.coerceIn(0f, 1f) * (s.half.size - 1)
                    val i0 = fi.toInt().coerceAtMost(s.half.size - 2)
                    val tt = fi - i0
                    val c = s.center[i0] + (s.center[i0 + 1] - s.center[i0]) * tt
                    val r = s.half[i0] + (s.half[i0 + 1] - s.half[i0]) * tt
                    val k = s.k[i0] + (s.k[i0 + 1] - s.k[i0]) * tt
                    if (r < 1f || abs(k - 1f) < 1e-3f) continue
                    val d = rx * s.nx + ry * s.ny - c
                    val dd = abs(d)
                    // Transição longa e suave: o que está ao lado (braço, fundo) se move quase rígido.
                    val band = max(1.4f * r, 4f * abs(r - k * r))
                    if (dd >= r + band) continue
                    val ds = if (dd < k * r) dd / k else r + (dd - k * r) * band / (r + band - k * r)
                    val delta = if (d >= 0) ds - dd else dd - ds
                    val e = endWeight(t)
                    val q = if (dd <= r) 1f else 0.3f * (1f - smooth((dd - r) / band)) + 1e-3f
                    val wq = e * q
                    sx += wq * delta * s.nx
                    sy += wq * delta * s.ny
                    wsum += wq
                    esum += e
                }
                if (wsum > 1e-6f) {
                    val scale = min(esum, 1f) / wsum
                    dx += sx * scale; dy += sy * scale
                }
            } else if (hasRowMap) {
                dx += rowMap[x] - x
            }

            if (face != null && faceVy > 0f && abs(p.faceA) > 1e-4f) {
                val cx = face.centerX * w
                val reach = face.halfWidth * 1.35f * w
                val xs = fx + dx
                val u = abs(xs - cx) / reach
                if (u < 1f) {
                    val hx = if (u < 0.72f) 1f else 1f - smooth((u - 0.72f) / 0.28f)
                    dx += (xs - cx) * p.faceA * faceVy * hx
                }
            }

            out[x] = sample(src, x + dx, y + dy)
        }
    }

    /** Peso ao longo do segmento: cheio no meio, metade exatamente na articulação, zero além dela. */
    private fun endWeight(t: Float): Float =
        smooth((t + END_FADE) / (2 * END_FADE)) * smooth((1f + END_FADE - t) / (2 * END_FADE))

    private fun sample(src: PixelSource, x: Float, y: Float): Int {
        val sx = x.coerceIn(0f, (src.width - 1).toFloat())
        val sy = (y - src.y0).coerceIn(0f, (src.height - 1).toFloat())
        val x0 = sx.toInt(); val y0 = sy.toInt()
        val x1 = min(x0 + 1, src.width - 1); val y1 = min(y0 + 1, src.height - 1)
        val tx = sx - x0; val ty = sy - y0
        val px = src.pixels
        val w = src.width
        val p00 = px[y0 * w + x0]
        if (tx < 1e-3f && ty < 1e-3f) return p00
        val p10 = px[y0 * w + x1]; val p01 = px[y1 * w + x0]; val p11 = px[y1 * w + x1]
        var res = 0
        var sh = 24
        while (sh >= 0) {
            val top = ((p00 ushr sh) and 0xFF) * (1 - tx) + ((p10 ushr sh) and 0xFF) * tx
            val bot = ((p01 ushr sh) and 0xFF) * (1 - tx) + ((p11 ushr sh) and 0xFF) * tx
            res = res or ((top * (1 - ty) + bot * ty).roundToInt().coerceIn(0, 255) shl sh)
            sh -= 8
        }
        return res
    }

    // ------------------------------------------------------------------ modo por linha (sem pose)

    private fun buildRowMap(map: FloatArray, y: Int, w: Int, h: Int, a: BodyAnalysis, k0: Float): Boolean {
        val ny = (y + 0.5f) / h
        val wBody = rowBodyWeight(a, ny)
        val r = (ny * a.rows).toInt().coerceIn(0, a.rows - 1)
        val lN = a.left[r]; val rN = a.right[r]; val cN = a.center[r]
        if (wBody <= 0f || lN.isNaN() || rN.isNaN() || cN.isNaN()) return false
        val k = 1f + (k0 - 1f) * wBody
        val l = lN * w; val rr = rN * w
        val c = cN.coerceIn(lN, rN) * w
        val shiftL = (c - l) * (1f - k)
        val shiftR = (rr - c) * (1f - k)
        val band = max(0.35f * (rr - l), 3f * max(abs(shiftL), abs(shiftR))) + 0.02f * w
        val d = floatArrayOf(0f, l - band, l + shiftL, c, rr - shiftR, rr + band, w.toFloat())
        val s = floatArrayOf(0f, l - band, l, c, rr, rr + band, w.toFloat())
        for (i in 1..5) { d[i] = d[i].coerceIn(0f, w.toFloat()); s[i] = s[i].coerceIn(0f, w.toFloat()) }
        for (i in 1 until d.size) if (d[i] < d[i - 1] || s[i] < s[i - 1]) return false
        var seg = 0
        for (x in 0 until w) {
            val xf = x + 0.5f
            while (seg < d.size - 2 && xf > d[seg + 1]) seg++
            val span = d[seg + 1] - d[seg]
            val t = if (span > 1e-3f) (xf - d[seg]) / span else 0f
            map[x] = s[seg] + t * (s[seg + 1] - s[seg]) - 0.5f
        }
        return true
    }

    private fun rowBodyStart(a: BodyAnalysis): Float {
        val f = a.face
        return if (f != null) f.chinY + f.height * 0.12f
        else a.personTop + (a.personBottom - a.personTop) * 0.12f
    }

    private fun rowBodyWeight(a: BodyAnalysis, ny: Float): Float {
        val start = rowBodyStart(a)
        val f = a.face
        val full = if (f != null) start + f.height * 0.9f else start + (a.personBottom - a.personTop) * 0.08f
        if (ny <= start || ny > a.personBottom) return 0f
        return smooth((ny - start) / (full - start))
    }

    /** 0 acima dos olhos → 1 entre nariz e queixo → 0 no pescoço. */
    private fun faceVerticalWeight(f: FaceGeometry, ny: Float): Float {
        val neckEnd = f.chinY + f.height * 0.35f
        return when {
            ny <= f.eyeY || ny >= neckEnd -> 0f
            ny < f.noseY -> smooth((ny - f.eyeY) / (f.noseY - f.eyeY))
            ny <= f.chinY -> 1f
            else -> 1f - smooth((ny - f.chinY) / (neckEnd - f.chinY))
        }
    }

    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
}
