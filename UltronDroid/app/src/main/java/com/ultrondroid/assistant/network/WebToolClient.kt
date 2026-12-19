package com.ultrondroid.assistant.network

import android.util.Log
import com.ultrondroid.assistant.data.PrefsManager
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class ToolExecutionResult(
    val source: String,
    val data: String
)

class WebToolClient(private val prefs: PrefsManager) {

    private val localClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val remoteClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun checkHealth(): Result<String> {
        val baseUrl = prefs.getEdgeTtsBridgeUrl()
        val url = "$baseUrl/health"
        val request = try {
            Request.Builder()
                .url(url)
                .addHeader("Accept", "application/json, text/plain")
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return Result.failure(IOException("URL bridge tidak valid: $baseUrl"))
        }

        return executeGet(localClient, request).map { body ->
            val trimmed = body.trim()
            if (trimmed.isEmpty()) "OK" else trimmed.take(120)
        }
    }

    suspend fun getWeather(cityQuery: String): Result<ToolExecutionResult> {
        val cleanCity = cityQuery.trim().trim('?', '.', ',', '!', '"', '\'').ifEmpty { DEFAULT_CITY }
        val encodedCityParam = URLEncoder.encode(cleanCity, "UTF-8")
        val encodedCityPath = encodedCityParam.replace("+", "%20")

        // 1. Primary: Termux Python bridge GET <baseUrl>/weather?city=<kota>
        val baseUrl = prefs.getEdgeTtsBridgeUrl()
        val localWeatherUrl = "$baseUrl/weather?city=$encodedCityParam"
        val localRequest = try {
            Request.Builder()
                .url(localWeatherUrl)
                .addHeader("Accept", "application/json, text/plain")
                .get()
                .build()
        } catch (_: IllegalArgumentException) {
            null
        }

        if (localRequest != null) {
            val localResult = executeGet(localClient, localRequest)
            localResult.getOrNull()?.let { rawBody ->
                val parsedLocal = formatLocalWeatherBody(rawBody)
                if (parsedLocal.isNotBlank()) {
                    return Result.success(
                        ToolExecutionResult(
                            source = "termux-bridge-weather",
                            data = parsedLocal.take(MAX_TOOL_DATA_CHARS)
                        )
                    )
                }
            }
            localResult.exceptionOrNull()?.let { err ->
                Log.w(TAG, "Bridge /weather gagal ($localWeatherUrl): ${err.message}, fallback ke wttr.in.")
            }
        }

        // 2. Fallback: direct wttr.in request
        val wttrUrl = "https://wttr.in/$encodedCityPath?format=3&lang=id"
        val wttrRequest = Request.Builder()
            .url(wttrUrl)
            .addHeader("User-Agent", "curl/8.0.0")
            .addHeader("Accept-Language", "id-ID,id;q=0.9,en;q=0.8")
            .get()
            .build()

        return executeGet(remoteClient, wttrRequest).mapCatching { body ->
            val trimmed = body.trim()
            if (trimmed.isEmpty() || trimmed.contains("Unknown location", ignoreCase = true)) {
                throw IOException("Lokasi cuaca '$cleanCity' tidak ditemukan.")
            }
            ToolExecutionResult(
                source = "wttr.in",
                data = trimmed.take(MAX_TOOL_DATA_CHARS)
            )
        }
    }

