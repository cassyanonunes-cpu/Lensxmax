package com.lensmax.camera.core.ai.body

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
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
) {
    val hasPerson: Boolean get() = personBottom > personTop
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

        try {
            val mask = segmenter.process(image).await()
            val faces = detector.process(image).await()

            return withContext(Dispatchers.Default) {
                // ---- silhueta por linha
                val mw = mask.width
                val mh = mask.height
                val buf = mask.buffer.apply { rewind() }
                val left = FloatArray(mh) { Float.NaN }
                val right = FloatArray(mh) { Float.NaN }
                var top = -1
                var bottom = -1
                for (y in 0 until mh) {
                    var first = -1
                    var last = -1
                    var count = 0
                    for (x in 0 until mw) {
                        if (buf.float > 0.5f) {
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

                BodyAnalysis(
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
            small.recycle()
        }
    }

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
