package com.lensmax.camera.core.ai.gemini

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** Erro já traduzido para mostrar ao usuário. */
class GeminiException(message: String) : Exception(message)

/**
 * Cliente REST mínimo da API Gemini (generativelanguage.googleapis.com), sem SDK extra.
 * - listImageModels: descobre quais modelos de EDIÇÃO DE IMAGEM a chave pode usar (os nomes mudam com frequência).
 * - editImage: envia foto + instrução e recebe a foto editada.
 */
object GeminiImageClient {

    private const val TAG = "Lensmax/Gemini"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"

    suspend fun listImageModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val names = mutableListOf<String>()
        var pageToken: String? = null
        do {
            val url = "$BASE/models?pageSize=1000" + (pageToken?.let { "&pageToken=$it" } ?: "")
            val json = JSONObject(request("GET", url, apiKey, null))
            val arr = json.optJSONArray("models") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val name = m.optString("name").removePrefix("models/")
                val methods = m.optJSONArray("supportedGenerationMethods")
                var gen = false
                if (methods != null) for (j in 0 until methods.length()) if (methods.getString(j) == "generateContent") gen = true
                val n = name.lowercase()
                val isImageModel = ("image" in n || "nano-banana" in n) && "imagen" !in n && "veo" !in n && "embedding" !in n
                if (gen && isImageModel) names += name
            }
            pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (pageToken != null)
        names.sortedWith(compareBy<String>({ rank(it) }, { "preview" in it }).thenByDescending { it })
    }

    /** Preferência: Nano Banana mais novo > Flash Image > Pro Image > Lite. */
    private fun rank(name: String): Int {
        val n = name.lowercase()
        return when {
            "nano-banana" in n && "lite" !in n -> 0
            "flash-image" in n && "lite" !in n -> 1
            "pro-image" in n -> 2
            "lite" in n -> 3
            else -> 4
        }
    }

    /**
     * Edita a imagem. Tenta com resolução 2K; se o modelo não aceitar o parâmetro, tenta sem.
     * @return bytes da imagem gerada (PNG/JPEG).
     */
    suspend fun editImage(apiKey: String, model: String, jpeg: ByteArray, prompt: String, aspectRatio: String): ByteArray =
        withContext(Dispatchers.IO) {
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            val attempts = listOf(
                JSONObject().put("aspectRatio", aspectRatio).put("imageSize", "2K"),
                JSONObject().put("aspectRatio", aspectRatio),
                null,
            )
            var last: GeminiHttpException? = null
            for (imageConfig in attempts) {
                val body = buildBody(prompt, b64, imageConfig)
                try {
                    return@withContext parseImage(request("POST", "$BASE/models/$model:generateContent", apiKey, body))
                } catch (e: GeminiHttpException) {
                    last = e
                    // Só repete se for parâmetro inválido (modelo não suporta imageConfig/imageSize)
                    if (e.code != 400 || "API key" in e.apiMessage || "API_KEY" in e.apiMessage) throw friendly(e)
                    Log.w(TAG, "Tentativa sem parte do imageConfig: ${e.apiMessage}")
                }
            }
            throw friendly(last ?: GeminiHttpException(0, "erro desconhecido"))
        }

    private fun buildBody(prompt: String, b64: String, imageConfig: JSONObject?): String {
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
        val gen = JSONObject().put("responseModalities", JSONArray().put("TEXT").put("IMAGE"))
        if (imageConfig != null) gen.put("imageConfig", imageConfig)
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", gen)
            .toString()
    }

    private fun parseImage(response: String): ByteArray {
        val json = JSONObject(response)
        json.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() }?.let {
            throw GeminiException("O Gemini recusou esta foto ($it). Tente outra foto ou o modo Local.")
        }
        val cands = json.optJSONArray("candidates")
        if (cands == null || cands.length() == 0) throw GeminiException("O Gemini não devolveu imagem.")
        val cand = cands.getJSONObject(0)
        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val texts = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
            val data = inline?.optString("data")
            if (!data.isNullOrEmpty()) return Base64.decode(data, Base64.DEFAULT)
            p.optString("text").takeIf { it.isNotBlank() }?.let { texts.append(it).append(' ') }
        }
        val reason = cand.optString("finishReason")
        val detail = texts.toString().trim().take(200)
        throw GeminiException(
            when {
                reason in setOf("SAFETY", "IMAGE_SAFETY", "PROHIBITED_CONTENT", "IMAGE_PROHIBITED_CONTENT") ->
                    "O Gemini bloqueou a edição por política de segurança. Tente outra foto ou o modo Local."
                detail.isNotEmpty() -> "O Gemini respondeu sem imagem: $detail"
                else -> "O Gemini não devolveu imagem (motivo: ${reason.ifBlank { "desconhecido" }})."
            }
        )
    }

    private class GeminiHttpException(val code: Int, val apiMessage: String) : IOException("HTTP $code: $apiMessage")

    private fun friendly(e: GeminiHttpException): GeminiException {
        val m = e.apiMessage
        return GeminiException(
            when {
                e.code == 400 && ("API key" in m || "API_KEY" in m) -> "Chave de API inválida."
                e.code == 403 -> "A chave não tem permissão para este modelo. Confira a chave no AI Studio."
                e.code == 429 && ("limit: 0" in m || "free_tier" in m) ->
                    "Este modelo exige faturamento ativo no Google AI Studio (o plano gratuito não cobre edição de imagem)."
                e.code == 429 -> "Limite de uso atingido. Aguarde um pouco e tente de novo."
                e.code == 404 -> "Modelo não encontrado. Toque em \"Trocar chave/modelo\" para atualizar a lista."
                e.code in 500..599 -> "Servidor do Gemini indisponível no momento. Tente de novo."
                else -> "Erro do Gemini (${e.code}): ${m.take(160)}"
            }
        )
    }

    private fun request(method: String, url: String, apiKey: String, body: String?): String {
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20_000
                readTimeout = 180_000 // geração de imagem pode levar ~30–90 s
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
        } catch (e: IOException) {
            throw GeminiException("Sem conexão com o Gemini.")
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text)
                Log.w(TAG, "HTTP $code: $msg")
                throw GeminiHttpException(code, msg)
            }
            return text
        } catch (e: GeminiHttpException) {
            throw e
        } catch (e: UnknownHostException) {
            throw GeminiException("Sem internet.")
        } catch (e: SocketTimeoutException) {
            throw GeminiException("O Gemini demorou demais para responder. Tente de novo.")
        } catch (e: IOException) {
            throw GeminiException("Falha de rede: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }
}
