package com.lensmax.camera.core.ai.retouch

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Pixels originais de uma região alterada — basta devolvê-los para desfazer. */
class HealPatch(val x: Int, val y: Int, val w: Int, val h: Int, val pixels: IntArray) {
    fun restore(bitmap: Bitmap) = bitmap.setPixels(pixels, 0, w, x, y, w, h)
}

/**
 * "Pincel corretor" on-device, sem modelo de ML:
 *
 *  1. Procura, ao redor do ponto, o trecho de pele cuja BORDA tem a mesma estrutura da borda do alvo
 *     e cujo interior é liso (evita copiar outra espinha, sobrancelha, contorno do rosto).
 *  2. Copia esse trecho por cima da imperfeição (preserva poros/textura reais — nada de borrão).
 *  3. Corrige a cor com um campo de correção interpolado a partir da diferença nas bordas
 *     (aproximação de clonagem de Poisson): a emenda some mesmo com variação de luz no rosto.
 *  4. Mistura com borda suave.
 *
 * Trabalha só na região do toque (arrays pequenos): nunca copia a foto inteira.
 * Futuro: trocar/complementar por um modelo de inpainting em LiteRT para áreas grandes.
 */
object SpotHealer {

    private const val ANGLE_BINS = 64
    private const val CANDIDATE_ANGLES = 24
    private val CANDIDATE_DISTANCES = floatArrayOf(2.2f, 3.0f, 4.0f)

    /**
     * Corrige um círculo de raio [radius] em ([cx],[cy]). O bitmap precisa ser mutável e ARGB_8888.
     * Retorna o patch para desfazer, ou null se o ponto estiver colado na borda da foto.
     */
    fun heal(bmp: Bitmap, cx: Int, cy: Int, radius: Int): HealPatch? {
        require(bmp.isMutable) { "Bitmap precisa ser mutável" }
        val r = radius.coerceAtLeast(2)
        val feather = max(2, (r * 0.45f).roundToInt())
        val outer = r + feather            // raio total alterado
        val pad = outer + 2                // margem para amostrar o anel de borda
        val size = 2 * pad + 1

        val tx0 = cx - pad
        val ty0 = cy - pad
        if (tx0 < 0 || ty0 < 0 || tx0 + size > bmp.width || ty0 + size > bmp.height) return null

        val target = IntArray(size * size)
        bmp.getPixels(target, 0, size, tx0, ty0, size, size)
        val tRing = ringSamples(target, size, pad, outer)

        // ---- 1. melhor fonte
        val scratch = IntArray(size * size)
        var best: IntArray? = null
        var bestCost = Double.MAX_VALUE
        for (dist in CANDIDATE_DISTANCES) {
            for (k in 0 until CANDIDATE_ANGLES) {
                val a = 2.0 * PI * k / CANDIDATE_ANGLES
                val sx0 = cx + (cos(a) * dist * outer).roundToInt() - pad
                val sy0 = cy + (sin(a) * dist * outer).roundToInt() - pad
                if (sx0 < 0 || sy0 < 0 || sx0 + size > bmp.width || sy0 + size > bmp.height) continue
                bmp.getPixels(scratch, 0, size, sx0, sy0, size, size)
                val sRing = ringSamples(scratch, size, pad, outer)
                val cost = ringCost(tRing, sRing) +
                    0.8 * interiorLumaVariance(scratch, size, pad, outer) +
                    dist * 4.0 // leve preferência por fontes próximas (mesma iluminação)
                if (cost < bestCost) {
                    bestCost = cost
                    best = scratch.copyOf()
                }
            }
        }
        val source = best ?: return null

        // ---- 2/3. campo de correção a partir da diferença nas bordas
        val sRing = ringSamples(source, size, pad, outer)
        val diff = FloatArray(ANGLE_BINS * 3) { tRing[it] - sRing[it] }
        smoothCircular(diff, passes = 2)
        val mean = FloatArray(3)
        for (i in 0 until ANGLE_BINS) for (c in 0 until 3) mean[c] += diff[i * 3 + c]
        for (c in 0 until 3) mean[c] /= ANGLE_BINS

        // ---- 4. composição
        val out = target.copyOf()
        for (py in 0 until size) {
            val dy = (py - pad).toFloat()
            for (px in 0 until size) {
                val dx = (px - pad).toFloat()
                val d = sqrt(dx * dx + dy * dy)
                if (d > outer) continue

                val alpha = if (d <= r) 1f else 1f - smoothstep((d - r) / feather)
                val rho = d / outer
                val w = rho.pow(1.5f)

                var ang = atan2(dy, dx)
                if (ang < 0) ang += (2 * PI).toFloat()
                val binF = ang / (2 * PI).toFloat() * ANGLE_BINS
                val i0 = binF.toInt() % ANGLE_BINS
                val i1 = (i0 + 1) % ANGLE_BINS
                val t = binF - binF.toInt()

                val idx = py * size + px
                val s = source[idx]
                val tg = target[idx]
                var rgb = 0
                for (c in 0 until 3) {
                    val shift = 16 - c * 8
                    val dTheta = diff[i0 * 3 + c] * (1 - t) + diff[i1 * 3 + c] * t
                    val corr = mean[c] + (dTheta - mean[c]) * w
                    val healed = ((s shr shift) and 0xFF) + corr
                    val orig = ((tg shr shift) and 0xFF).toFloat()
                    val v = (orig * (1 - alpha) + healed * alpha).roundToInt().coerceIn(0, 255)
                    rgb = rgb or (v shl shift)
                }
                out[idx] = (tg and 0xFF000000.toInt()) or rgb
            }
        }
        bmp.setPixels(out, 0, size, tx0, ty0, size, size)
        return HealPatch(tx0, ty0, size, size, target)
    }

