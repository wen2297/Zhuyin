package com.zhuyin9grid.ime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

enum class AiProvider(val prefValue: String) {
    GEMINI("gemini"),
    OPENAI_COMPATIBLE("openai");

    companion object {
        fun fromPrefValue(value: String?): AiProvider =
            entries.firstOrNull { it.prefValue == value } ?: GEMINI
    }
}

enum class AiAction(val label: String, val instruction: String) {
    PROOFREAD(
        label = "整句校正",
        instruction = "請修正以下台灣繁體中文文字的錯別字、同音誤字與標點符號，保留原意與口氣。只回傳修正後的文字，不要附加任何說明或引號。"
    ),
    POLISH(
        label = "語氣潤飾",
        instruction = "請將以下文字潤飾為更自然流暢、得體的台灣繁體中文，保留核心語意。只回傳潤飾後的文字，不要附加任何說明或引號。"
    ),
    ZH_TO_EN(
        label = "中翻英",
        instruction = "Translate the following Traditional Chinese text into natural, idiomatic English. Return only the translated English text without explanations or quotes."
    ),
    EN_TO_ZH(
        label = "英翻中",
        instruction = "請將以下英文翻譯成自然流暢的台灣繁體中文。只回傳翻譯後的繁體中文，不要附加任何說明或引號。"
    )
}

data class AiConfig(
    val provider: AiProvider,
    val apiKey: String,
    val model: String,
    val openAiEndpoint: String
) {
    val isConfigured: Boolean
        get() = apiKey.isNotBlank() && model.isNotBlank()
}

/**
 * Lightweight on-demand AI client built on OkHttp + Coroutines.
 * Zero network activity occurs during normal typing; requests are only issued
 * when the user explicitly taps an AI toolbar action or the Settings test button.
 */
class AiAssistantClient {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun processText(
        config: AiConfig,
        action: AiAction,
        inputText: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedInput = inputText.trim()
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("請先於設定頁填入 AI API Key"))
        }
        if (trimmedInput.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("目前輸入框無可處理的文字"))
        }
        executePrompt(config, action.instruction, trimmedInput)
    }

    suspend fun testConnection(config: AiConfig): Result<String> = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("請先填入 API Key 與模型名稱"))
        }
        executePrompt(
            config = config,
            systemPrompt = "Reply with OK only.",
            userContent = "ping"
        )
    }

    private fun executePrompt(
        config: AiConfig,
        systemPrompt: String,
        userContent: String
    ): Result<String> {
        return runCatching {
            when (config.provider) {
                AiProvider.GEMINI -> callGeminiApi(config, systemPrompt, userContent)
                AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatibleApi(config, systemPrompt, userContent)
            }
        }
    }

    private fun callGeminiApi(
        config: AiConfig,
        systemPrompt: String,
        userContent: String
    ): String {
        val encodedModel = URLEncoder.encode(config.model.trim(), StandardCharsets.UTF_8.name())
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel:generateContent"

        val payload = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", userContent))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 512)
                }
            )
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", config.apiKey.trim())
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException(formatHttpError(response.code, bodyStr))
            }
            val json = JSONObject(bodyStr)
            val candidates = json.optJSONArray("candidates")
                ?: throw IllegalStateException("Gemini 未回傳候選內容")
            if (candidates.length() == 0) {
                throw IllegalStateException("Gemini 回傳空白結果")
            }
            val content = candidates.getJSONObject(0).optJSONObject("content")
            val parts = content?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    sb.append(parts.getJSONObject(i).optString("text", ""))
                }
            }
            val result = sb.toString().trim()
            if (result.isEmpty()) {
                throw IllegalStateException("Gemini 回傳空白文字")
            }
            return result
        }
    }

    private fun callOpenAiCompatibleApi(
        config: AiConfig,
        systemPrompt: String,
        userContent: String
    ): String {
        val endpoint = config.openAiEndpoint.trim().ifEmpty { DEFAULT_OPENAI_ENDPOINT }
        val payload = JSONObject().apply {
            put("model", config.model.trim())
            put("temperature", 0.2)
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
        }

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException(formatHttpError(response.code, bodyStr))
            }
            val json = JSONObject(bodyStr)
            val choices = json.optJSONArray("choices")
                ?: throw IllegalStateException("API 未回傳 choices")
            if (choices.length() == 0) {
                throw IllegalStateException("API 回傳空白結果")
            }
            val message = choices.getJSONObject(0).optJSONObject("message")
            val content = message?.optString("content", "")?.trim().orEmpty()
            if (content.isEmpty()) {
                throw IllegalStateException("API 回傳空白文字")
            }
            return content
        }
    }

    private fun formatHttpError(code: Int, body: String): String {
        val detail = runCatching {
            val errObj = JSONObject(body).optJSONObject("error")
            errObj?.optString("message")?.take(120)
        }.getOrNull()
        return when (code) {
            401, 403 -> "API Key 驗證失敗 (HTTP $code)"
            404 -> "找不到模型或端點 (HTTP 404)"
            429 -> "API 請求頻率或額度超限 (HTTP 429)"
            else -> if (!detail.isNullOrBlank()) "HTTP $code: $detail" else "API 請求失敗 (HTTP $code)"
        }
    }

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash-lite"
        const val DEFAULT_OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
