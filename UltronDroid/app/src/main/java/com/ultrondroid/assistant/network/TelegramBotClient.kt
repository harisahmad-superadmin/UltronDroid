package com.ultrondroid.assistant.network

import com.ultrondroid.assistant.data.PrefsManager
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class TelegramBotClient(private val prefs: PrefsManager) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun sendMessage(
        text: String,
        overrideToken: String? = null,
        overrideChatId: String? = null
    ): Result<Unit> {
        val token = overrideToken?.trim()?.takeIf { it.isNotEmpty() } ?: prefs.getTelegramBotToken()
        val chatId = overrideChatId?.trim()?.takeIf { it.isNotEmpty() } ?: prefs.getTelegramChatId()

        if (token.isBlank() || chatId.isBlank()) {
            return Result.failure(IllegalStateException("Bot Token atau Chat ID Telegram belum dikonfigurasi."))
        }

        val url = "https://api.telegram.org/bot$token/sendMessage"
        val payload = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
        }

        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val body = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val errDesc = try {
                                JSONObject(body).optString("description")
                            } catch (_: Exception) {
                                ""
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    Result.failure(
                                        IOException(errDesc.ifBlank { "Telegram HTTP ${res.code}" })
                                    )
                                )
                            }
                            return
                        }
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }
                }
            })
        }
    }

    suspend fun pollUpdatesOnce(onAuthorizedCommand: suspend (String) -> String): Result<Int> {
        val token = prefs.getTelegramBotToken()
        val ownerChatId = prefs.getTelegramChatId()
        if (token.isBlank() || ownerChatId.isBlank()) {
            return Result.failure(IllegalStateException("Konfigurasi Telegram belum lengkap."))
        }

        val offset = prefs.getTelegramUpdateOffset()
        val url = "https://api.telegram.org/bot$token/getUpdates?offset=$offset&timeout=12&allowed_updates=[\"message\"]"

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val responseJsonResult = suspendCancellableCoroutine<Result<JSONObject>> { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val body = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            if (cont.isActive) {
                                cont.resume(Result.failure(IOException("Telegram polling HTTP ${res.code}")))
                            }
                            return
                        }
                        try {
                            if (cont.isActive) cont.resume(Result.success(JSONObject(body)))
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resume(Result.failure(e))
                        }
                    }
                }
            })
        }

        val json = responseJsonResult.getOrElse { return Result.failure(it) }
        if (!json.optBoolean("ok", false)) {
            return Result.failure(IOException(json.optString("description", "Telegram API error")))
        }

        val updates = json.optJSONArray("result") ?: return Result.success(0)
        var maxUpdateId = offset - 1
        var processedCount = 0

        for (i in 0 until updates.length()) {
            val update = updates.optJSONObject(i) ?: continue
            val updateId = update.optLong("update_id", -1L)
            if (updateId > maxUpdateId) {
                maxUpdateId = updateId
            }

            val message = update.optJSONObject("message") ?: continue
            val senderChatId = message.optJSONObject("chat")?.optLong("id")?.toString().orEmpty()
            val text = message.optString("text", "").trim()

            // Strict owner chat_id validation
            if (senderChatId != ownerChatId || text.isEmpty()) {
                continue
            }

            val reply = onAuthorizedCommand(text)
            if (reply.isNotBlank()) {
                sendMessage(reply)
                processedCount++
            }
        }

        if (maxUpdateId >= offset) {
            prefs.setTelegramUpdateOffset(maxUpdateId + 1)
        }

        return Result.success(processedCount)
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