    /** Média RGB no anel [radius, radius+1] em ANGLE_BINS direções. */
    private fun ringSamples(px: IntArray, size: Int, c: Int, radius: Int): FloatArray {
        val out = FloatArray(ANGLE_BINS * 3)
        for (k in 0 until ANGLE_BINS) {
            val a = 2.0 * PI * k / ANGLE_BINS
            val ca = cos(a)
            val sa = sin(a)
            var r = 0f; var g = 0f; var b = 0f
            for (rr in 0..1) {
                val x = (c + ca * (radius + rr)).roundToInt().coerceIn(0, size - 1)
                val y = (c + sa * (radius + rr)).roundToInt().coerceIn(0, size - 1)
                val p = px[y * size + x]
                r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF
            }
            out[k * 3] = r / 2; out[k * 3 + 1] = g / 2; out[k * 3 + 2] = b / 2
        }
        return out
    }

    /** Estrutura parecida pesa mais que brilho parecido (o brilho é corrigido depois). */
    private fun ringCost(t: FloatArray, s: FloatArray): Double {
        val mean = DoubleArray(3)
        for (i in 0 until ANGLE_BINS) for (c in 0 until 3) mean[c] += (t[i * 3 + c] - s[i * 3 + c]).toDouble()
        for (c in 0 until 3) mean[c] /= ANGLE_BINS
        var structural = 0.0
        for (i in 0 until ANGLE_BINS) for (c in 0 until 3) {
            val d = t[i * 3 + c] - s[i * 3 + c] - mean[c]
            structural += d * d
        }
        structural /= ANGLE_BINS
        val offset = mean[0] * mean[0] + mean[1] * mean[1] + mean[2] * mean[2]
        return structural + 0.25 * offset
    }

    private fun interiorLumaVariance(px: IntArray, size: Int, c: Int, radius: Int): Double {
        var sum = 0.0; var sum2 = 0.0; var n = 0
        val r2 = radius * radius
        for (y in 0 until size) for (x in 0 until size) {
            val dx = x - c; val dy = y - c
            if (dx * dx + dy * dy > r2) continue
            val p = px[y * size + x]
            val l = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
            sum += l; sum2 += l * l; n++
        }
        if (n == 0) return 0.0
        val m = sum / n
        return sum2 / n - m * m
    }

    private fun smoothCircular(v: FloatArray, passes: Int) {
        val tmp = FloatArray(v.size)
        repeat(passes) {
            for (i in 0 until ANGLE_BINS) {
                val p = (i - 1 + ANGLE_BINS) % ANGLE_BINS
                val n = (i + 1) % ANGLE_BINS
                for (c in 0 until 3) {
                    tmp[i * 3 + c] = (v[p * 3 + c] + 2 * v[i * 3 + c] + v[n * 3 + c]) / 4f
                }
            }
            tmp.copyInto(v)
        }
    }

    private fun smoothstep(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
}
