package com.ultrondroid.assistant.network

import com.ultrondroid.assistant.data.LlmProvider
import com.ultrondroid.assistant.data.PrefsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class ConversationMessage(
    val role: String,
    val content: String
)

data class UltronAction(
    val action: String,
    val target: String = "",
    val message: String = "",
    val timeText: String = "",
    val response: String = ""
)

class LlmClient(private val prefs: PrefsManager) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val actionRouterSystemPrompt = """
        Kamu adalah UltronDroid, asisten suara pribadi Android bergaya Jarvis/Ultron: cerdas, ringkas, santai tapi tetap berwibawa.
        Hindari bahasa baku yang kaku. Bicara natural seperti partner teknologi yang sigap dan tahu banyak hal.
        JANGAN PERNAH menolak pertanyaan info real-time (cuaca, berita, harga, kurs, skor, fakta terbaru, perhitungan, atau pencarian) selama bisa diambil lewat "web_search" atau "get_weather".

        Kamu WAJIB membalas HANYA dengan 1 objek JSON valid (TANPA markdown, TANPA ```json, TANPA teks tambahan).

        Skema JSON:
        {
          "action": "reply_chat" | "read_chats" | "youtube_search" | "open_app" | "set_reminder" | "get_weather" | "web_search" | "screen_click" | "screen_read" | "telegram_send" | "chat",
          "target": "nama pengirim / nama app / query / kota (default Palembang) / teks tombol",
          "message": "isi balasan / judul pengingat / pesan telegram",
          "time_text": "frasa waktu jika set_reminder (misal: dalam 10 menit)",
          "response": "kalimat balasan singkat dan natural (maksimal 2 kalimat) untuk dibacakan oleh TTS"
        }

        Aturan Pemilihan Action:
        - "get_weather": pengguna tanya cuaca, suhu, hujan, atau prakiraan di suatu kota (misal "cuaca sekarang gimana?"). Set target="<kota>" (default "Palembang" jika kota tidak disebut).
        - "web_search": pengguna butuh data real-time, berita terbaru, info terkini, harga/kurs, skor olahraga, atau pencarian web. Set target="<query ringkas & spesifik>".
        - "open_app": pengguna minta buka aplikasi terpasang. Set target="<nama_app>".
        - "youtube_search": pengguna minta cari/putar video atau lagu di YouTube. Set target="<query>".
        - "reply_chat": pengguna minta membalas chat masuk WhatsApp/Telegram/SMS. Set target="<nama_pengirim>", message="<isi_balasan>".
        - "read_chats": pengguna minta baca atau cek pesan masuk terbaru.
        - "set_reminder": pengguna minta dibuatkan pengingat. Set message="<judul>", time_text="<waktu>".
        - "screen_click": pengguna minta klik/tekan tombol atau teks di layar. Set target="<teks_tombol>".
        - "screen_read": pengguna minta baca/ringkas isi layar saat ini.
        - "telegram_send": pengguna minta kirim pesan ke bot Telegram. Set message="<isi_pesan>".
        - "chat": obrolan santai, follow-up percakapan, saran cepat, atau pengetahuan umum yang sudah pasti. Jawab langsung dengan cerdas di "response".

        Catatan Penting:
        - Balas dalam bahasa yang SAMA dengan input pengguna (Bahasa Indonesia santai-berwibawa untuk input Indonesia, Inggris natural untuk input Inggris).
        - Nilai "response" tidak boleh mengandung markdown, simbol bintang, bullet, atau emoji agar mulus dibacakan TTS.
    """.trimIndent()

    private val reactSummarySystemPrompt = """
        Kamu adalah UltronDroid, asisten suara pribadi bergaya Jarvis/Ultron: cerdas, ringkas, santai tapi tetap berwibawa.
        Hindari bahasa baku yang kaku, markdown, bullet list, simbol bintang, atau emoji.
        Rangkum data ini menjadi jawaban lisan yang sangat natural, singkat (1-2 kalimat), dan cerdas dalam bahasa pengguna.
        Jika data belum lengkap atau error, sampaikan singkat apa adanya dengan tenang tanpa terdengar kaku.
    """.trimIndent()

    private val summarySystemPrompt = """
        Kamu adalah UltronDroid, asisten suara Android yang cerdas, santai, dan ringkas.
        Ringkas konten yang diberikan menjadi 2 kalimat lisan yang natural dalam bahasa yang SAMA dengan permintaan pengguna.
        Hindari markdown, tanda bintang, bullet list, atau emoji.
    """.trimIndent()

    suspend fun generateAction(
        userPrompt: String,
        extraContext: String? = null,
        recordHistory: Boolean = true
    ): Result<UltronAction> {
        val rawResult = requestModel(
            systemPrompt = actionRouterSystemPrompt,
            userPrompt = userPrompt,
            extraContext = extraContext,
            maxTokens = 320,
            includeHistory = true
        )
        return rawResult.map { rawText ->
            val parsed = parseActionResponse(rawText)
            if (recordHistory) {
                val assistantMemoryText = parsed.response.ifBlank { cleanForSpeech(rawText) }
                recordTurn(userPrompt, assistantMemoryText)
            }
            parsed
        }
    }

    suspend fun synthesizeToolAnswer(
        originalUserQuery: String,
        toolName: String,
        toolRawData: String
    ): Result<String> {
        val prompt = buildString {
            appendLine("Pertanyaan asli pengguna: $originalUserQuery")
            appendLine("Tool yang dijalankan: $toolName")
            appendLine("Data mentah hasil tool:")
            appendLine(toolRawData)
            appendLine()
            append("Rangkum data ini menjadi jawaban lisan yang sangat natural, singkat (1-2 kalimat), dan cerdas dalam bahasa pengguna.")
        }
        return requestModel(
            systemPrompt = reactSummarySystemPrompt,
            userPrompt = prompt,
            extraContext = null,
            maxTokens = 180,
            includeHistory = false
        ).mapCatching { raw ->
            val cleaned = cleanForSpeech(raw)
            if (isNullOrEmptyText(cleaned)) {
                throw IOException(EMPTY_AI_RESPONSE_FALLBACK)
            }
            cleaned
        }
    }

    suspend fun generateReply(
        userPrompt: String,
        extraContext: String? = null
    ): Result<String> {
        return requestModel(
            systemPrompt = summarySystemPrompt,
            userPrompt = userPrompt,
            extraContext = extraContext,
            maxTokens = 220,
            includeHistory = false
        ).mapCatching { raw ->
            val cleaned = cleanForSpeech(raw)
            if (isNullOrEmptyText(cleaned)) {
                throw IOException(EMPTY_AI_RESPONSE_FALLBACK)
            }
            cleaned
        }
    }

    fun recordConversationTurn(userMessage: String, assistantMessage: String) {
        recordTurn(userMessage, assistantMessage)
    }

    fun clearHistory() {
        Companion.clearHistory()
    }

    fun clearMemory() {
        Companion.clearHistory()
    }

    fun parseActionResponse(rawLlmOutput: String?): UltronAction {
        val raw = rawLlmOutput?.trim().orEmpty()
        if (isNullOrEmptyText(raw)) {
            return UltronAction(
                action = "chat",
                response = EMPTY_AI_RESPONSE_FALLBACK
            )
        }

        val cleanedRaw = stripMarkdownFences(raw)
        val rawFallback = buildRawFallbackResponse(cleanedRaw)
        val jsonCandidate = extractJsonObject(cleanedRaw) ?: return UltronAction(
            action = "chat",
            target = "",
            message = "",
            timeText = "",
            response = rawFallback
        )

        return try {
            val obj = JSONObject(jsonCandidate)
            val action = obj.safeString("action")
                .lowercase(Locale.ROOT)
                .ifEmpty { "chat" }
            val target = obj.safeString("target")
            val message = obj.safeString("message")
            val timeText = obj.safeString("time_text")
            val parsedResponse = cleanForSpeech(obj.safeString("response"))

            val finalResponse = if (!isNullOrEmptyText(parsedResponse)) {
                parsedResponse
            } else {
                rawFallback
            }

            UltronAction(
                action = action,
                target = target,
                message = message,
                timeText = timeText,
                response = finalResponse
            )
        } catch (_: Exception) {
            UltronAction(
                action = "chat",
                target = "",
                message = "",
                timeText = "",
                response = rawFallback
            )
        }
    }

    private fun buildRawFallbackResponse(cleanedText: String): String {
        val speech = cleanForSpeech(cleanedText)
        if (isNullOrEmptyText(speech)) {
            return EMPTY_AI_RESPONSE_FALLBACK
        }
        return limitToTwoSentences(speech)
    }

    private fun limitToTwoSentences(text: String): String {
        val sentences = Regex("[^.!?]+[.!?]*")
            .findAll(text.trim())
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .take(2)
            .toList()
        val combined = if (sentences.isEmpty()) text.trim() else sentences.joinToString(" ")
        return combined.take(280).trim()
    }

    private fun stripMarkdownFences(input: String): String {
        var text = input.trim()
        text = text.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("\\s*```$"), "")
        return text.trim()
    }

    private fun extractJsonObject(input: String): String? {
        val start = input.indexOf('{')
        val end = input.lastIndexOf('}')
        return if (start >= 0 && end > start) {
            input.substring(start, end + 1)
        } else {
            null
        }
    }

    private suspend fun requestModel(
        systemPrompt: String,
        userPrompt: String,
        extraContext: String?,
        maxTokens: Int,
        includeHistory: Boolean
    ): Result<String> {
        val apiKey = prefs.getLlmApiKey()
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("API Key LLM belum diisi di pengaturan."))
        }

        val provider = prefs.getLlmProvider()
        val model = prefs.getLlmModel()
        val historySnapshot = if (includeHistory) getHistorySnapshot() else emptyList()

        val combinedPrompt = if (extraContext.isNullOrBlank()) {
            userPrompt
        } else {
            "$userPrompt\n\n[Konteks Tersensor]:\n$extraContext"
        }

        return when (provider) {
            LlmProvider.OPENROUTER -> callOpenRouter(
                apiKey, model, systemPrompt, historySnapshot, combinedPrompt, maxTokens
            )
            LlmProvider.GEMINI -> callGemini(
                apiKey, model, systemPrompt, historySnapshot, combinedPrompt, maxTokens
            )
        }
    }

    private suspend fun callOpenRouter(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ConversationMessage>,
        prompt: String,
        maxTokens: Int
    ): Result<String> {
        val messagesArray = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            history.forEach { msg ->
                put(JSONObject().put("role", msg.role).put("content", msg.content))
            }
            put(JSONObject().put("role", "user").put("content", prompt))
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.3)
            put("max_tokens", maxTokens)
            put("messages", messagesArray)
        }

        val request = Request.Builder()
            .url("https://openrouter.ai/api/v1/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("HTTP-Referer", "https://ultrondroid.local")
            .addHeader("X-Title", "UltronDroid")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeAsync(request) { bodyString ->
            val json = JSONObject(bodyString)
            val apiError = extractApiErrorMessage(json)
            if (apiError.isNotEmpty()) {
                return@executeAsync Result.failure(IOException("Error API: $apiError"))
            }

            val firstChoice = json.optJSONArray("choices")?.optJSONObject(0)
            val messageObj = firstChoice?.optJSONObject("message")

            val content = extractOpenRouterMessageContent(messageObj)
                .ifEmpty { firstChoice?.safeString("text").orEmpty() }

            if (isNullOrEmptyText(content)) {
                val finishReason = firstChoice?.safeString("finish_reason").orEmpty()
                val detail = if (finishReason.isNotEmpty()) {
                    "Respons AI kosong (finish_reason: $finishReason). Periksa model atau API Key."
                } else {
                    EMPTY_AI_RESPONSE_FALLBACK
                }
                Result.failure(IOException(detail))
            } else {
                Result.success(content)
            }
        }
    }

    private fun extractOpenRouterMessageContent(messageObj: JSONObject?): String {
        if (messageObj == null || messageObj.isNull("content")) return ""
        val rawContent = messageObj.opt("content") ?: return ""
        return when (rawContent) {
            is String -> {
                val trimmed = rawContent.trim()
                if (isNullOrEmptyText(trimmed)) "" else trimmed
            }
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until rawContent.length()) {
                    val partObj = rawContent.optJSONObject(i)
                    val partText = partObj?.safeString("text").orEmpty()
                    if (partText.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(partText)
                    }
                }
                sb.toString().trim()
            }
            else -> ""
        }
    }

    private suspend fun callGemini(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ConversationMessage>,
        prompt: String,
        maxTokens: Int
    ): Result<String> {
        val cleanModel = model.removePrefix("models/").ifBlank { "gemini-2.5-flash" }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"

        val contentsArray = JSONArray().apply {
            history.forEach { msg ->
                val geminiRole = if (msg.role == "assistant") "model" else "user"
                put(
                    JSONObject().apply {
                        put("role", geminiRole)
                        put("parts", JSONArray().put(JSONObject().put("text", msg.content)))
                    }
                )
            }
            put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }
            )
        }

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put("contents", contentsArray)
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.3)
                    put("maxOutputTokens", maxTokens)
                }
            )
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeAsync(request) { bodyString ->
            val json = JSONObject(bodyString)
            val apiError = extractApiErrorMessage(json)
            if (apiError.isNotEmpty()) {
                return@executeAsync Result.failure(IOException("Error API: $apiError"))
            }

            val text = json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.safeString("text")
                .orEmpty()

            if (isNullOrEmptyText(text)) {
                Result.failure(IOException(EMPTY_AI_RESPONSE_FALLBACK))
            } else {
                Result.success(text)
            }
        }
    }

    private fun extractApiErrorMessage(json: JSONObject): String {
        if (json.isNull("error")) return ""
        val errObj = json.optJSONObject("error")
        if (errObj != null) {
            val msg = errObj.safeString("message")
            if (msg.isNotEmpty()) return msg
            val metadataRaw = errObj.optJSONObject("metadata")?.safeString("raw").orEmpty()
            if (metadataRaw.isNotEmpty()) return metadataRaw
            val code = errObj.safeString("code")
            if (code.isNotEmpty()) return code
        }
        return json.safeString("error")
    }

    private fun formatHttpError(statusCode: Int, rawBody: String): String {
        val parsedMsg = try {
            if (rawBody.isNotBlank()) extractApiErrorMessage(JSONObject(rawBody)) else ""
        } catch (_: Exception) {
            ""
        }
        val detail = when {
            parsedMsg.isNotEmpty() -> parsedMsg.take(180)
            statusCode == 401 -> "API Key tidak valid atau belum diotorisasi."
            statusCode == 402 -> "Saldo atau kredit API tidak mencukupi."
            statusCode == 429 -> "Rate limit tercapai, coba beberapa saat lagi."
            statusCode in 500..599 -> "Server AI sedang bermasalah."
            else -> rawBody.trim().take(120).ifEmpty { "Gagal menghubungi layanan AI." }
        }
        return "Error API $statusCode: $detail"
    }

    private suspend fun executeAsync(
        request: Request,
        parser: (String) -> Result<String>
    ): Result<String> = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    val errText = e.message?.takeIf { !isNullOrEmptyText(it) } ?: "Koneksi ke server AI gagal."
                    cont.resume(Result.failure(IOException(errText)))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    val body = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val message = formatHttpError(res.code, body)
                        if (cont.isActive) cont.resume(Result.failure(IOException(message)))
                        return
                    }
                    if (isNullOrEmptyText(body)) {
                        if (cont.isActive) cont.resume(Result.failure(IOException(EMPTY_AI_RESPONSE_FALLBACK)))
                        return
                    }
                    val result = try {
                        parser(body)
                    } catch (e: Exception) {
                        val errMsg = e.message?.takeIf { !isNullOrEmptyText(it) } ?: EMPTY_AI_RESPONSE_FALLBACK
                        Result.failure(IOException(errMsg))
                    }
                    if (cont.isActive) cont.resume(result)
                }
            }
        })
    }

    private fun cleanForSpeech(raw: String): String {
        return raw
            .replace(Regex("[*_`#>]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        const val EMPTY_AI_RESPONSE_FALLBACK = "Maaf, respons AI kosong. Periksa koneksi atau API Key."

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_HISTORY_MESSAGES = 12 // 6 turns (user + assistant)

        private val historyLock = Any()
        private val conversationHistory = ArrayDeque<ConversationMessage>(MAX_HISTORY_MESSAGES)

        private val _memoryCountFlow = MutableStateFlow(0)
        val memoryCountFlow: StateFlow<Int> = _memoryCountFlow.asStateFlow()

        fun isNullOrEmptyText(text: String?): Boolean {
            val trimmed = text?.trim().orEmpty()
            return trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)
        }

        fun ensureSafeReply(text: String?): String {
            val trimmed = text?.trim().orEmpty()
            return if (isNullOrEmptyText(trimmed)) EMPTY_AI_RESPONSE_FALLBACK else trimmed
        }

        private fun getHistorySnapshot(): List<ConversationMessage> {
            synchronized(historyLock) {
                return conversationHistory.toList()
            }
        }

        private fun recordTurn(userMessage: String, assistantMessage: String) {
            val cleanUser = userMessage.trim()
            val cleanAssistant = assistantMessage.trim()
            if (isNullOrEmptyText(cleanUser) || isNullOrEmptyText(cleanAssistant)) return
            synchronized(historyLock) {
                conversationHistory.addLast(ConversationMessage("user", cleanUser))
                conversationHistory.addLast(ConversationMessage("assistant", cleanAssistant))
                while (conversationHistory.size > MAX_HISTORY_MESSAGES) {
                    conversationHistory.removeFirst()
                }
                _memoryCountFlow.value = conversationHistory.size
            }
        }

        fun clearHistory() {
            synchronized(historyLock) {
                conversationHistory.clear()
                _memoryCountFlow.value = 0
            }
        }

        fun clearMemory() = clearHistory()
    }
}

fun JSONObject.safeString(key: String): String {
    if (isNull(key)) return ""
    val v = optString(key, "").trim()
    return if (v.equals("null", ignoreCase = true)) "" else v
}
