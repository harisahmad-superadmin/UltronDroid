package com.ultrondroid.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.ultrondroid.assistant.data.PrefsManager
import com.ultrondroid.assistant.data.WakeWordStatus
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

class WakeWordManager(
    private val context: Context,
    private val prefs: PrefsManager,
    private val onWakeWordDetected: () -> Unit,
    private val onStatusChanged: (WakeWordStatus, String?) -> Unit,
    private val onModelStatusChanged: (String, Boolean) -> Unit = { _, _ -> }
) : RecognitionListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val modelLoaderExecutor = Executors.newSingleThreadExecutor()

    private var voskModel: Model? = null
    private var recognizer: Recognizer? = null
    private var speechService: SpeechService? = null

    @Volatile
    private var isLoadingModel = false

    @Volatile
    private var isListeningActive = false

    @Volatile
    private var isPausedForHandoff = false

    @Volatile
    private var isReleased = false

    @Volatile
    private var wakeDispatchLock = false

    @Volatile
    private var lastWakeTriggerElapsedMs = 0L

    @Volatile
    private var lastUiTranscript: String = ""

    @Synchronized
    fun startListening(): Boolean {
        isReleased = false

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            emitStatus(WakeWordStatus.ERROR, "Izin mikrofon belum diberikan.")
            return false
        }

        val currentModel = voskModel
        if (currentModel == null) {
            loadModelIfNeeded(startAfterLoad = true)
            return true
        }

        return startSpeechServiceWithModel(currentModel)
    }

    @Synchronized
    fun pauseListening() {
        isPausedForHandoff = true
        wakeDispatchLock = true
        try {
            speechService?.let { service ->
                service.setPause(true)
                service.stop()
                service.shutdown()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error pausing Vosk SpeechService: ${e.message}")
        } finally {
            speechService = null
            isListeningActive = false
        }

        try {
            recognizer?.close()
        } catch (_: Exception) {
            // Ignore recognizer close errors
        } finally {
            recognizer = null
        }

        if (!isReleased) {
            emitStatus(WakeWordStatus.PAUSED, null)
        }
    }

    @Synchronized
    fun resumeListening() {
        if (isReleased) return
        if (!prefs.isWakeWordEnabled()) {
            release()
            return
        }
        isPausedForHandoff = false
        wakeDispatchLock = false
        startListening()
    }

    @Synchronized
    fun release() {
        isReleased = true
        isPausedForHandoff = false
        wakeDispatchLock = true
        isListeningActive = false

        try {
            speechService?.setPause(true)
            speechService?.stop()
            speechService?.shutdown()
        } catch (_: Exception) {
            // Ignore shutdown errors
        } finally {
            speechService = null
        }

        try {
            recognizer?.close()
        } catch (_: Exception) {
            // Ignore close errors
        } finally {
            recognizer = null
        }

        try {
            voskModel?.close()
        } catch (_: Exception) {
            // Ignore model close errors
        } finally {
            voskModel = null
        }

        emitStatus(WakeWordStatus.DISABLED, null)
    }

    private fun loadModelIfNeeded(startAfterLoad: Boolean) {
        if (isLoadingModel) return
        isLoadingModel = true
        emitModelStatus("Memuat model Vosk offline...", false)

        val appContext = context.applicationContext
        val localDir = File(appContext.filesDir, LOCAL_MODEL_DIR_NAME)

        if (isValidModelDirectory(localDir)) {
            modelLoaderExecutor.execute {
                try {
                    val loadedModel = Model(localDir.absolutePath)
                    onModelLoaded(loadedModel, startAfterLoad, "Model siap (lokal)")
                } catch (e: IOException) {
                    Log.e(TAG, "Gagal memuat model Vosk dari filesDir: ${e.message}", e)
                    isLoadingModel = false
                    emitModelStatus("Model gagal dimuat", false)
                    emitStatus(WakeWordStatus.ERROR, e.message ?: "Gagal memuat model Vosk lokal.")
                }
            }
            return
        }

        if (hasAssetModel(appContext)) {
            StorageService.unpack(
                appContext,
                ASSET_MODEL_DIR_NAME,
                LOCAL_MODEL_DIR_NAME,
                { unpackedModel ->
                    onModelLoaded(unpackedModel, startAfterLoad, "Model siap")
                },
                { exception ->
                    Log.e(TAG, "Gagal mengekstrak model Vosk dari assets: ${exception.message}", exception)
                    isLoadingModel = false
                    emitModelStatus("Model gagal diekstrak", false)
                    emitStatus(
                        WakeWordStatus.ERROR,
                        exception.message ?: "Gagal mengekstrak model dari assets/$ASSET_MODEL_DIR_NAME."
                    )
                }
            )
            return
        }

        isLoadingModel = false
        emitModelStatus("Model belum ditemukan", false)
        emitStatus(
            WakeWordStatus.ERROR,
            "Letakkan model Vosk di assets/$ASSET_MODEL_DIR_NAME atau filesDir/$LOCAL_MODEL_DIR_NAME."
        )
    }

    @Synchronized
    private fun onModelLoaded(loadedModel: Model, startAfterLoad: Boolean, statusMessage: String) {
        isLoadingModel = false
        if (isReleased) {
            try {
                loadedModel.close()
            } catch (_: Exception) {
                // Ignore
            }
            return
        }
        voskModel = loadedModel
        emitModelStatus(statusMessage, true)

        if (startAfterLoad && prefs.isWakeWordEnabled() && !isPausedForHandoff) {
            startSpeechServiceWithModel(loadedModel)
        }
    }

    @Synchronized
    private fun startSpeechServiceWithModel(model: Model): Boolean {
        if (isListeningActive && speechService != null && !isPausedForHandoff) {
            return true
        }

        // Clean any prior service before opening AudioRecord to avoid hardware conflicts
        try {
            speechService?.stop()
            speechService?.shutdown()
        } catch (_: Exception) {
            // Ignore
        }
        speechService = null

        try {
            recognizer?.close()
        } catch (_: Exception) {
            // Ignore
        }
        recognizer = null

        return try {
            // Standard open-vocabulary Recognizer without JSON grammar so "ultron" is never dropped into [unk]
            val newRecognizer = Recognizer(model, SAMPLE_RATE)
            val newService = SpeechService(newRecognizer, SAMPLE_RATE)

            recognizer = newRecognizer
            speechService = newService
            isPausedForHandoff = false
            wakeDispatchLock = false
            isListeningActive = true

            // Pure AudioRecord stream via Vosk -> no system beep sound
            newService.startListening(this)
            emitModelStatus("Model siap", true)
            emitStatus(WakeWordStatus.ACTIVE, "Vosk Offline aktif")
            true
        } catch (e: IOException) {
            Log.e(TAG, "Gagal memulai SpeechService Vosk: ${e.message}", e)
            isListeningActive = false
            emitStatus(WakeWordStatus.ERROR, e.message ?: "Gagal membuka mikrofon untuk Vosk.")
            false
        } catch (e: Exception) {
            Log.e(TAG, "Kesalahan inisialisasi Recognizer Vosk: ${e.message}", e)
            isListeningActive = false
            emitStatus(WakeWordStatus.ERROR, e.message ?: "Gagal memulai Vosk Recognizer.")
            false
        }
    }

    private fun activeTriggerPhrases(): List<String> {
        val set = linkedSetOf<String>()
        DEFAULT_PHONETIC_TRIGGERS.forEach { set.add(it) }
        prefs.getWakeWordTriggerList().forEach { set.add(it) }
        return set.toList()
    }

    override fun onPartialResult(hypothesis: String?) {
        val detectedText = parseHypothesisField(hypothesis, fieldName = "partial")
        Log.d(TAG, "Heard: $detectedText")
        processTranscript(detectedText)
    }

    override fun onResult(hypothesis: String?) {
        val detectedText = parseHypothesisField(hypothesis, fieldName = "text")
        Log.d(TAG, "Heard: $detectedText")
        processTranscript(detectedText)
    }

    override fun onFinalResult(hypothesis: String?) {
        val detectedText = parseHypothesisField(hypothesis, fieldName = "text")
        if (detectedText.isNotEmpty()) {
            Log.d(TAG, "Heard: $detectedText")
            processTranscript(detectedText)
        }
    }

    override fun onError(exception: Exception?) {
        val msg = exception?.message ?: "Kesalahan pengenalan Vosk."
        Log.e(TAG, "Vosk onError: $msg", exception)
        if (!isPausedForHandoff && !isReleased) {
            isListeningActive = false
            emitStatus(WakeWordStatus.ERROR, msg)
        }
    }

    override fun onTimeout() {
        if (!isPausedForHandoff && !isReleased && prefs.isWakeWordEnabled()) {
            mainHandler.post { resumeListening() }
        }
    }

    private fun parseHypothesisField(rawJson: String?, fieldName: String): String {
        if (rawJson.isNullOrBlank()) return ""
        return try {
            JSONObject(rawJson)
                .optString(fieldName, "")
                .lowercase(Locale.ROOT)
                .trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun processTranscript(detectedText: String) {
        if (detectedText.isEmpty() || isPausedForHandoff || isReleased) {
            return
        }

        // Update UI status with latest non-empty transcript so user can verify mic input
        if (detectedText != lastUiTranscript) {
            lastUiTranscript = detectedText
            emitStatus(WakeWordStatus.ACTIVE, "Terdengar: \"$detectedText\"")
        }

        if (wakeDispatchLock) return

        val matchedPhrase = activeTriggerPhrases().firstOrNull { phrase ->
            detectedText == phrase || detectedText.contains(phrase)
        } ?: return

        val now = SystemClock.elapsedRealtime()
        if (lastWakeTriggerElapsedMs != 0L && now - lastWakeTriggerElapsedMs < WAKE_COOLDOWN_MS) {
            Log.d(TAG, "Wake trigger '$matchedPhrase' ignored (cooldown active)")
            return
        }

        lastWakeTriggerElapsedMs = now
        wakeDispatchLock = true
        Log.d(TAG, "Wake word MATCHED: '$matchedPhrase' in '$detectedText'")

        // Dispatch pauseListening() + callback on main thread to avoid SpeechService thread.join() deadlock
        mainHandler.post {
            pauseListening()
            onWakeWordDetected()
        }
    }

    private fun emitStatus(status: WakeWordStatus, detail: String?) {
        mainHandler.post {
            onStatusChanged(status, detail)
        }
    }

    private fun emitModelStatus(statusText: String, isReady: Boolean) {
        mainHandler.post {
            onModelStatusChanged(statusText, isReady)
        }
    }

    companion object {
        private const val TAG = "VoskWakeWord"
        private const val SAMPLE_RATE = 16000.0f
        private const val WAKE_COOLDOWN_MS = 3000L
        const val LOCAL_MODEL_DIR_NAME = "vosk-model"
        const val ASSET_MODEL_DIR_NAME = "model-en-us"

        private val DEFAULT_PHONETIC_TRIGGERS = listOf(
            "ultron",
            "altron",
            "ultra",
            "all tron",
            "electron",
            "patron",
            "out run",
            "old tron",
            "ul tran",
            "hey ultron"
        )

        fun isValidModelDirectory(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val children = dir.list() ?: return false
            return children.isNotEmpty() && (
                children.contains("conf") ||
                    children.contains("am") ||
                    children.contains("graph")
                )
        }

        fun hasAssetModel(context: Context): Boolean {
            return try {
                !context.assets.list(ASSET_MODEL_DIR_NAME).isNullOrEmpty()
            } catch (_: Exception) {
                false
            }
        }

        fun checkModelAvailable(context: Context): Boolean {
            val localDir = File(context.applicationContext.filesDir, LOCAL_MODEL_DIR_NAME)
            return isValidModelDirectory(localDir) || hasAssetModel(context)
        }
    }
}
