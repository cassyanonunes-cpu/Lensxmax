package com.lensmax.camera.core.ai.body

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.accurate.AccuratePoseDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Rosto em coordenadas normalizadas (0..1) da foto. */
class FaceGeometry(
    val centerX: Float,
    val halfWidth: Float,
    val top: Float,
    val eyeY: Float,
    val noseY: Float,
    val chinY: Float,
) {
    val height: Float get() = chinY - top
}

/** Parte do corpo e quanto ela responde a ganho/perda de gordura (1 = média do corpo). */
enum class BodyRegion { TORSO, UPPER_ARM, FOREARM, THIGH, CALF, NECK }

/**
 * Um "osso" do corpo (de A até B) com a largura real medida na máscara em N amostras ao longo dele.
 * Coordenadas normalizadas: x/largura, y/altura. center/half em fração da LARGURA da foto.
 * coef[i] = sensibilidade à gordura naquela altura do segmento (anatomia).
 */
class BodySegment(
    val region: BodyRegion,
    val ax: Float, val ay: Float,
    val bx: Float, val by: Float,
    val center: FloatArray,
    val half: FloatArray,
    val coef: FloatArray,
)

/**
 * Silhueta por linha (normalizada 0..1). NaN = linha sem pessoa.
 * Tudo normalizado: serve tanto para a prévia (baixa resolução) quanto para a foto final.
 */
class BodyAnalysis(
    val rows: Int,
    val left: FloatArray,
    val right: FloatArray,
    val center: FloatArray,
    val personTop: Float,
    val personBottom: Float,
    val face: FaceGeometry?,
    /** Segmentos anatômicos (pose). Vazio = cai no modo por linha. */
    val segments: List<BodySegment> = emptyList(),
) {
    val hasPerson: Boolean get() = personBottom > personTop
    val hasTorso: Boolean get() = segments.any { it.region == BodyRegion.TORSO }
}

/**
 * IA on-device (ML Kit, modelos embutidos no APK, sem internet):
 *  - Selfie Segmentation → máscara da pessoa
 *  - Face Detection (contornos) → oval do rosto, linha dos olhos, nariz, queixo
 * Roda numa cópia reduzida (≤1024 px): rápido e leve em memória.
 */
object BodyAnalyzer {

    private const val ANALYSIS_DIM = 1024

    suspend fun analyze(source: Bitmap): BodyAnalysis {
        val small = withContext(Dispatchers.Default) {
            val s = min(1f, ANALYSIS_DIM.toFloat() / max(source.width, source.height))
            Bitmap.createScaledBitmap(
                source,
                (source.width * s).roundToInt().coerceAtLeast(1),
                (source.height * s).roundToInt().coerceAtLeast(1),
                true,
            )
        }
        val image = InputImage.fromBitmap(small, 0)
        val w = small.width
        val h = small.height

        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
                .build()
        )

        val poseDetector = PoseDetection.getClient(
            AccuratePoseDetectorOptions.Builder()
                .setDetectorMode(AccuratePoseDetectorOptions.SINGLE_IMAGE_MODE)
                .build()
        )

