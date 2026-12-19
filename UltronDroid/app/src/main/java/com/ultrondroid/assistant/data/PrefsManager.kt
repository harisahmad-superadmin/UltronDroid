package com.ultrondroid.assistant.data

import android.content.Context
import android.content.SharedPreferences

enum class LlmProvider(val label: String, val defaultModel: String) {
    OPENROUTER("OpenRouter (:free)", "nvidia/nemotron-3.5-super-vl:free"),
    GEMINI("Google Gemini", "gemini-2.5-flash")
}

enum class LanguageMode(val label: String, val bcp47: String?) {
    AUTO("Otomatis (Ikuti Perangkat)", null),
    ID_ID("Bahasa Indonesia (id-ID)", "id-ID"),
    EN_US("English (en-US)", "en-US")
}

enum class EdgeTtsVoice(val voiceId: String, val localeTag: String, val label: String) {
    ARDI_ID("id-ID-ArdiNeural", "id-ID", "id-ID-ArdiNeural"),
    GADIS_ID("id-ID-GadisNeural", "id-ID", "id-ID-GadisNeural"),
    ANDREW_US("en-US-AndrewNeural", "en-US", "en-US-AndrewNeural")
}

enum class OrbState(val labelId: String) {
    IDLE("STANDBY"),
    LISTENING("MENDENGARKAN"),
    THINKING("MEMPROSES"),
    SPEAKING("BERBICARA")
}

