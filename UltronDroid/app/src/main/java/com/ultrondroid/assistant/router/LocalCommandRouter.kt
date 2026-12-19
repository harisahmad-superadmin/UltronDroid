package com.ultrondroid.assistant.router

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import com.ultrondroid.assistant.accessibility.UltronAccessibilityService
import com.ultrondroid.assistant.data.DatabaseHelper
import com.ultrondroid.assistant.data.PrefsManager
import com.ultrondroid.assistant.network.LlmClient
import com.ultrondroid.assistant.network.TelegramBotClient
import com.ultrondroid.assistant.network.UltronAction
import com.ultrondroid.assistant.network.WebToolClient
import com.ultrondroid.assistant.nlp.IndonesianTimeParser
import com.ultrondroid.assistant.notification.ChatMessage
import com.ultrondroid.assistant.notification.UltronNotificationListenerService
import com.ultrondroid.assistant.reminder.ReminderScheduler
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SensitiveRedactor {
    private val passwordPinRegex = Regex(
        "(?i)(password|kata\\s+sandi|sandi|pin|passcode|cvv|otp)\\s*[:=]?\\s*([A-Za-z0-9@#\$%^&*!._-]{3,24})"
    )
    private val otpContextRegex = Regex(
        "(?i)(kode\\s*(?:otp|verifikasi|rahasia)?|otp|verification\\s*code)\\D{0,15}(\\d{4,8})"
    )
    private val cardNumberRegex = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
    private val standaloneOtpRegex = Regex("\\b\\d{6}\\b")

    fun redact(input: String): String {
        var result = input
        result = passwordPinRegex.replace(result) { match -> "${match.groupValues[1]}: [SENSOR]" }
        result = otpContextRegex.replace(result) { match -> "${match.groupValues[1]} [OTP_SENSOR]" }
        result = cardNumberRegex.replace(result, "[KARTU_SENSOR]")
        result = standaloneOtpRegex.replace(result, "[KODE_SENSOR]")
        return result
    }
}

data class RouterResponse(
    val replyText: String,
    val handledLocally: Boolean
)

sealed class PendingSensitiveAction {
    data class ReplyChat(
        val targetMessage: ChatMessage,
        val replyText: String,
        val isEnglish: Boolean
    ) : PendingSensitiveAction()

    data class SendTelegram(
        val messageText: String,
        val isEnglish: Boolean
    ) : PendingSensitiveAction()
}

