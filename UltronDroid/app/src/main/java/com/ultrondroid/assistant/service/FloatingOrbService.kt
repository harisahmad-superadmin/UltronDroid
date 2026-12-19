package com.ultrondroid.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ultrondroid.assistant.MainActivity
import com.ultrondroid.assistant.R
import com.ultrondroid.assistant.data.DatabaseHelper
import com.ultrondroid.assistant.data.OrbState
import com.ultrondroid.assistant.data.PrefsManager
import com.ultrondroid.assistant.data.WakeWordStatus
import com.ultrondroid.assistant.network.LlmClient
import com.ultrondroid.assistant.network.TelegramBotClient
import com.ultrondroid.assistant.router.LocalCommandRouter
import com.ultrondroid.assistant.ui.components.UltronRedOrb
import com.ultrondroid.assistant.ui.theme.UltronDroidTheme
import com.ultrondroid.assistant.voice.VoiceManager
import com.ultrondroid.assistant.voice.WakeWordManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class FloatingOrbService : LifecycleService(), SavedStateRegistryOwner, ViewModelStoreOwner {

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val serviceViewModelStore = ViewModelStore()
    override val viewModelStore: ViewModelStore
        get() = serviceViewModelStore

    private lateinit var prefs: PrefsManager
    private lateinit var db: DatabaseHelper
    private lateinit var llmClient: LlmClient
    private lateinit var telegramBotClient: TelegramBotClient
    private lateinit var commandRouter: LocalCommandRouter
    private lateinit var voiceManager: VoiceManager
    private lateinit var wakeWordManager: WakeWordManager

    private var windowManager: WindowManager? = null
    private var orbComposeView: ComposeView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var telegramPollingJob: Job? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isVoiceSessionActive = false

    override fun onCreate() {
        savedStateRegistryController.performRestore(null)
        super.onCreate()

        prefs = PrefsManager(this)
        db = DatabaseHelper(this)
        llmClient = LlmClient(prefs)
        telegramBotClient = TelegramBotClient(prefs)
        commandRouter = LocalCommandRouter(this, prefs, db, llmClient, telegramBotClient)
        voiceManager = VoiceManager(this, prefs)

        wakeWordManager = WakeWordManager(
            context = this,
            prefs = prefs,
            onWakeWordDetected = {
                mainHandler.post { triggerVoiceInteraction(fromWakeWord = true) }
            },
            onStatusChanged = { status, message ->
                _wakeWordStatus.value = status
                _wakeWordDetail.value = message
            },
            onModelStatusChanged = { modelStatus, isReady ->
                _wakeWordModelStatus.value = modelStatus
                _wakeWordModelReady.value = isReady
            }
        )

        val initialModelReady = WakeWordManager.checkModelAvailable(this)
        _wakeWordModelReady.value = initialModelReady
        _wakeWordModelStatus.value = if (initialModelReady) "Model siap" else "Model belum ditemukan"

        ensureForegroundNotification()
        attachFloatingOrbIfPermitted()
        syncRuntimeConfigurations()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC_CONFIG -> syncRuntimeConfigurations()
            ACTION_TRIGGER_LISTEN -> triggerVoiceInteraction()
            ACTION_REFRESH_OVERLAY -> attachFloatingOrbIfPermitted()
            ACTION_RESET_MEMORY -> llmClient.clearMemory()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        return super.onBind(intent)
    }

    private fun syncRuntimeConfigurations() {
        if (prefs.isWakeWordEnabled()) {
            if (!isVoiceSessionActive) {
                wakeWordManager.startListening()
            }
        } else {
            wakeWordManager.release()
        }

        if (prefs.isTelegramListenerEnabled()) {
            startTelegramPollingLoop()
        } else {
            telegramPollingJob?.cancel()
            telegramPollingJob = null
        }
    }

    private fun triggerVoiceInteraction(fromWakeWord: Boolean = false) {
        if (isVoiceSessionActive) return
        isVoiceSessionActive = true

        // 1. Release mic from Vosk immediately to prevent AudioRecord conflict
        wakeWordManager.pauseListening()

        if (fromWakeWord) {
            // 2. Switch Orb to active/speaking and greet user before opening SpeechRecognizer
            _orbState.value = OrbState.SPEAKING
            _lastResponse.value = WAKE_GREETING
            voiceManager.speak(
                text = WAKE_GREETING,
                overrideVoiceId = WAKE_GREETING_VOICE_ID
            ) {
                if (!isVoiceSessionActive) return@speak
                // 3. Start listening for user's main command after greeting finishes
                startListeningRound(isFollowUp = false)
            }
        } else {
            // Direct Orb tap: short haptic/beep feedback then listen immediately
            playWakeFeedback()
            startListeningRound(isFollowUp = false)
        }
    }

    private fun startListeningRound(isFollowUp: Boolean) {
        _orbState.value = OrbState.LISTENING

        // Short delay to ensure hardware mic stream / speaker playback is released
        val delayMs = if (isFollowUp) 220L else 140L
        mainHandler.postDelayed({
            if (!isVoiceSessionActive) return@postDelayed
            voiceManager.startListening { sttResult ->
                sttResult.fold(
                    onSuccess = { spokenText ->
                        if (isStopConversationPhrase(spokenText)) {
                            _lastResponse.value = "Baik, kembali standby."
                            finishVoiceSession()
                        } else {
                            processSpokenQuery(spokenText)
                        }
                    },
                    onFailure = { error ->
                        if (!isFollowUp) {
                            _lastResponse.value = error.message ?: "Tidak ada suara yang dikenali."
                        }
                        finishVoiceSession()
                    }
                )
            }
        }, delayMs)
    }

    private fun processSpokenQuery(spokenText: String) {
        _orbState.value = OrbState.THINKING
        lifecycleScope.launch(Dispatchers.IO) {
            val routed = commandRouter.handleInput(spokenText)
            val safeReply = LlmClient.ensureSafeReply(routed.replyText)
            _lastResponse.value = safeReply
            _orbState.value = OrbState.SPEAKING

            voiceManager.speak(safeReply) {
                if (prefs.isAutoListenEnabled() && isVoiceSessionActive) {
                    startListeningRound(isFollowUp = true)
                } else {
                    finishVoiceSession()
                }
            }
        }
    }

    private fun isStopConversationPhrase(text: String): Boolean {
        val normalized = text.trim().lowercase()
        val stopWords = listOf("stop", "cukup", "terima kasih", "makasih", "batal", "cancel", "selesai", "sudah")
        return stopWords.any { word ->
            normalized == word || normalized.startsWith("$word ") || normalized.endsWith(" $word")
        }
    }

    private fun finishVoiceSession() {
        isVoiceSessionActive = false
        _orbState.value = OrbState.IDLE
        if (prefs.isWakeWordEnabled()) {
            wakeWordManager.resumeListening()
        }
    }

    private fun startTelegramPollingLoop() {
        if (telegramPollingJob?.isActive == true) return
        telegramPollingJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && prefs.isTelegramListenerEnabled()) {
                telegramBotClient.pollUpdatesOnce { incomingText ->
                    val response = commandRouter.handleInput(incomingText)
                    response.replyText
                }
                delay(2500L)
            }
        }
    }

    private fun attachFloatingOrbIfPermitted() {
        if (!Settings.canDrawOverlays(this) || orbComposeView != null) return

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getOrbX()
            y = prefs.getOrbY()
        }
        layoutParams = params

        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@FloatingOrbService)
            setViewTreeViewModelStoreOwner(this@FloatingOrbService)
            setViewTreeSavedStateRegistryOwner(this@FloatingOrbService)

            setContent {
                UltronDroidTheme {
                    val state by orbState.collectAsState()
                    val interactionSource = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .padding(4.dp)
                            .pointerInput(Unit) {
                                detectDragGestures(
                                    onDragEnd = {
                                        prefs.saveOrbPosition(params.x, params.y)
                                    }
                                ) { change, dragAmount ->
                                    change.consume()
                                    params.x += dragAmount.x.roundToInt()
                                    params.y += dragAmount.y.roundToInt()
                                    windowManager?.updateViewLayout(this@apply, params)
                                }
                            }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = null
                            ) {
                                triggerVoiceInteraction()
                            }
                    ) {
                        UltronRedOrb(state = state, size = 76.dp, modifier = Modifier.size(76.dp))
                    }
                }
            }
        }

        orbComposeView = view
        wm.addView(view, params)
    }

    private fun playWakeFeedback() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            mainHandler.postDelayed({ tone.release() }, 200L)
        } catch (_: Exception) {
            // Ignore audio tone failure on muted devices
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vibrator.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
            // Ignore vibrator unavailable
        }
    }

    private fun ensureForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "UltronDroid Assistant Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Menjaga Floating Orb dan Wake Word UltronDroid tetap aktif."
        }
        manager.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, FloatingOrbService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ultron_orb)
            .setContentTitle("UltronDroid Aktif")
            .setContentText("Ketuk orb mengambang atau ucapkan kata bangun.")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Matikan", stopIntent)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        telegramPollingJob?.cancel()
        wakeWordManager.release()
        voiceManager.release()
        orbComposeView?.let { view ->
            windowManager?.removeView(view)
        }
        orbComposeView = null
        serviceViewModelStore.clear()
        _orbState.value = OrbState.IDLE
        _wakeWordStatus.value = WakeWordStatus.DISABLED
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "ultron_orb_foreground"
        private const val NOTIFICATION_ID = 4101
        private const val WAKE_GREETING = "Yes sir, I'm here"
        private const val WAKE_GREETING_VOICE_ID = "en-US-AndrewNeural"

        const val ACTION_SYNC_CONFIG = "com.ultrondroid.action.SYNC_CONFIG"
        const val ACTION_TRIGGER_LISTEN = "com.ultrondroid.action.TRIGGER_LISTEN"
        const val ACTION_REFRESH_OVERLAY = "com.ultrondroid.action.REFRESH_OVERLAY"
        const val ACTION_RESET_MEMORY = "com.ultrondroid.action.RESET_MEMORY"
        const val ACTION_STOP_SERVICE = "com.ultrondroid.action.STOP_SERVICE"

        private val _orbState = MutableStateFlow(OrbState.IDLE)
        val orbState: StateFlow<OrbState> = _orbState.asStateFlow()

        private val _wakeWordStatus = MutableStateFlow(WakeWordStatus.DISABLED)
        val wakeWordStatus: StateFlow<WakeWordStatus> = _wakeWordStatus.asStateFlow()

        private val _wakeWordDetail = MutableStateFlow<String?>(null)
        val wakeWordDetail: StateFlow<String?> = _wakeWordDetail.asStateFlow()

        private val _wakeWordModelStatus = MutableStateFlow<String?>(null)
        val wakeWordModelStatus: StateFlow<String?> = _wakeWordModelStatus.asStateFlow()

        private val _wakeWordModelReady = MutableStateFlow<Boolean?>(null)
        val wakeWordModelReady: StateFlow<Boolean?> = _wakeWordModelReady.asStateFlow()

        private val _lastResponse = MutableStateFlow<String?>(null)
        val lastResponse: StateFlow<String?> = _lastResponse.asStateFlow()
    }
}