enum class WakeWordStatus(val label: String) {
    DISABLED("Nonaktif"),
    ACTIVE("Aktif Mendengarkan"),
    PAUSED("Jeda (Mikrofon Sibuk)"),
    ERROR("Kesalahan Init")
}

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getWakeWordTriggers(): String {
        val saved = prefs.getString(KEY_WAKE_WORD_TRIGGERS, DEFAULT_WAKE_WORD_TRIGGERS)
            ?.trim()
            .orEmpty()
        return saved.ifEmpty { DEFAULT_WAKE_WORD_TRIGGERS }
    }

    fun setWakeWordTriggers(value: String) {
        val cleaned = value.trim().ifEmpty { DEFAULT_WAKE_WORD_TRIGGERS }
        prefs.edit().putString(KEY_WAKE_WORD_TRIGGERS, cleaned).apply()
    }

    fun getWakeWordTriggerList(): List<String> {
        return getWakeWordTriggers()
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun isWakeWordEnabled(): Boolean = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
    fun setWakeWordEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, enabled).apply()

    fun isAutoListenEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_LISTEN_ENABLED, true)
    fun setAutoListenEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_AUTO_LISTEN_ENABLED, enabled).apply()

    fun isScreenControlAllowed(): Boolean = prefs.getBoolean(KEY_SCREEN_CONTROL_ALLOWED, false)
    fun setScreenControlAllowed(allowed: Boolean) = prefs.edit().putBoolean(KEY_SCREEN_CONTROL_ALLOWED, allowed).apply()

    fun isApprovalGateEnabled(): Boolean {
        return if (prefs.contains(KEY_APPROVAL_GATE_ENABLED)) {
            prefs.getBoolean(KEY_APPROVAL_GATE_ENABLED, true)
        } else {
            prefs.getBoolean(LEGACY_KEY_CHAT_CONFIRM_GATE, true)
        }
    }

    fun setApprovalGateEnabled(enabled: Boolean) =
        prefs.edit().putBoolean(KEY_APPROVAL_GATE_ENABLED, enabled).apply()

    fun isChatConfirmGateEnabled(): Boolean = isApprovalGateEnabled()
    fun setChatConfirmGateEnabled(enabled: Boolean) = setApprovalGateEnabled(enabled)

    fun getLlmProvider(): LlmProvider {
        val raw = prefs.getString(KEY_LLM_PROVIDER, LlmProvider.OPENROUTER.name)
        return LlmProvider.entries.firstOrNull { it.name == raw } ?: LlmProvider.OPENROUTER
    }

    fun setLlmProvider(provider: LlmProvider) = prefs.edit().putString(KEY_LLM_PROVIDER, provider.name).apply()

    fun getLlmApiKey(): String = prefs.getString(KEY_LLM_API_KEY, "")?.trim().orEmpty()
    fun setLlmApiKey(value: String) = prefs.edit().putString(KEY_LLM_API_KEY, value.trim()).apply()

    fun getLlmModel(): String {
        val saved = prefs.getString(KEY_LLM_MODEL, "")?.trim().orEmpty()
        return saved.ifEmpty { getLlmProvider().defaultModel }
    }

    fun setLlmModel(value: String) = prefs.edit().putString(KEY_LLM_MODEL, value.trim()).apply()

    fun getLanguageMode(): LanguageMode {
        val raw = prefs.getString(KEY_LANGUAGE_MODE, LanguageMode.AUTO.name)
        return LanguageMode.entries.firstOrNull { it.name == raw } ?: LanguageMode.AUTO
    }

    fun setLanguageMode(mode: LanguageMode) = prefs.edit().putString(KEY_LANGUAGE_MODE, mode.name).apply()

    fun isEdgeTtsBridgeEnabled(): Boolean = prefs.getBoolean(KEY_USE_EDGE_TTS_BRIDGE, true)
    fun setEdgeTtsBridgeEnabled(enabled: Boolean) =
        prefs.edit().putBoolean(KEY_USE_EDGE_TTS_BRIDGE, enabled).apply()

    fun getEdgeTtsBridgeUrl(): String {
        val saved = prefs.getString(KEY_EDGE_TTS_BRIDGE_URL, DEFAULT_EDGE_TTS_BRIDGE_URL).orEmpty()
        return normalizeBridgeBaseUrl(saved)
    }

    fun setEdgeTtsBridgeUrl(url: String) {
        val normalized = normalizeBridgeBaseUrl(url)
        prefs.edit().putString(KEY_EDGE_TTS_BRIDGE_URL, normalized).apply()
    }

    fun isEdgeTtsEnabled(): Boolean = isEdgeTtsBridgeEnabled()
    fun setEdgeTtsEnabled(enabled: Boolean) = setEdgeTtsBridgeEnabled(enabled)

    fun getEdgeTtsVoice(): EdgeTtsVoice {
        val raw = if (prefs.contains(KEY_VOICE_ID)) {
            prefs.getString(KEY_VOICE_ID, EdgeTtsVoice.ARDI_ID.voiceId)
        } else {
            prefs.getString(LEGACY_KEY_EDGE_TTS_VOICE, EdgeTtsVoice.ARDI_ID.voiceId)
        }
        val clean = sanitizeVoiceId(raw.orEmpty())
        return EdgeTtsVoice.entries.firstOrNull { it.voiceId.equals(clean, ignoreCase = true) }
            ?: EdgeTtsVoice.ARDI_ID
    }

    fun getVoiceId(): String = getEdgeTtsVoice().voiceId

    fun getPureEdgeTtsVoiceId(): String = getVoiceId()

    fun setVoiceId(voiceId: String) {
        val clean = sanitizeVoiceId(voiceId)
        prefs.edit().putString(KEY_VOICE_ID, clean).apply()
    }

    fun setEdgeTtsVoice(voice: EdgeTtsVoice) = setVoiceId(voice.voiceId)

    fun getTelegramBotToken(): String = prefs.getString(KEY_TG_BOT_TOKEN, "")?.trim().orEmpty()
    fun setTelegramBotToken(value: String) = prefs.edit().putString(KEY_TG_BOT_TOKEN, value.trim()).apply()

    fun getTelegramChatId(): String = prefs.getString(KEY_TG_CHAT_ID, "")?.trim().orEmpty()
    fun setTelegramChatId(value: String) = prefs.edit().putString(KEY_TG_CHAT_ID, value.trim()).apply()

    fun isTelegramListenerEnabled(): Boolean = prefs.getBoolean(KEY_TG_LISTENER_ENABLED, false)
    fun setTelegramListenerEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_TG_LISTENER_ENABLED, enabled).apply()

    fun getTelegramUpdateOffset(): Long = prefs.getLong(KEY_TG_UPDATE_OFFSET, 0L)
    fun setTelegramUpdateOffset(offset: Long) = prefs.edit().putLong(KEY_TG_UPDATE_OFFSET, offset).apply()

    fun getOrbX(): Int = prefs.getInt(KEY_ORB_X, 40)
    fun getOrbY(): Int = prefs.getInt(KEY_ORB_Y, 260)
    fun saveOrbPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_ORB_X, x).putInt(KEY_ORB_Y, y).apply()
    }

    companion object {
        private const val PREFS_NAME = "ultron_droid_prefs"
        const val DEFAULT_EDGE_TTS_BRIDGE_URL = "http://127.0.0.1:8765"
        const val DEFAULT_WAKE_WORD_TRIGGERS = "ultron, altron, hey ultron"

        private const val KEY_WAKE_WORD_TRIGGERS = "wake_word_triggers"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_AUTO_LISTEN_ENABLED = "auto_listen_enabled"
        private const val KEY_SCREEN_CONTROL_ALLOWED = "screen_control_allowed"
        private const val KEY_APPROVAL_GATE_ENABLED = "approval_gate_enabled"
        private const val LEGACY_KEY_CHAT_CONFIRM_GATE = "chat_confirm_gate"
        private const val KEY_LLM_PROVIDER = "llm_provider"
        private const val KEY_LLM_API_KEY = "llm_api_key"
        private const val KEY_LLM_MODEL = "llm_model"
        private const val KEY_LANGUAGE_MODE = "language_mode"
        private const val KEY_USE_EDGE_TTS_BRIDGE = "use_edge_tts_bridge"
        private const val KEY_EDGE_TTS_BRIDGE_URL = "edge_tts_bridge_url"
        private const val KEY_VOICE_ID = "voice_id"
        private const val LEGACY_KEY_EDGE_TTS_VOICE = "edge_tts_voice"
        private const val KEY_TG_BOT_TOKEN = "tg_bot_token"
        private const val KEY_TG_CHAT_ID = "tg_chat_id"
        private const val KEY_TG_LISTENER_ENABLED = "tg_listener_enabled"
        private const val KEY_TG_UPDATE_OFFSET = "tg_update_offset"
        private const val KEY_ORB_X = "orb_x"
        private const val KEY_ORB_Y = "orb_y"

        fun normalizeBridgeBaseUrl(rawUrl: String): String {
            var cleaned = rawUrl.trim().substringBefore("?").trim().trimEnd('/')
            if (cleaned.isEmpty()) return DEFAULT_EDGE_TTS_BRIDGE_URL
            val knownSuffixes = listOf("/tts", "/weather", "/search", "/health")
            for (suffix in knownSuffixes) {
                if (cleaned.endsWith(suffix, ignoreCase = true)) {
                    cleaned = cleaned.dropLast(suffix.length).trimEnd('/')
                }
            }
            return cleaned.ifEmpty { DEFAULT_EDGE_TTS_BRIDGE_URL }
        }

        fun sanitizeVoiceId(rawVoice: String): String {
            return rawVoice
                .substringBefore(" ")
                .substringBefore("(")
                .trim()
                .ifEmpty { EdgeTtsVoice.ARDI_ID.voiceId }
        }
    }
}
