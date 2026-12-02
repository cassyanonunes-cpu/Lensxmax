package com.lensmax.camera.core.ai.gemini

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Instrução para o modelo de edição. Em inglês (melhor aderência do modelo).
 * Foco: mudança de gordura anatomicamente plausível + identidade, pose, roupa e cenário preservados.
 */
object BodyPrompt {

    fun build(currentKg: Float, targetKg: Float, faceOnly: Boolean): String {
        val delta = targetKg - currentKg
        val pct = abs(delta / currentKg * 100f)
        val losing = delta < 0
        val verb = if (losing) "lost" else "gained"
        val amount = String.format(Locale.US, "%d kg (about %.0f%% of body weight)", abs(delta).roundToInt(), pct)
        val intensity = when {
            pct < 6 -> "subtle"
            pct < 14 -> "moderate, clearly visible"
            else -> "significant but still realistic"
        }

        val regions = if (faceOnly) {
            if (losing) "Only the face and neck change: slightly less fat in the cheeks, a more defined jawline, less fullness under the chin, a slimmer neck."
            else "Only the face and neck change: fuller cheeks, a softer, rounder jawline, a little more fullness under the chin, a fuller neck."
        } else {
            if (losing) "Distribute the fat loss the way it really happens on a human body: most at the waist, belly and love handles, " +
                "then hips, thighs and upper arms, then a slightly leaner face (cheeks, jawline, under the chin) and neck. " +
                "Bone structure does not change: shoulder width, skull, hands, wrists, knees and feet stay the same size."
            else "Distribute the fat gain the way it really happens on a human body: most at the belly and waist, " +
                "then hips, thighs, upper arms and chest, plus a slightly fuller face (cheeks, under the chin) and neck. " +
                "Bone structure does not change: shoulder width, skull, hands, wrists, knees and feet stay the same size."
        }

        return """
            Edit this photo so it realistically shows the SAME person as if they had $verb $amount. The change should be $intensity.
            ${regions}
            ${if (faceOnly) "Do not change the body below the neck." else ""}
            Strictly preserve the person's identity: same face shape proportions, eyes, eyebrows, nose, lips, teeth, expression, age, skin tone, skin texture, freckles, moles, tattoos and hair.
            Keep everything else identical: same pose, camera angle, framing, crop, background, lighting, shadows and colors. Background lines (doors, tiles, edges) must stay straight and undistorted.
            Keep the same clothes; let them fit and drape naturally over the new body shape, with realistic folds.
            Do not beautify, do not smooth or retouch skin, do not change height, muscle tone or posture, do not add or remove objects or people.
            Output a single photorealistic image with the same aspect ratio, as if it were the original camera photo.
        """.trimIndent().lines().filter { it.isNotBlank() }.joinToString("\n")
    }

    /** Proporção suportada mais próxima da foto. */
    fun closestAspect(width: Int, height: Int): String {
        val r = width.toFloat() / height
        val options = listOf(
            "1:1" to 1f, "3:4" to 0.75f, "4:3" to 4f / 3, "2:3" to 2f / 3, "3:2" to 1.5f,
            "9:16" to 9f / 16, "16:9" to 16f / 9, "4:5" to 0.8f, "5:4" to 1.25f, "21:9" to 21f / 9,
        )
        return options.minBy { abs(kotlin.math.ln(it.second / r)) }.first
    }
}
