package com.lensmax.camera.core.camera

/** Formato de saída do ImageCapture. RAW exige rebind da sessão. */
enum class CaptureFormat { JPEG, RAW_DNG }

/** Leitura em tempo real do que o sensor está fazendo (vem do CaptureResult do preview). */
data class ExposureTelemetry(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val focusDiopters: Float? = null,
    val aeLocked: Boolean = false,
)

/** Estado dos controles manuais. `null` = automático. */
data class ManualSettings(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val focusDiopters: Float? = null,   // 0 = infinito; maior = mais perto
    val awbMode: Int? = null,           // CaptureRequest.CONTROL_AWB_MODE_*
    val aeLock: Boolean = false,
) {
    val isManualExposure: Boolean get() = iso != null && exposureNs != null
}

/** Histograma de luminância (64 bins). `max` já calculado para normalizar o desenho. */
class Histogram(val bins: IntArray, val max: Int) {
    companion object {
        const val BINS = 64
        val EMPTY = Histogram(IntArray(BINS), 1)
    }
}

/**
 * Foto recém-capturada, já fora do ImageProxy (o proxy é fechado na hora).
 * `jpeg` são os bytes originais do HAL, sem recompressão.
 */
class CapturedFrame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val sensorTimestampNs: Long,
    val exposure: ExposureTelemetry,
)

/** Estado de zoom da lente atual (min < 1 = ultra-wide exposta pela câmera lógica). */
data class ZoomInfo(val ratio: Float = 1f, val min: Float = 1f, val max: Float = 1f)
