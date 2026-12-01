package com.lensmax.camera.core.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.ImageCapture

/**
 * Retrato seguro do que a lente realmente suporta.
 * Tudo que a UI oferece passa por aqui — nada de assumir que o hardware aceita controle manual.
 */
data class CameraCapabilities(
    val cameraId: String,
    val hardwareLevel: Int,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val supportsRawSensor: Boolean,
    val supportsRawCapture: Boolean,          // RAW exposto pelo CameraX (DNG)
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val minFocusDistance: Float,              // dioptrias; 0 = foco fixo
    val awbModes: List<Int>,
    val previewFpsRange: Range<Int>?,
    val exposureCompensationRange: Range<Int>,
    val exposureCompensationStep: Float,
) {
    val hardwareLevelLabel: String
        get() = when (hardwareLevel) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "?"
        }

    val canManualExposure: Boolean
        get() = supportsManualSensor &&
            hardwareLevel != CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY &&
            isoRange != null && exposureTimeRangeNs != null

    val canManualFocus: Boolean get() = supportsManualSensor && minFocusDistance > 0f

    val canManualWhiteBalance: Boolean get() = awbModes.size > 1

    companion object {
        @OptIn(ExperimentalCamera2Interop::class)
        fun from(info: CameraInfo, targetFps: Int = 30): CameraCapabilities {
            val c2 = Camera2CameraInfo.from(info)
            fun <T> get(key: CameraCharacteristics.Key<T>): T? = c2.getCameraCharacteristic(key)

            val caps = get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            val fpsRanges = get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            // Preferimos faixa FIXA (ex.: [30,30]) para preview cravado; senão a de maior mínimo.
            val fps = fpsRanges.firstOrNull { it.lower == targetFps && it.upper == targetFps }
                ?: fpsRanges.filter { it.upper == targetFps }.maxByOrNull { it.lower }

            val rawCapture = runCatching {
                ImageCapture.getImageCaptureCapabilities(info)
                    .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_RAW)
            }.getOrDefault(false)

            val exposureState = info.exposureState

            return CameraCapabilities(
                cameraId = c2.cameraId,
                hardwareLevel = get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY,
                supportsManualSensor =
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
                supportsManualPostProcessing =
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps,
                supportsRawSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps,
                supportsRawCapture = rawCapture,
                isoRange = get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                exposureTimeRangeNs = get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                minFocusDistance = get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                awbModes = get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty(),
                previewFpsRange = fps,
                exposureCompensationRange = exposureState.exposureCompensationRange,
                exposureCompensationStep = exposureState.exposureCompensationStep.toFloat(),
            )
        }
    }
}