class LocalCommandRouter(
    private val context: Context,
    private val prefs: PrefsManager,
    private val db: DatabaseHelper,
    private val llmClient: LlmClient,
    private val telegramBotClient: TelegramBotClient
) {

    private val webToolClient = WebToolClient(prefs)

    @Volatile
    private var pendingAction: PendingSensitiveAction? = null

    suspend fun handleInput(rawInput: String): RouterResponse {
        val cleanInput = rawInput.trim()
        if (cleanInput.isEmpty()) {
            return RouterResponse("Maaf, tidak ada perintah yang terdengar.", true)
        }

        db.insertChatLog("USER", SensitiveRedactor.redact(cleanInput))

        val lower = cleanInput.lowercase(Locale.ROOT)
        val isEnglish = detectEnglishPreference(lower)

        // 0. Check Approval Gate pending action FIRST
        val currentPending = pendingAction
        if (currentPending != null) {
            if (isConfirmCommand(lower)) {
                pendingAction = null
                val execReply = executePendingAction(currentPending)
                db.insertChatLog("ULTRON", execReply)
                return RouterResponse(execReply, handledLocally = true)
            }
            if (isCancelCommand(lower)) {
                pendingAction = null
                val cancelReply = if (isEnglish) "Action cancelled." else "Pengiriman dibatalkan."
                db.insertChatLog("ULTRON", cancelReply)
                return RouterResponse(cancelReply, handledLocally = true)
            }
            // Clear stale pending action if user moved on to a new command
            pendingAction = null
        }

        // 1. Sub-100ms Ultra-Fast Local Commands (no LLM latency)
        val localMatch = tryRouteUltraFastLocal(cleanInput, lower, isEnglish)
        if (localMatch != null) {
            db.insertChatLog("ULTRON", localMatch)
            return RouterResponse(localMatch, handledLocally = true)
        }

        // 2. Agentic JSON Action Router + 2-Step ReAct Tool Loop
        val redactedPrompt = SensitiveRedactor.redact(cleanInput)
        val llmActionResult = llmClient.generateAction(redactedPrompt, recordHistory = false)

        val finalReply = llmActionResult.fold(
            onSuccess = { action ->
                val rawReply = executeUltronAction(action, redactedPrompt, isEnglish)
                val safeReply = LlmClient.ensureSafeReply(rawReply)
                if (!LlmClient.isNullOrEmptyText(safeReply) && safeReply != LlmClient.EMPTY_AI_RESPONSE_FALLBACK) {
                    llmClient.recordConversationTurn(redactedPrompt, safeReply)
                }
                safeReply
            },
            onFailure = { err ->
                val errDetail = err.message?.takeIf { !LlmClient.isNullOrEmptyText(it) }
                if (errDetail != null) {
                    errDetail
                } else if (isEnglish) {
                    "AI connection failed."
                } else {
                    "Koneksi AI gagal."
                }
            }
        )

        val safeFinalReply = LlmClient.ensureSafeReply(finalReply)
        db.insertChatLog("ULTRON", safeFinalReply)
        return RouterResponse(safeFinalReply, handledLocally = false)
    }

    private suspend fun tryRouteUltraFastLocal(
        original: String,
        lower: String,
        isEnglish: Boolean
    ): String? {
        // Time & Date
        if (matchesAny(lower, "jam berapa", "pukul berapa", "what time", "current time")) {
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            return if (isEnglish) "It is currently $timeStr." else "Sekarang pukul $timeStr."
        }
        if (matchesAny(lower, "tanggal berapa", "hari apa", "what date", "today's date", "what day")) {
            val locale = if (isEnglish) Locale.US else Locale("id", "ID")
            val dateStr = SimpleDateFormat("EEEE, d MMMM yyyy", locale).format(Date())
            return if (isEnglish) "Today is $dateStr." else "Hari ini $dateStr."
        }

        // Volume Control
        if (matchesAny(lower, "naikkan volume", "keraskan suara", "besarkan volume", "volume up", "increase volume", "louder")) {
            adjustVolume(AudioManager.ADJUST_RAISE)
            return if (isEnglish) "Volume increased." else "Volume dinaikkan."
        }
        if (matchesAny(lower, "turunkan volume", "kecilkan suara", "kecilkan volume", "volume down", "decrease volume", "quieter")) {
            adjustVolume(AudioManager.ADJUST_LOWER)
            return if (isEnglish) "Volume lowered." else "Volume diturunkan."
        }
        if (matchesAny(lower, "bisukan", "matikan suara", "mute volume", "mute audio")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                adjustVolume(AudioManager.ADJUST_MUTE)
            }
            return if (isEnglish) "Audio muted." else "Suara dibisukan."
        }
        if (matchesAny(lower, "nyalakan suara", "unmute")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                adjustVolume(AudioManager.ADJUST_UNMUTE)
            }
            return if (isEnglish) "Audio unmuted." else "Suara diaktifkan kembali."
        }

        // Flashlight
        if (matchesAny(lower, "nyalakan senter", "hidupkan senter", "buka senter", "flashlight on", "turn on flashlight", "torch on")) {
            val ok = setFlashlight(true)
            return if (ok) {
                if (isEnglish) "Flashlight turned on." else "Senter dinyalakan."
            } else {
                if (isEnglish) "Flashlight is unavailable on this device." else "Senter tidak tersedia di perangkat ini."
            }
        }
        if (matchesAny(lower, "matikan senter", "tutup senter", "flashlight off", "turn off flashlight", "torch off")) {
            val ok = setFlashlight(false)
            return if (ok) {
                if (isEnglish) "Flashlight turned off." else "Senter dimatikan."
            } else {
                if (isEnglish) "Flashlight is unavailable on this device." else "Senter tidak tersedia di perangkat ini."
            }
        }

        // Fast Accessibility Navigation (Back, Home, Recents, Notifications, Screenshot, Scroll)
        val fastNav = tryFastAccessibilityNav(lower, isEnglish)
        if (fastNav != null) return fastNav

        // Fast YouTube Search ("buka/cari/putar youtube [query]" or "cari [query] di youtube")
        val ytDirectMatch = extractYouTubeQuery(original)
        if (ytDirectMatch != null) {
            return openYouTubeSearch(ytDirectMatch, isEnglish)
        }

        // Morning Briefing
        if (matchesAny(lower, "pengingat hari ini", "briefing pagi", "jadwal hari ini", "today's reminders", "morning briefing")) {
            return buildTodayBriefing(isEnglish)
        }

        // Direct Reminder Shortcut
        if (lower.startsWith("ingatkan saya") ||
            lower.startsWith("tolong ingatkan") ||
            lower.startsWith("remind me")
        ) {
            val parsed = IndonesianTimeParser.parse(original)
            if (parsed != null) {
                return scheduleReminder(parsed.title, parsed.triggerTimeMillis, isEnglish)
            }
        }

        // Direct Telegram Shortcut (with Approval Gate!)
        val tgPrefixMatch = Regex(
            "^(?:kirim ke telegram|kirim telegram|send to telegram)\\s+(.+)",
            RegexOption.IGNORE_CASE
        ).find(original)
        if (tgPrefixMatch != null) {
            val msg = SensitiveRedactor.redact(tgPrefixMatch.groupValues[1].trim())
            return handleTelegramSendWithGate(msg, isEnglish)
        }

        return null
    }

    private suspend fun executeUltronAction(
        action: UltronAction,
        originalUserQuery: String,
        isEnglish: Boolean
    ): String {
        return when (action.action) {
            "get_weather" -> handleWeatherToolLoop(
                cityQuery = action.target.ifBlank { WebToolClient.DEFAULT_CITY },
                originalUserQuery = originalUserQuery,
                isEnglish = isEnglish
            )

            "web_search" -> handleWebSearchToolLoop(
                searchQuery = action.target.ifBlank { originalUserQuery },
                originalUserQuery = originalUserQuery,
                isEnglish = isEnglish
            )

            "reply_chat" -> handleReplyChatWithGate(
                senderQuery = action.target,
                replyText = action.message,
                isEnglish = isEnglish
            )

            "read_chats" -> handleReadChats(isEnglish)

            "youtube_search" -> {
                val query = action.target.ifBlank { action.message }
                if (query.isBlank()) {
                    action.response.ifBlank {
                        if (isEnglish) "What would you like to search on YouTube?" else "Apa yang ingin dicari di YouTube?"
                    }
                } else {
                    openYouTubeSearch(query, isEnglish)
                }
            }

            "open_app" -> {
                val target = action.target.ifBlank { action.message }
                val launched = if (target.isNotBlank()) launchAppByName(target) else null
                if (launched != null) {
                    action.response.ifBlank {
                        if (isEnglish) "Opening $launched." else "Membuka $launched."
                    }
                } else {
                    if (isEnglish) "I could not find an app named $target." else "Aplikasi $target tidak ditemukan."
                }
            }

            "set_reminder" -> {
                val timeSource = action.timeText.ifBlank { action.message }
                val parsed = IndonesianTimeParser.parse("${action.message} $timeSource")
                if (parsed != null) {
                    val title = action.message.ifBlank { parsed.title }
                    scheduleReminder(title, parsed.triggerTimeMillis, isEnglish)
                } else {
                    action.response.ifBlank {
                        if (isEnglish) "Please specify when to set the reminder." else "Mohon sebutkan waktu pengingat yang jelas."
                    }
                }
            }

            "screen_click" -> {
                if (!prefs.isScreenControlAllowed()) {
                    return if (isEnglish) {
                        "Automatic screen control is disabled in UltronDroid security settings."
                    } else {
                        "Kontrol layar otomatis dinonaktifkan di pengaturan keamanan."
                    }
                }
                val service = UltronAccessibilityService.getInstance()
                    ?: return if (isEnglish) {
                        "UltronDroid Accessibility Service is not active."
                    } else {
                        "Layanan Aksesibilitas UltronDroid belum aktif."
                    }
                val clicked = action.target.isNotBlank() && service.findAndClickByText(action.target)
                if (clicked) {
                    action.response.ifBlank {
                        if (isEnglish) "Tapped ${action.target}." else "Menekan ${action.target}."
                    }
                } else {
                    if (isEnglish) "Could not find ${action.target} on screen." else "Teks ${action.target} tidak ditemukan di layar."
                }
            }

            "screen_read" -> handleScreenRead(isEnglish)

            "telegram_send" -> {
                val msg = SensitiveRedactor.redact(action.message.ifBlank { action.target })
                if (msg.isBlank()) {
                    action.response.ifBlank {
                        if (isEnglish) "What message should I send to Telegram?" else "Pesan apa yang ingin dikirim ke Telegram?"
                    }
                } else {
                    handleTelegramSendWithGate(msg, isEnglish)
                }
            }

            else -> {
                val resp = action.response.trim()
                if (LlmClient.isNullOrEmptyText(resp)) {
                    LlmClient.EMPTY_AI_RESPONSE_FALLBACK
                } else {
                    resp
                }
            }
        }
    }

    private suspend fun handleWeatherToolLoop(
        cityQuery: String,
        originalUserQuery: String,
        isEnglish: Boolean
    ): String {
        // Step 1: Fetch real-time weather from wttr.in
        val weatherResult = webToolClient.getWeather(cityQuery)
        val toolData = weatherResult.getOrElse { err ->
            return if (isEnglish) {
                "Couldn't grab weather for $cityQuery right now: ${err.message ?: "connection issue"}."
            } else {
                "Data cuaca untuk $cityQuery lagi belum bisa diambil: ${err.message ?: "koneksi bermasalah"}."
            }
        }

        // Step 2: ReAct LLM synthesis into natural 1-2 sentence spoken response
        return llmClient.synthesizeToolAnswer(
            originalUserQuery = originalUserQuery,
            toolName = "get_weather (${toolData.source})",
            toolRawData = toolData.data
        ).getOrElse {
            if (isEnglish) {
                "Current weather update: ${toolData.data}."
            } else {
                "Info cuaca saat ini: ${toolData.data}."
            }
        }
    }

    private suspend fun handleWebSearchToolLoop(
        searchQuery: String,
        originalUserQuery: String,
        isEnglish: Boolean
    ): String {
        // Step 1: Search local bridge (/search) with DuckDuckGo Instant Answer fallback
        val searchResult = webToolClient.webSearch(searchQuery)
        val toolData = searchResult.getOrElse { err ->
            return if (isEnglish) {
                "I couldn't fetch live search results for $searchQuery right now: ${err.message ?: "connection issue"}."
            } else {
                "Pencarian real-time untuk $searchQuery lagi gagal diambil: ${err.message ?: "koneksi bermasalah"}."
            }
        }

        // Step 2: ReAct LLM synthesis into natural 1-2 sentence spoken response
        return llmClient.synthesizeToolAnswer(
            originalUserQuery = originalUserQuery,
            toolName = "web_search (${toolData.source})",
            toolRawData = toolData.data
        ).getOrElse {
            val shortFallback = toolData.data.lineSequence().firstOrNull().orEmpty().take(180)
            if (isEnglish) {
                shortFallback.ifBlank { "No clear summary found for $searchQuery." }
            } else {
                shortFallback.ifBlank { "Belum ada ringkasan yang pas untuk $searchQuery." }
            }
        }
    }

    private suspend fun handleReplyChatWithGate(
        senderQuery: String,
        replyText: String,
        isEnglish: Boolean
    ): String {
        if (!UltronNotificationListenerService.isServiceEnabled(context)) {
            return if (isEnglish) {
                "Notification Access is not enabled. Please enable it in UltronDroid settings."
            } else {
                "Akses Notifikasi belum aktif. Silakan aktifkan di pengaturan UltronDroid."
            }
        }
        if (senderQuery.isBlank() || replyText.isBlank()) {
            return if (isEnglish) {
                "Please specify both the recipient name and reply message."
            } else {
                "Mohon sebutkan nama pengirim dan isi pesan balasannya."
            }
        }

        val targetMessage = UltronNotificationListenerService.findMessageBySender(senderQuery)
            ?: return if (isEnglish) {
                "No recent notification found from $senderQuery."
            } else {
                "Tidak ditemukan notifikasi chat terbaru dari $senderQuery."
            }

        if (targetMessage.replyAction == null || targetMessage.remoteInput == null) {
            return if (isEnglish) {
                "The notification from ${targetMessage.sender} does not support quick reply."
            } else {
                "Notifikasi dari ${targetMessage.sender} tidak mendukung balas cepat langsung."
            }
        }

        val cleanReply = SensitiveRedactor.redact(replyText)
        return if (prefs.isChatConfirmGateEnabled()) {
            pendingAction = PendingSensitiveAction.ReplyChat(
                targetMessage = targetMessage,
                replyText = cleanReply,
                isEnglish = isEnglish
            )
            if (isEnglish) {
                "Send reply '$cleanReply' to ${targetMessage.sender}?"
            } else {
                "Kirim balasan '$cleanReply' ke ${targetMessage.sender}?"
            }
        } else {
            val sent = UltronNotificationListenerService.replyToMessage(targetMessage, cleanReply)
            if (sent) {
                if (isEnglish) "Reply sent to ${targetMessage.sender}." else "Balasan dikirim ke ${targetMessage.sender}."
            } else {
                if (isEnglish) "Failed to send reply to ${targetMessage.sender}." else "Gagal mengirim balasan ke ${targetMessage.sender}."
            }
        }
    }

    private suspend fun handleTelegramSendWithGate(
        messageText: String,
        isEnglish: Boolean
    ): String {
        return if (prefs.isChatConfirmGateEnabled()) {
            pendingAction = PendingSensitiveAction.SendTelegram(
                messageText = messageText,
                isEnglish = isEnglish
            )
            if (isEnglish) {
                "Send '$messageText' to Telegram?"
            } else {
                "Kirim pesan '$messageText' ke Telegram?"
            }
        } else {
            sendTelegramNow(messageText, isEnglish)
        }
    }

    private suspend fun executePendingAction(action: PendingSensitiveAction): String {
        return when (action) {
            is PendingSensitiveAction.ReplyChat -> {
                val sent = UltronNotificationListenerService.replyToMessage(action.targetMessage, action.replyText)
                if (sent) {
                    if (action.isEnglish) {
                        "Reply sent to ${action.targetMessage.sender}."
                    } else {
                        "Balasan terkirim ke ${action.targetMessage.sender}."
                    }
                } else {
                    if (action.isEnglish) {
                        "Failed to send reply to ${action.targetMessage.sender}."
                    } else {
                        "Gagal mengirim balasan ke ${action.targetMessage.sender}."
                    }
                }
            }
            is PendingSensitiveAction.SendTelegram -> {
                sendTelegramNow(action.messageText, action.isEnglish)
            }
        }
    }

    private suspend fun sendTelegramNow(messageText: String, isEnglish: Boolean): String {
        val res = telegramBotClient.sendMessage(messageText)
        return if (res.isSuccess) {
            if (isEnglish) "Message sent to Telegram." else "Pesan berhasil dikirim ke Telegram."
        } else {
            val reason = res.exceptionOrNull()?.message ?: "error"
            if (isEnglish) "Failed to send Telegram message: $reason." else "Gagal mengirim ke Telegram: $reason."
        }
    }

    private suspend fun handleReadChats(isEnglish: Boolean): String {
        if (!UltronNotificationListenerService.isServiceEnabled(context)) {
            return if (isEnglish) {
                "Notification Access is not active yet."
            } else {
                "Akses Notifikasi belum diaktifkan di pengaturan sistem."
            }
        }

        val latest = UltronNotificationListenerService.getLatestMessages(3)
        if (latest.isEmpty()) {
            return if (isEnglish) {
                "There are no recent incoming chat notifications."
            } else {
                "Belum ada notifikasi chat masuk terbaru."
            }
        }

        val redactedContext = UltronNotificationListenerService.getLatestRedactedSummaryContext(3)
        val prompt = if (isEnglish) {
            "Read and summarize these 3 latest chat messages briefly in 2 sentences."
        } else {
            "Bacakan ringkasan 3 pesan masuk terbaru ini secara singkat dalam 2 kalimat."
        }

        return llmClient.generateReply(prompt, redactedContext).getOrElse {
            latest.joinToString(". ") { msg ->
                val app = UltronNotificationListenerService.friendlyAppName(msg.appPackage)
                val safeText = SensitiveRedactor.redact(msg.text)
                if (isEnglish) {
                    "$app from ${msg.sender}: $safeText"
                } else {
                    "Pesan $app dari ${msg.sender}: $safeText"
                }
            }
        }
    }

    private suspend fun handleScreenRead(isEnglish: Boolean): String {
        if (!prefs.isScreenControlAllowed()) {
            return if (isEnglish) {
                "Automatic screen control is disabled in UltronDroid security settings."
            } else {
                "Kontrol layar otomatis sedang dinonaktifkan di pengaturan keamanan UltronDroid."
            }
        }
        val service = UltronAccessibilityService.getInstance()
            ?: return if (isEnglish) {
                "UltronDroid Accessibility Service is not active yet."
            } else {
                "Layanan Aksesibilitas UltronDroid belum diaktifkan di pengaturan sistem."
            }

        val screenText = service.readCurrentScreenText(500)
        if (screenText.isBlank()) {
            return if (isEnglish) {
                "No readable text found on the current screen."
            } else {
                "Tidak ada teks yang dapat dibaca di layar saat ini."
            }
        }
        val prompt = if (isEnglish) {
            "Summarize what is currently on my screen in 2 concise sentences."
        } else {
            "Ringkas isi layar ini dalam 2 kalimat singkat yang jelas."
        }
        return llmClient.generateReply(prompt, screenText).getOrElse {
            if (isEnglish) "Screen text: $screenText" else "Isi layar: $screenText"
        }
    }

    private fun tryFastAccessibilityNav(lower: String, isEnglish: Boolean): String? {
        val isNavBack = matchesAny(lower, "kembali", "go back")
        val isNavHome = matchesAny(lower, "beranda", "ke beranda", "go home", "home screen")
        val isRecents = matchesAny(lower, "aplikasi terbaru", "recent apps")
        val isNotif = matchesAny(lower, "buka notifikasi", "lihat notifikasi", "open notifications")
        val isScreenshot = matchesAny(lower, "screenshot", "tangkap layar", "ambil tangkapan layar")
        val isScrollDown = matchesAny(lower, "scroll bawah", "gulir bawah", "gulir ke bawah", "scroll down")
        val isScrollUp = matchesAny(lower, "scroll atas", "gulir atas", "gulir ke atas", "scroll up")

        if (!isNavBack && !isNavHome && !isRecents && !isNotif && !isScreenshot && !isScrollDown && !isScrollUp) {
            return null
        }

        if (!prefs.isScreenControlAllowed()) {
            return if (isEnglish) {
                "Automatic screen control is disabled in UltronDroid security settings."
            } else {
                "Kontrol layar otomatis sedang dinonaktifkan di pengaturan keamanan UltronDroid."
            }
        }

        val service = UltronAccessibilityService.getInstance()
            ?: return if (isEnglish) {
                "UltronDroid Accessibility Service is not active yet."
            } else {
                "Layanan Aksesibilitas UltronDroid belum diaktifkan di pengaturan sistem."
            }

        return when {
            isNavBack -> {
                service.performBack()
                if (isEnglish) "Navigated back." else "Kembali."
            }
            isNavHome -> {
                service.performHome()
                if (isEnglish) "Returned to home screen." else "Kembali ke beranda."
            }
            isRecents -> {
                service.performRecents()
                if (isEnglish) "Opened recent apps." else "Membuka aplikasi terbaru."
            }
            isNotif -> {
                service.performNotifications()
                if (isEnglish) "Opened notification shade." else "Membuka panel notifikasi."
            }
            isScreenshot -> {
                val ok = service.performTakeScreenshot()
                if (ok) {
                    if (isEnglish) "Screenshot taken." else "Tangkapan layar diambil."
                } else {
                    if (isEnglish) "Screenshot requires Android 9 or newer." else "Tangkapan layar membutuhkan Android 9 ke atas."
                }
            }
            isScrollDown -> {
                service.scrollScreen(scrollDown = true)
                if (isEnglish) "Scrolled down." else "Menggulir ke bawah."
            }
            isScrollUp -> {
                service.scrollScreen(scrollDown = false)
                if (isEnglish) "Scrolled up." else "Menggulir ke atas."
            }
            else -> null
        }
    }

    private fun extractYouTubeQuery(original: String): String? {
        val patterns = listOf(
            Regex("^(?:buka|cari|putar|tampilkan|search|play|open)\\s+(?:di\\s+)?youtube\\s+(.+)", RegexOption.IGNORE_CASE),
            Regex("^(?:buka|cari|putar|search|play)\\s+(.+?)\\s+(?:di|on)\\s+youtube$", RegexOption.IGNORE_CASE)
        )
        for (regex in patterns) {
            val match = regex.find(original.trim())
            if (match != null) {
                val q = match.groupValues[1].trim()
                if (q.isNotEmpty()) return q
            }
        }
        return null
    }

    private fun openYouTubeSearch(query: String, isEnglish: Boolean): String {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val uri = Uri.parse("https://www.youtube.com/results?search_query=$encodedQuery")

        val appIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.youtube")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(appIntent)
            if (isEnglish) "Searching YouTube for $query." else "Mencari $query di YouTube."
        } catch (_: ActivityNotFoundException) {
            val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(browserIntent)
                if (isEnglish) "Opening YouTube search for $query in browser." else "Membuka pencarian YouTube $query di browser."
            } catch (_: Exception) {
                if (isEnglish) "Unable to open YouTube or browser." else "Gagal membuka YouTube atau browser."
            }
        }
    }

    private fun scheduleReminder(title: String, triggerTimeMillis: Long, isEnglish: Boolean): String {
        val id = db.insertReminder(title, triggerTimeMillis)
        ReminderScheduler.schedule(context, id, title, triggerTimeMillis)
        val timeLabel = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
            .format(Date(triggerTimeMillis))
        return if (isEnglish) {
            "Reminder set for $title at $timeLabel."
        } else {
            "Pengingat $title dijadwalkan pada $timeLabel."
        }
    }

    private fun buildTodayBriefing(isEnglish: Boolean): String {
        val todayList = db.getTodayActiveReminders()
        val items = todayList.ifEmpty { db.getActiveReminders() }
        if (items.isEmpty()) {
            return if (isEnglish) {
                "You have no active reminders scheduled right now."
            } else {
                "Tidak ada pengingat aktif yang terjadwal saat ini."
            }
        }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val summary = items.take(4).joinToString(", ") { "${it.title} pukul ${fmt.format(Date(it.triggerTimeMillis))}" }
        return if (isEnglish) {
            "You have ${items.size} active reminders: $summary."
        } else {
            "Anda memiliki ${items.size} pengingat aktif: $summary."
        }
    }

    private fun adjustVolume(direction: Int) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            direction,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun setFlashlight(turnOn: Boolean): Boolean {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cameraManager.setTorchMode(cameraId, turnOn)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun launchAppByName(query: String): String? {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val normalizedQuery = query.lowercase(Locale.ROOT)

        val exactOrContains = apps.firstOrNull { resolveInfo ->
            val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.ROOT)
            label == normalizedQuery || label.contains(normalizedQuery)
        } ?: return null

        val pkg = exactOrContains.activityInfo.packageName
        val launchIntent = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return null

        context.startActivity(launchIntent)
        return exactOrContains.loadLabel(pm).toString()
    }

    private fun isConfirmCommand(lower: String): Boolean {
        val tokens = listOf("ya", "iya", "y", "kirim", "oke", "ok", "lanjut", "yes", "send", "confirm", "setuju")
        return tokens.any { lower == it || lower.startsWith("$it ") }
    }

    private fun isCancelCommand(lower: String): Boolean {
        val tokens = listOf("tidak", "nggak", "gak", "batal", "batalkan", "jangan", "no", "cancel", "abort")
        return tokens.any { lower == it || lower.startsWith("$it ") }
    }

    private fun matchesAny(text: String, vararg keywords: String): Boolean {
        return keywords.any { kw -> text == kw || text.contains(kw) }
    }

    private fun detectEnglishPreference(lower: String): Boolean {
        val enCues = listOf(
            "what ", "open ", "remind me", "scroll ", "turn on", "turn off",
            "flashlight", "volume ", "read screen", "send to telegram",
            "reply to", "read chats", "youtube"
        )
        return enCues.any { lower.contains(it) }
    }
}
