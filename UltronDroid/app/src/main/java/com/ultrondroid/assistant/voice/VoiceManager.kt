package com.ultrondroid.assistant.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.ultrondroid.assistant.data.EdgeTtsVoice
import com.ultrondroid.assistant.data.LanguageMode
import com.ultrondroid.assistant.data.PrefsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class VoiceManager(
    private val context: Context,
    private val prefs: PrefsManager
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val bridgeHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var activeBridgeCall: Call? = null
    private var mediaPlayer: MediaPlayer? = null
    private var activeTempAudioFile: File? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private var activeSpeechCallback: ((Result<String>) -> Unit)? = null
    private var activeTtsDoneCallback: (() -> Unit)? = null

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true
                tts?.setPitch(0.85f)
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        dispatchTtsDoneOnMain()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        dispatchTtsDoneOnMain()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        dispatchTtsDoneOnMain()
                    }
                })
            }
        }
    }

    private fun dispatchTtsDoneOnMain() {
        mainHandler.post {
            val cb = activeTtsDoneCallback
            activeTtsDoneCallback = null
            cb?.invoke()
        }
    }

    fun startListening(onResult: (Result<String>) -> Unit) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onResult(Result.failure(IllegalStateException("SpeechRecognizer tidak tersedia di perangkat ini.")))
                return@post
            }

            activeSpeechCallback = onResult
            destroyRecognizerInternal()

            val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            speechRecognizer = recognizer

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    val cb = activeSpeechCallback
                    activeSpeechCallback = null
                    destroyRecognizerInternal()
                    cb?.invoke(Result.failure(IllegalStateException(mapSpeechError(error))))
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spokenText = matches?.firstOrNull()?.trim().orEmpty()
                    val cb = activeSpeechCallback
                    activeSpeechCallback = null
                    destroyRecognizerInternal()
                    if (spokenText.isEmpty()) {
                        cb?.invoke(Result.failure(IllegalStateException("Tidak ada suara yang dikenali.")))
                    } else {
                        cb?.invoke(Result.success(spokenText))
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val languageTag = resolveSttLanguageTag()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            recognizer.startListening(intent)
        }
    }

    fun speak(
        text: String,
        overrideVoiceId: String? = null,
        onSpeechFinished: () -> Unit
    ) {
        mainHandler.post {
            val cleanText = text.trim()
            if (cleanText.isEmpty()) {
                onSpeechFinished()
                return@post
            }

            stopPlaybackInternal()

            if (prefs.isEdgeTtsBridgeEnabled()) {
                val baseUrl = PrefsManager.normalizeBridgeBaseUrl(prefs.getEdgeTtsBridgeUrl())
                val resolvedVoiceId = if (!overrideVoiceId.isNullOrBlank()) {
                    PrefsManager.sanitizeVoiceId(overrideVoiceId)
                } else {
                    val selectedVoiceId = PrefsManager.sanitizeVoiceId(prefs.getVoiceId())
                    resolveVoiceIdForText(cleanText, selectedVoiceId)
                }
                speakViaEdgeTtsBridge(baseUrl, resolvedVoiceId, cleanText, onSpeechFinished)
            } else {
                _ttsStatusFlow.value = "Menggunakan TTS perangkat"
                speakWithAndroidTts(cleanText, onSpeechFinished)
            }
        }
    }

    private fun resolveVoiceIdForText(text: String, selectedVoiceId: String): String {
        val detectedLang = detectTextLanguage(text)
        return when (detectedLang) {
            DetectedLanguage.INDONESIAN -> {
                if (selectedVoiceId.startsWith("en-US-", ignoreCase = true)) {
                    EdgeTtsVoice.ARDI_ID.voiceId
                } else {
                    selectedVoiceId
                }
            }
            DetectedLanguage.ENGLISH -> EdgeTtsVoice.ANDREW_US.voiceId
            DetectedLanguage.UNKNOWN -> selectedVoiceId
        }
    }

    private fun speakViaEdgeTtsBridge(
        baseUrl: String,
        voiceId: String,
        text: String,
        onSpeechFinished: () -> Unit
    ) {
        val ttsEndpoint = "$baseUrl/tts"
        val requestUrl = try {
            val encodedText = URLEncoder.encode(text, "UTF-8")
            val encodedVoice = URLEncoder.encode(voiceId, "UTF-8")
            "$ttsEndpoint?text=$encodedText&voice=$encodedVoice"
        } catch (e: Exception) {
            Log.e(TAG, "Gagal menyusun URL Edge TTS Bridge: ${e.message}", e)
            _ttsStatusFlow.value = "Bridge URL tidak valid, pakai TTS perangkat"
            speakWithAndroidTts(text, onSpeechFinished)
            return
        }

        val request = try {
            Request.Builder()
                .url(requestUrl)
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "URL Edge TTS Bridge invalid ($requestUrl): ${e.message}", e)
            _ttsStatusFlow.value = "Bridge URL tidak valid, pakai TTS perangkat"
            speakWithAndroidTts(text, onSpeechFinished)
            return
        }

        _ttsStatusFlow.value = "Menghubungi Edge TTS Bridge ($voiceId)..."

        val call = bridgeHttpClient.newCall(request)
        activeBridgeCall = call

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) {
                    mainHandler.post {
                        if (activeBridgeCall === call) activeBridgeCall = null
                    }
                    return
                }
                val reason = when (e) {
                    is SocketTimeoutException -> "timeout"
                    is UnknownHostException -> "host tidak ditemukan"
                    else -> "offline/error"
                }
                Log.e(TAG, "Edge TTS Bridge request failed ($reason) url=$ttsEndpoint: ${e.message}", e)
                mainHandler.post {
                    if (activeBridgeCall !== call) return@post
                    activeBridgeCall = null
                    _ttsStatusFlow.value = "Bridge $reason, pakai TTS perangkat"
                    speakWithAndroidTts(text, onSpeechFinished)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    if (call.isCanceled()) {
                        mainHandler.post {
                            if (activeBridgeCall === call) activeBridgeCall = null
                        }
                        return
                    }

                    if (res.code != 200) {
                        Log.e(TAG, "Edge TTS Bridge HTTP ${res.code} url=$ttsEndpoint")
                        mainHandler.post {
                            if (activeBridgeCall !== call) return@post
                            activeBridgeCall = null
                            _ttsStatusFlow.value = "Bridge offline/error (HTTP ${res.code}), pakai TTS perangkat"
                            speakWithAndroidTts(text, onSpeechFinished)
                        }
                        return
                    }

                    val mp3Bytes = try {
                        res.body?.bytes()
                    } catch (e: IOException) {
                        Log.e(TAG, "Gagal membaca body MP3 dari bridge: ${e.message}", e)
                        null
                    }

                    if (mp3Bytes == null || mp3Bytes.isEmpty()) {
                        Log.e(TAG, "Edge TTS Bridge mengembalikan body MP3 kosong.")
                        mainHandler.post {
                            if (activeBridgeCall !== call) return@post
                            activeBridgeCall = null
                            _ttsStatusFlow.value = "Bridge audio kosong, pakai TTS perangkat"
                            speakWithAndroidTts(text, onSpeechFinished)
                        }
                        return
                    }

                    val tempFile = File(context.cacheDir, OUTPUT_MP3_FILENAME)
                    val writeError = try {
                        tempFile.writeBytes(mp3Bytes)
                        null
                    } catch (e: IOException) {
                        Log.e(TAG, "Gagal menulis file MP3 sementara: ${e.message}", e)
                        e
                    }

                    mainHandler.post {
                        if (activeBridgeCall !== call) {
                            tempFile.delete()
                            return@post
                        }
                        activeBridgeCall = null

                        if (writeError != null || !tempFile.exists() || tempFile.length() == 0L) {
                            _ttsStatusFlow.value = "Bridge gagal simpan audio, pakai TTS perangkat"
                            speakWithAndroidTts(text, onSpeechFinished)
                        } else {
                            _ttsStatusFlow.value = "Edge TTS Bridge berhasil ($voiceId)"
                            playMp3File(tempFile, text, onSpeechFinished)
                        }
                    }
                }
            }
        })
    }

    private fun playMp3File(mp3File: File, fallbackText: String, onSpeechFinished: () -> Unit) {
        releaseMediaPlayerInternal(deleteTempFile = false)
        activeTempAudioFile = mp3File
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(mp3File.absolutePath)
                setOnCompletionListener {
                    mainHandler.post {
                        releaseMediaPlayerInternal(deleteTempFile = true)
                        onSpeechFinished()
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaPlayer error what=$what extra=$extra file=${mp3File.name}")
                    mainHandler.post {
                        _ttsStatusFlow.value = "Bridge audio error ($what/$extra), pakai TTS perangkat"
                        releaseMediaPlayerInternal(deleteTempFile = true)
                        speakWithAndroidTts(fallbackText, onSpeechFinished)
                    }
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
        } catch (e: Exception) {
            Log.e(TAG, "MediaPlayer prepare/start failed: ${e.message}", e)
            _ttsStatusFlow.value = "Bridge audio gagal diputar, pakai TTS perangkat"
            releaseMediaPlayerInternal(deleteTempFile = true)
            speakWithAndroidTts(fallbackText, onSpeechFinished)
        }
    }

    private fun speakWithAndroidTts(text: String, onSpeechFinished: () -> Unit) {
        val engine = tts
        if (!isTtsReady || engine == null || text.isBlank()) {
            mainHandler.post { onSpeechFinished() }
            return
        }

        val locale = resolveTtsLocaleForText(text)
        val langStatus = engine.setLanguage(locale)
        if (langStatus == TextToSpeech.LANG_MISSING_DATA || langStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.language = Locale.getDefault()
        }

        selectPreferredMaleVoice(engine, locale)
        engine.setPitch(0.85f)
        engine.setSpeechRate(1.05f)

        activeTtsDoneCallback = onSpeechFinished
        val utteranceId = UUID.randomUUID().toString()
        val enqueueStatus = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (enqueueStatus == TextToSpeech.ERROR) {
            Log.e(TAG, "Android TextToSpeech.speak gagal untuk teks.")
            dispatchTtsDoneOnMain()
        }
    }

    private fun selectPreferredMaleVoice(engine: TextToSpeech, targetLocale: Locale) {
        try {
            val available = engine.voices?.filter { voice ->
                voice.locale.language.equals(targetLocale.language, ignoreCase = true)
            }.orEmpty()
            if (available.isEmpty()) return

            val maleHints = listOf("male", "ardi", "david", "daniel", "mark", "alex", "andrew", "iom", "iob", "-idd", "-ide")
            val preferred = available.firstOrNull { voice ->
                val lowerName = voice.name.lowercase(Locale.ROOT)
                val features = voice.features?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
                maleHints.any { hint -> lowerName.contains(hint) || features.contains(hint) }
            } ?: available.firstOrNull { !it.isNetworkConnectionRequired } ?: available.first()

            engine.voice = preferred
        } catch (_: Exception) {
            // Keep default engine voice if vendor TTS denies voice enumeration
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            stopPlaybackInternal()
        }
    }

    fun release() {
        mainHandler.post {
            stopPlaybackInternal()
            destroyRecognizerInternal()
            tts?.shutdown()
            tts = null
            isTtsReady = false
        }
    }

    private fun stopPlaybackInternal() {
        activeBridgeCall?.cancel()
        activeBridgeCall = null
        releaseMediaPlayerInternal(deleteTempFile = true)
        tts?.stop()
        activeTtsDoneCallback = null
    }

    private fun releaseMediaPlayerInternal(deleteTempFile: Boolean) {
        try {
            mediaPlayer?.apply {
                if (isPlaying) stop()
                reset()
                release()
            }
        } catch (_: Exception) {
            // Ignore player cleanup errors
        } finally {
            mediaPlayer = null
        }
        if (deleteTempFile) {
            activeTempAudioFile?.delete()
            activeTempAudioFile = null
        }
    }

    private fun destroyRecognizerInternal() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // Ignore cleanup errors
        } finally {
            speechRecognizer = null
        }
    }

    private fun resolveSttLanguageTag(): String {
        return when (prefs.getLanguageMode()) {
            LanguageMode.AUTO -> Locale.getDefault().toLanguageTag()
            LanguageMode.ID_ID -> "id-ID"
            LanguageMode.EN_US -> "en-US"
        }
    }

    private fun resolveTtsLocaleForText(text: String): Locale {
        return when (prefs.getLanguageMode()) {
            LanguageMode.ID_ID -> Locale("id", "ID")
            LanguageMode.EN_US -> Locale.US
            LanguageMode.AUTO -> when (detectTextLanguage(text)) {
                DetectedLanguage.INDONESIAN -> Locale("id", "ID")
                DetectedLanguage.ENGLISH -> Locale.US
                DetectedLanguage.UNKNOWN -> Locale.getDefault()
            }
        }
    }

    private fun detectTextLanguage(text: String): DetectedLanguage {
        val padded = " ${text.lowercase(Locale.ROOT).replace(Regex("[^a-z\\s]"), " ")} "
        val idWords = listOf(
            " yang ", " dan ", " di ", " ke ", " dari ", " untuk ", " dengan ",
            " saya ", " aku ", " kamu ", " anda ", " ini ", " itu ", " ada ",
            " tidak ", " belum ", " sudah ", " lagi ", " bisa ", " mau ",
            " sekarang ", " hari ", " cuaca ", " suhu ", " hujan ", " pukul ",
            " berhasil ", " gagal ", " pesan ", " balasan ", " pengingat ",
            " membuka ", " mencari ", " layar ", " siap ", " baik ", " oke "
        )
        val enWords = listOf(
            " the ", " and ", " is ", " are ", " was ", " were ", " to ",
            " of ", " for ", " with ", " you ", " your ", " this ", " that ",
            " have ", " not ", " currently ", " today ", " weather ", " reminder ",
            " opened ", " message ", " reply ", " screen ", " volume ", " ready ",
            " online ", " bridge ", " neural ", " voice ", " searching ",
            " yes ", " sir ", " here "
        )
        val idScore = idWords.count { padded.contains(it) }
        val enScore = enWords.count { padded.contains(it) }
        return when {
            idScore > enScore -> DetectedLanguage.INDONESIAN
            enScore > idScore -> DetectedLanguage.ENGLISH
            else -> DetectedLanguage.UNKNOWN
        }
    }

    private fun mapSpeechError(errorCode: Int): String {
        return when (errorCode) {
            SpeechRecognizer.ERROR_AUDIO -> "Kesalahan perekaman audio."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Izin mikrofon ditolak."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Jaringan STT bermasalah."
            SpeechRecognizer.ERROR_NO_MATCH -> "Ucapan tidak cocok."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Waktu mendengarkan habis."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer sedang sibuk."
            else -> "Gagal mengenali suara ($errorCode)."
        }
    }

    private enum class DetectedLanguage {
        INDONESIAN,
        ENGLISH,
        UNKNOWN
    }

    companion object {
        private const val TAG = "EdgeTTSBridge"
        private const val OUTPUT_MP3_FILENAME = "edge_tts_output.mp3"

        private val _ttsStatusFlow = MutableStateFlow<String?>(null)
        val ttsStatusFlow: StateFlow<String?> = _ttsStatusFlow.asStateFlow()
    }
}
