package com.lensmax.camera.core.ai

import com.lensmax.camera.core.camera.CapturedFrame

/** Intensidade da IA — o governador térmico/memória (próximo passo) vai rebaixar isso em tempo real. */
enum class EnhancementLevel { OFF, LIGHT, FULL }

/**
 * Ponto de encaixe do core/ai. A implementação com LiteRT (CompiledModel, GPU/NPU com fallback para CPU)
 * entra aqui. Contrato:
 *  - roda fora da Main (o pipeline já chama em Dispatchers.Default);
 *  - recebe a foto original e devolve um JPEG aprimorado, ou `null` para "sem alteração";
 *  - deve respeitar cancelamento (checar `ensureActive()` entre tiles).
 */
fun interface ImageEnhancer {
    suspend fun enhance(frame: CapturedFrame, level: EnhancementLevel): ByteArray?
}