    suspend fun webSearch(query: String): Result<ToolExecutionResult> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return Result.failure(IllegalArgumentException("Query pencarian kosong."))
        }
        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")

        // 1. Primary: Termux Python bridge GET <baseUrl>/search?q=<query>
        val baseUrl = prefs.getEdgeTtsBridgeUrl()
        val localSearchUrl = "$baseUrl/search?q=$encodedQuery"
        val localRequest = try {
            Request.Builder()
                .url(localSearchUrl)
                .addHeader("Accept", "application/json, text/plain")
                .get()
                .build()
        } catch (_: IllegalArgumentException) {
            null
        }

        if (localRequest != null) {
            val localResult = executeGet(localClient, localRequest)
            localResult.getOrNull()?.let { rawBody ->
                val parsedLocal = formatLocalSearchBody(rawBody)
                if (parsedLocal.isNotBlank()) {
                    return Result.success(
                        ToolExecutionResult(
                            source = "termux-bridge-search",
                            data = parsedLocal.take(MAX_TOOL_DATA_CHARS)
                        )
                    )
                }
            }
            localResult.exceptionOrNull()?.let { err ->
                Log.w(TAG, "Bridge /search gagal ($localSearchUrl): ${err.message}, fallback ke DuckDuckGo.")
            }
        }

        // 2. Fallback: DuckDuckGo Instant Answer API
        val ddgUrl = "https://api.duckduckgo.com/?q=$encodedQuery&format=json&no_html=1"
        val ddgRequest = Request.Builder()
            .url(ddgUrl)
            .addHeader("User-Agent", "UltronDroid/1.0")
            .addHeader("Accept", "application/json")
            .get()
            .build()

        return executeGet(remoteClient, ddgRequest).mapCatching { body ->
            val formatted = formatDuckDuckGoJson(body, cleanQuery)
            if (formatted.isBlank()) {
                throw IOException("Tidak ada hasil pencarian untuk '$cleanQuery'.")
            }
            ToolExecutionResult(
                source = "duckduckgo",
                data = formatted.take(MAX_TOOL_DATA_CHARS)
            )
        }
    }

    private fun formatLocalWeatherBody(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("{")) return trimmed
        return try {
            val json = JSONObject(trimmed)
            listOf("weather", "summary", "text", "result", "data")
                .firstNotNullOfOrNull { key -> json.optString(key).takeIf { it.isNotBlank() } }
                ?: trimmed
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun formatLocalSearchBody(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return trimmed
        }

        return try {
            val json = JSONObject(trimmed)
            val parts = mutableListOf<String>()

            json.optString("answer").takeIf { it.isNotBlank() }?.let { parts.add(it) }
            json.optString("summary").takeIf { it.isNotBlank() }?.let { parts.add(it) }

            val resultsArray = json.optJSONArray("results")
            if (resultsArray != null) {
                val limit = minOf(resultsArray.length(), 5)
                for (i in 0 until limit) {
                    val item = resultsArray.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim()
                    val snippet = item.optString("snippet").ifBlank {
                        item.optString("body").ifBlank { item.optString("description") }
                    }.trim()
                    val line = listOf(title, snippet).filter { it.isNotBlank() }.joinToString(": ")
                    if (line.isNotBlank()) parts.add(line)
                }
            }

            if (parts.isEmpty()) trimmed else parts.joinToString("\n")
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun formatDuckDuckGoJson(body: String, fallbackQuery: String): String {
        return try {
            val json = JSONObject(body)
            val parts = mutableListOf<String>()

            val heading = json.optString("Heading").trim()
            val abstractText = json.optString("AbstractText").trim()
            val answer = json.optString("Answer").trim()

            if (answer.isNotBlank()) parts.add("Jawaban langsung: $answer")
            if (heading.isNotBlank() && abstractText.isNotBlank()) {
                parts.add("$heading: $abstractText")
            } else if (abstractText.isNotBlank()) {
                parts.add(abstractText)
            }

            val related = json.optJSONArray("RelatedTopics")
            if (related != null && parts.size < 4) {
                var added = 0
                for (i in 0 until related.length()) {
                    if (added >= 4) break
                    val obj = related.optJSONObject(i) ?: continue
                    val text = obj.optString("Text").trim()
                    if (text.isNotBlank()) {
                        parts.add(text)
                        added++
                    } else {
                        val subTopics = obj.optJSONArray("Topics") ?: continue
                        for (j in 0 until subTopics.length()) {
                            if (added >= 4) break
                            val subText = subTopics.optJSONObject(j)?.optString("Text")?.trim().orEmpty()
                            if (subText.isNotBlank()) {
                                parts.add(subText)
                                added++
                            }
                        }
                    }
                }
            }

            if (parts.isEmpty()) {
                "DuckDuckGo tidak menemukan ringkasan instan untuk '$fallbackQuery'."
            } else {
                parts.joinToString("\n")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gagal parse JSON DuckDuckGo: ${e.message}", e)
            ""
        }
    }

    private suspend fun executeGet(client: OkHttpClient, request: Request): Result<String> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resume(Result.failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            if (cont.isActive) {
                                cont.resume(Result.failure(IOException("HTTP ${res.code} dari ${request.url.host}")))
                            }
                            return
                        }
                        val body = try {
                            res.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (cont.isActive) cont.resume(Result.failure(e))
                            return
                        }
                        if (cont.isActive) {
                            cont.resume(Result.success(body))
                        }
                    }
                }
            })
        }

    companion object {
        private const val TAG = "WebToolClient"
        const val DEFAULT_CITY = "Palembang"
        private const val MAX_TOOL_DATA_CHARS = 2200
    }
}
