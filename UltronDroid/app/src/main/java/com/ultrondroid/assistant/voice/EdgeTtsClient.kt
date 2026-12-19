package com.ultrondroid.assistant.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class EdgeTtsException(
    val shortReason: String,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

class EdgeTtsClient(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun synthesizeToMp3File(
        text: String,
        voiceName: String = "id-ID-ArdiNeural"
    ): Result<File> = suspendCancellableCoroutine { cont ->
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            cont.resume(Result.failure(EdgeTtsException("teks kosong", "Teks TTS kosong.")))
            return@suspendCancellableCoroutine
        }

        val cleanVoiceId = sanitizeVoiceId(voiceName)
        val localeTag = cleanVoiceId.split("-").take(2).joinToString("-")
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val timestamp = currentEdgeTimestamp()
        val endpointUrl = buildEndpointUrl(requestId)

        val request = Request.Builder()
            .url(endpointUrl)
            .addHeader("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .addHeader(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"
            )
            .addHeader("Accept-Language", "en-US,en;q=0.9")
            .addHeader("Pragma", "no-cache")
            .addHeader("Cache-Control", "no-cache")
            .build()

        val audioBuffer = ByteArrayOutputStream()
        var completed = false

        val webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val configMessage = buildString {
                    append("X-Timestamp:").append(timestamp).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append("""{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""")
                }
                webSocket.send(configMessage)

                val escapedText = escapeXml(cleanText)
                val ssmlPayload =
                    "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$localeTag'>" +
                        "<voice name='$cleanVoiceId'>" +
                        "<prosody pitch='+0Hz' rate='+5%'>$escapedText</prosody>" +
                        "</voice></speak>"

                val ssmlMessage = buildString {
                    append("X-RequestId:").append(requestId).append("\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:").append(timestamp).append("Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssmlPayload)
                }
                webSocket.send(ssmlMessage)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val raw = bytes.toByteArray()
                val audioOffset = findAudioPayloadStart(raw)
                if (audioOffset in 0 until raw.size) {
                    audioBuffer.write(raw, audioOffset, raw.size - audioOffset)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    completed = true
                    webSocket.close(1000, "synthesis_complete")
                    val mp3Bytes = audioBuffer.toByteArray()
                    if (mp3Bytes.isEmpty()) {
                        Log.e(TAG, "Synthesis ended without audio bytes for voice=$cleanVoiceId")
                        if (cont.isActive) {
                            cont.resume(
                                Result.failure(
                                    EdgeTtsException("audio kosong", "Frame audio Edge TTS kosong.")
                                )
                            )
                        }
                        return
                    }
                    try {
                        val outFile = File(
                            context.cacheDir,
                            "ultron_edge_tts_${System.currentTimeMillis()}.mp3"
                        )
                        FileOutputStream(outFile).use { fos ->
                            fos.write(mp3Bytes)
                            fos.flush()
                            fos.fd.sync()
                        }
                        if (!outFile.exists() || outFile.length() == 0L) {
                            throw IOException("File MP3 tersimpan dengan ukuran 0 byte.")
                        }
                        if (cont.isActive) {
                            cont.resume(Result.success(outFile))
                        } else {
                            outFile.delete()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed writing MP3 to cacheDir: ${e.message}", e)
                        if (cont.isActive) {
                            cont.resume(
                                Result.failure(
                                    EdgeTtsException("cache error", e.message ?: "Gagal menyimpan MP3.", e)
                                )
                            )
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val httpMsg = response?.message.orEmpty()
                val shortReason = when {
                    httpCode != null -> "$httpCode"
                    t.message?.contains("403") == true -> "403"
                    else -> "jaringan"
                }
                Log.e(
                    TAG,
                    "WebSocket onFailure (HTTP=$httpCode $httpMsg, voice=$cleanVoiceId): ${t.message}",
                    t
                )
                if (!completed && cont.isActive) {
                    cont.resume(
                        Result.failure(
                            EdgeTtsException(
                                shortReason = shortReason,
                                message = "Edge TTS gagal ($shortReason): ${t.message ?: httpMsg}",
                                cause = t
                            )
                        )
                    )
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!completed) {
                    Log.e(TAG, "WebSocket closed before turn.end (code=$code, reason=$reason)")
                    if (cont.isActive) {
                        cont.resume(
                            Result.failure(
                                EdgeTtsException(
                                    shortReason = "$code",
                                    message = "WebSocket ditutup ($code): $reason"
                                )
                            )
                        )
                    }
                }
            }
        })

        cont.invokeOnCancellation {
            webSocket.cancel()
        }
    }

    private fun sanitizeVoiceId(raw: String): String {
        val stripped = raw.trim()
            .substringBefore(" ")
            .substringBefore("(")
            .trim()
        return if (stripped.matches(Regex("^[a-z]{2,3}-[A-Z]{2}-[A-Za-z0-9]+Neural$"))) {
            stripped
        } else {
            Log.e(TAG, "Invalid voice format '$raw', falling back to id-ID-ArdiNeural")
            "id-ID-ArdiNeural"
        }
    }

    private fun buildEndpointUrl(connectionId: String): String {
        val secMsGec = generateSecMsGec()
        return "$EDGE_WSS_BASE?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connectionId"
    }

    fun generateSecMsGec(nowMillis: Long = System.currentTimeMillis()): String {
        val unixSeconds = nowMillis / 1000.0
        val winEpochSeconds = unixSeconds + WIN_EPOCH_SECONDS
        val roundedSeconds = Math.floor(winEpochSeconds / 300.0) * 300.0
        // Convert to Long before multiplying by 10_000_000L to avoid Double precision loss
        val ticks100Ns = roundedSeconds.toLong() * 10_000_000L
        val strToHash = "$ticks100Ns$TRUSTED_CLIENT_TOKEN"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(strToHash.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(Locale.US, it) }
    }

    private fun findAudioPayloadStart(raw: ByteArray): Int {
        val markerIndex = indexOfBytes(raw, AUDIO_PATH_MARKER)
        if (markerIndex >= 0) {
            return markerIndex + AUDIO_PATH_MARKER.size
        }
        if (raw.size > 2) {
            val headerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
            val candidate = 2 + headerLen
            if (candidate in 2 until raw.size) {
                return candidate
            }
        }
        return -1
    }

    private fun indexOfBytes(data: ByteArray, pattern: ByteArray): Int {
        if (pattern.isEmpty() || data.size < pattern.size) return -1
        outer@ for (i in 0..data.size - pattern.size) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun currentEdgeTimestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(System.currentTimeMillis())
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    companion object {
        private const val TAG = "EdgeTTS"
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val SEC_MS_GEC_VERSION = "1-130.0.2849.68"
        private const val WIN_EPOCH_SECONDS = 11644473600.0
        private const val EDGE_WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        private val AUDIO_PATH_MARKER = "Path:audio\r\n".toByteArray(Charsets.US_ASCII)
    }
}