        try {
            val mask = segmenter.process(image).await()
            val faces = detector.process(image).await()
            val pose = runCatching { poseDetector.process(image).await() }.getOrNull()

            return withContext(Dispatchers.Default) {
                // ---- silhueta por linha
                val mw = mask.width
                val mh = mask.height
                val buf = mask.buffer.apply { rewind() }
                val conf = FloatArray(mw * mh)
                for (i in conf.indices) conf[i] = buf.float
                var idx = 0
                val left = FloatArray(mh) { Float.NaN }
                val right = FloatArray(mh) { Float.NaN }
                var top = -1
                var bottom = -1
                for (y in 0 until mh) {
                    var first = -1
                    var last = -1
                    var count = 0
                    for (x in 0 until mw) {
                        if (conf[idx++] > 0.5f) {
                            if (first < 0) first = x
                            last = x
                            count++
                        }
                    }
                    if (count >= 3) {
                        left[y] = first / mw.toFloat()
                        right[y] = (last + 1) / mw.toFloat()
                        if (top < 0) top = y
                        bottom = y
                    }
                }
                val sLeft = smoothValid(left, (mh * 0.015f).roundToInt().coerceAtLeast(1))
                val sRight = smoothValid(right, (mh * 0.015f).roundToInt().coerceAtLeast(1))
                val center = FloatArray(mh) { if (sLeft[it].isNaN()) Float.NaN else (sLeft[it] + sRight[it]) / 2f }
                val sCenter = smoothValid(center, (mh * 0.06f).roundToInt().coerceAtLeast(1))

                // ---- rosto (o maior)
                val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }?.let { f ->
                    val bb = f.boundingBox
                    val oval = f.getContour(FaceContour.FACE)?.points.orEmpty()
                    val eyes = (f.getContour(FaceContour.LEFT_EYE)?.points.orEmpty() +
                        f.getContour(FaceContour.RIGHT_EYE)?.points.orEmpty())
                    val nose = f.getContour(FaceContour.NOSE_BOTTOM)?.points.orEmpty()
                    if (oval.size >= 8) {
                        val minX = oval.minOf { it.x }
                        val maxX = oval.maxOf { it.x }
                        val topY = oval.minOf { it.y }
                        val chin = oval.maxOf { it.y }
                        FaceGeometry(
                            centerX = (minX + maxX) / 2f / w,
                            halfWidth = (maxX - minX) / 2f / w,
                            top = topY / h,
                            eyeY = (if (eyes.isNotEmpty()) eyes.map { it.y }.average().toFloat()
                            else topY + (chin - topY) * 0.4f) / h,
                            noseY = (if (nose.isNotEmpty()) nose.map { it.y }.average().toFloat()
                            else topY + (chin - topY) * 0.65f) / h,
                            chinY = chin / h,
                        )
                    } else {
                        FaceGeometry(
                            centerX = bb.exactCenterX() / w,
                            halfWidth = bb.width() / 2f / w,
                            top = bb.top / h.toFloat(),
                            eyeY = (bb.top + bb.height() * 0.4f) / h,
                            noseY = (bb.top + bb.height() * 0.65f) / h,
                            chinY = bb.bottom / h.toFloat(),
                        )
                    }
                }

                val segments = pose?.let { buildSegments(it, conf, mw, mh, face, w, h) }.orEmpty()

                BodyAnalysis(
                    segments = segments,
                    rows = mh,
                    left = sLeft,
                    right = sRight,
                    center = sCenter,
                    personTop = if (top >= 0) top / mh.toFloat() else 0f,
                    personBottom = if (bottom >= 0) (bottom + 1) / mh.toFloat() else 0f,
                    face = face,
                )
            }
        } finally {
            segmenter.close()
            detector.close()
            poseDetector.close()
            small.recycle()
        }
    }

    // ------------------------------------------------------------------ anatomia

    /**
     * Monta os segmentos a partir da pose e mede a largura real de cada parte na máscara.
     * Coeficientes de gordura por região (aproximação anatômica):
     *   cintura/abdômen muda mais, depois quadril, coxa e braço; ombro, antebraço e panturrilha mudam pouco;
     *   mãos, pés e cabeça ficam fora (são osso/pele fina).
     */
    private fun buildSegments(
        pose: Pose, mask: FloatArray, mw: Int, mh: Int, face: FaceGeometry?, iw: Int, ih: Int,
    ): List<BodySegment> {
        // máscara e imagem pequena têm o mesmo tamanho em SINGLE_IMAGE_MODE; garante a escala mesmo assim
        val sx = mw / iw.toFloat()
        val sy = mh / ih.toFloat()
        fun lm(type: Int): FloatArray? {
            val l = pose.getPoseLandmark(type) ?: return null
            if (l.inFrameLikelihood < 0.5f) return null
            return floatArrayOf(l.position.x * sx, l.position.y * sy)
        }
        val ls = lm(PoseLandmark.LEFT_SHOULDER); val rs = lm(PoseLandmark.RIGHT_SHOULDER)
        val le = lm(PoseLandmark.LEFT_ELBOW); val re = lm(PoseLandmark.RIGHT_ELBOW)
        val lw = lm(PoseLandmark.LEFT_WRIST); val rw = lm(PoseLandmark.RIGHT_WRIST)
        val lh = lm(PoseLandmark.LEFT_HIP); val rh = lm(PoseLandmark.RIGHT_HIP)
        val lk = lm(PoseLandmark.LEFT_KNEE); val rk = lm(PoseLandmark.RIGHT_KNEE)
        val la = lm(PoseLandmark.LEFT_ANKLE); val ra = lm(PoseLandmark.RIGHT_ANKLE)

        val out = ArrayList<BodySegment>()
        fun add(region: BodyRegion, a: FloatArray, b: FloatArray, expected: (Float) -> Float,
                maxR: Float, lo: Float, hi: Float, coef: (Float) -> Float) {
            if (hypot(b[0] - a[0], b[1] - a[1]) < 6f) return
            out += measure(region, mask, mw, mh, a, b, expected, maxR, lo, hi, coef)
        }

        // ---- tronco: meio dos ombros → um pouco abaixo do meio do quadril (glúteos/quadril)
        if (ls != null && rs != null && lh != null && rh != null) {
            val ms = floatArrayOf((ls[0] + rs[0]) / 2, (ls[1] + rs[1]) / 2)
            val mhp = floatArrayOf((lh[0] + rh[0]) / 2, (lh[1] + rh[1]) / 2)
            val end = floatArrayOf(mhp[0] + (mhp[0] - ms[0]) * 0.18f, mhp[1] + (mhp[1] - ms[1]) * 0.18f)
            val shHalf = hypot(ls[0] - rs[0], ls[1] - rs[1]) / 2
            val hipHalf = hypot(lh[0] - rh[0], lh[1] - rh[1]) / 2
            add(
                BodyRegion.TORSO, ms, end,
                expected = { t -> lerp(1.05f * shHalf, 1.6f * hipHalf, t) },
                maxR = 1.7f * max(shHalf, hipHalf * 1.6f), lo = 0.7f, hi = 1.2f,
                coef = { t -> profile(t, 0f to 0.3f, 0.3f to 0.8f, 0.62f to 1.35f, 0.85f to 1.15f, 1f to 0.9f) },
            )
        }
        // ---- pescoço (do queixo aos ombros)
        if (face != null && ls != null && rs != null) {
            val chin = floatArrayOf(face.centerX * mw, face.chinY * mh)
            val ms = floatArrayOf((ls[0] + rs[0]) / 2, (ls[1] + rs[1]) / 2)
            val neckHalf = face.halfWidth * mw * 0.62f
            add(BodyRegion.NECK, chin, ms, { neckHalf }, neckHalf * 1.4f, 0.6f, 1.3f, { 0.8f })
        }
        // ---- braços
        for ((s, e, wr) in listOf(Triple(ls, le, lw), Triple(rs, re, rw))) {
            if (s != null && e != null) {
                val len = hypot(e[0] - s[0], e[1] - s[1])
                add(BodyRegion.UPPER_ARM, s, e, { 0.17f * len }, 0.45f * len, 0.55f, 1.6f,
                    { t -> profile(t, 0f to 0.6f, 0.35f to 1.15f, 0.8f to 1.0f, 1f to 0.6f) })
                if (wr != null) {
                    val len2 = hypot(wr[0] - e[0], wr[1] - e[1])
                    add(BodyRegion.FOREARM, e, wr, { 0.13f * len2 }, 0.4f * len2, 0.55f, 1.6f,
                        { t -> profile(t, 0f to 0.6f, 0.4f to 0.5f, 1f to 0.1f) })
                }
            }
        }
        // ---- pernas
        for ((hp, kn, an) in listOf(Triple(lh, lk, la), Triple(rh, rk, ra))) {
            if (hp != null && kn != null) {
                val len = hypot(kn[0] - hp[0], kn[1] - hp[1])
                add(BodyRegion.THIGH, hp, kn, { 0.19f * len }, 0.5f * len, 0.55f, 1.6f,
                    { t -> profile(t, 0f to 1.2f, 0.5f to 1.05f, 1f to 0.6f) })
                if (an != null) {
                    val len2 = hypot(an[0] - kn[0], an[1] - kn[1])
                    add(BodyRegion.CALF, kn, an, { 0.13f * len2 }, 0.42f * len2, 0.55f, 1.6f,
                        { t -> profile(t, 0f to 0.6f, 0.35f to 0.65f, 1f to 0.15f) })
                }
            }
        }
        return out
    }

    /**
     * Mede, em N pontos ao longo do segmento, até onde a pessoa vai de cada lado (marchando na máscara).
     * Lado que "não termina" (braço colado no tronco, perna encostada) usa o outro lado / a largura esperada.
     */
    private fun measure(
        region: BodyRegion, mask: FloatArray, mw: Int, mh: Int,
        a: FloatArray, b: FloatArray, expected: (Float) -> Float,
        maxR: Float, lo: Float, hi: Float, coefFn: (Float) -> Float,
    ): BodySegment {
        val n = SAMPLES
        val len = hypot(b[0] - a[0], b[1] - a[1])
        val ux = (b[0] - a[0]) / len
        val uy = (b[1] - a[1]) / len
        val nx = -uy
        val ny = ux
        fun inside(x: Float, y: Float): Boolean {
            val xi = x.roundToInt(); val yi = y.roundToInt()
            if (xi < 0 || yi < 0 || xi >= mw || yi >= mh) return false
            return mask[yi * mw + xi] > 0.5f
        }
        fun march(px: Float, py: Float, dir: Float): Float {
            var gap = 0
            var s = 0f
            while (s < maxR) {
                if (!inside(px + nx * s * dir, py + ny * s * dir)) { if (++gap >= 2) return s - 1f } else gap = 0
                s += 1f
            }
            return Float.NaN // não achou a borda: lado "colado"
        }
        val center = FloatArray(n)
        val half = FloatArray(n)
        val coef = FloatArray(n)
        for (i in 0 until n) {
            val t = i / (n - 1f)
            val px = a[0] + (b[0] - a[0]) * t
            val py = a[1] + (b[1] - a[1]) * t
            val exp = expected(t)
            var plus: Float
            var minus: Float
            if (!inside(px, py)) {
                plus = exp; minus = exp
            } else {
                plus = march(px, py, 1f)
                minus = march(px, py, -1f)
                if (plus.isNaN() && minus.isNaN()) { plus = exp; minus = exp }
                else if (plus.isNaN()) plus = minus
                else if (minus.isNaN()) minus = plus
            }
            plus = plus.coerceIn(exp * lo, exp * hi)
            minus = minus.coerceIn(exp * lo, exp * hi)
            center[i] = (plus - minus) / 2f
            half[i] = (plus + minus) / 2f
            coef[i] = coefFn(t)
        }
        smooth3(center); smooth3(half)
        // normaliza: coordenadas em fração da largura/altura; distâncias em fração da LARGURA
        for (i in 0 until n) { center[i] /= mw; half[i] /= mw }
        return BodySegment(region, a[0] / mw, a[1] / mh, b[0] / mw, b[1] / mh, center, half, coef)
    }

    private fun smooth3(v: FloatArray) {
        repeat(2) {
            val c = v.copyOf()
            for (i in v.indices) {
                val p = c[(i - 1).coerceAtLeast(0)]
                val q = c[(i + 1).coerceAtMost(v.lastIndex)]
                v[i] = (p + 2 * c[i] + q) / 4f
            }
        }
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Interpolação linear por pontos de controle (t → valor). */
    private fun profile(t: Float, vararg pts: Pair<Float, Float>): Float {
        if (t <= pts.first().first) return pts.first().second
        for (i in 1 until pts.size) {
            val (t1, v1) = pts[i]
            val (t0, v0) = pts[i - 1]
            if (t <= t1) return v0 + (v1 - v0) * (t - t0) / (t1 - t0)
        }
        return pts.last().second
    }

    private const val SAMPLES = 24

    /** Média móvel ignorando NaN (linhas sem pessoa continuam NaN). */
    private fun smoothValid(v: FloatArray, radius: Int): FloatArray {
        val out = FloatArray(v.size) { Float.NaN }
        for (i in v.indices) {
            if (v[i].isNaN()) continue
            var sum = 0f
            var n = 0
            for (j in (i - radius).coerceAtLeast(0)..(i + radius).coerceAtMost(v.lastIndex)) {
                if (!v[j].isNaN()) { sum += v[j]; n++ }
            }
            out[i] = sum / n
        }
        return out
    }
}
