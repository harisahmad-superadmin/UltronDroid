package com.ultrondroid.assistant.notification

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.ultrondroid.assistant.router.SensitiveRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

data class ChatMessage(
    val id: String,
    val appPackage: String,
    val sender: String,
    val text: String,
    val timestamp: Long,
    val replyAction: Notification.Action?,
    val remoteInput: RemoteInput?
)

class UltronNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = WeakReference(this)
    }

    override fun onListenerDisconnected() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val normalText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val text = (bigText?.takeIf { it.isNotEmpty() } ?: normalText).orEmpty()

        if (sender.isEmpty() || text.isEmpty()) return

        var foundAction: Notification.Action? = null
        var foundRemoteInput: RemoteInput? = null
        notification.actions?.forEach { action ->
            val remote = action.remoteInputs?.firstOrNull()
            if (remote != null && foundRemoteInput == null) {
                foundAction = action
                foundRemoteInput = remote
            }
        }

        val isKnownMessagingApp = sbn.packageName in KNOWN_CHAT_PACKAGES
        if (foundRemoteInput == null && !isKnownMessagingApp) {
            return
        }

        val chatMessage = ChatMessage(
            id = sbn.key ?: "${sbn.packageName}_${sbn.id}_${sbn.postTime}",
            appPackage = sbn.packageName,
            sender = sender,
            text = text,
            timestamp = sbn.postTime,
            replyAction = foundAction,
            remoteInput = foundRemoteInput
        )

        recordMessage(chatMessage)
    }

    companion object {
        private const val MAX_MESSAGES = 20

        private val KNOWN_CHAT_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.samsung.android.messaging",
            "com.facebook.orca",
            "com.instagram.android",
            "jp.naver.line.android",
            "org.thoughtcrime.securesms",
            "com.discord",
            "com.Slack"
        )

        @Volatile
        private var instanceRef: WeakReference<UltronNotificationListenerService>? = null

        private val messageLock = Any()
        private val recentMessages = ArrayDeque<ChatMessage>(MAX_MESSAGES)

        private val _recentMessagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())
        val recentMessagesFlow: StateFlow<List<ChatMessage>> = _recentMessagesFlow.asStateFlow()

        fun isServiceEnabled(context: Context): Boolean {
            if (instanceRef?.get() != null) return true
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            val expectedComponent = ComponentName(context, UltronNotificationListenerService::class.java)
            return enabledListeners.contains(expectedComponent.flattenToString()) ||
                enabledListeners.contains(expectedComponent.flattenToShortString())
        }

        private fun recordMessage(message: ChatMessage) {
            synchronized(messageLock) {
                recentMessages.removeAll { existing ->
                    existing.id == message.id ||
                        (existing.appPackage == message.appPackage &&
                            existing.sender.equals(message.sender, ignoreCase = true) &&
                            existing.text == message.text)
                }
                recentMessages.addFirst(message)
                while (recentMessages.size > MAX_MESSAGES) {
                    recentMessages.removeLast()
                }
                _recentMessagesFlow.value = recentMessages.toList()
            }
        }

        fun getLatestMessages(limit: Int = 5): List<ChatMessage> {
            synchronized(messageLock) {
                return recentMessages.take(limit.coerceAtLeast(1))
            }
        }

        fun getLatestRedactedSummaryContext(limit: Int = 3): String {
            return getLatestMessages(limit).joinToString("\n") { msg ->
                val appLabel = friendlyAppName(msg.appPackage)
                val safeText = SensitiveRedactor.redact(msg.text)
                "[$appLabel] ${msg.sender}: $safeText"
            }
        }

        fun findMessageBySender(queryName: String): ChatMessage? {
            val cleanQuery = queryName.trim()
            if (cleanQuery.isEmpty()) return null
            synchronized(messageLock) {
                return recentMessages.firstOrNull {
                    it.sender.equals(cleanQuery, ignoreCase = true)
                } ?: recentMessages.firstOrNull {
                    it.sender.contains(cleanQuery, ignoreCase = true)
                }
            }
        }

        fun replyToMessage(targetMessage: ChatMessage, replyText: String): Boolean {
            val context = instanceRef?.get() ?: return false
            val action = targetMessage.replyAction ?: return false
            val remoteInput = targetMessage.remoteInput ?: return false
            val cleanReply = replyText.trim()
            if (cleanReply.isEmpty()) return false

            return try {
                val fillInIntent = Intent()
                val resultsBundle = Bundle().apply {
                    putCharSequence(remoteInput.resultKey, cleanReply)
                }
                RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillInIntent, resultsBundle)
                action.actionIntent.send(context, 0, fillInIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun friendlyAppName(packageName: String): String {
            return when {
                packageName.contains("whatsapp") -> "WhatsApp"
                packageName.contains("telegram") -> "Telegram"
                packageName.contains("messaging") || packageName.contains("mms") -> "SMS"
                packageName.contains("orca") -> "Messenger"
                packageName.contains("instagram") -> "Instagram"
                packageName.contains("line") -> "LINE"
                packageName.contains("discord") -> "Discord"
                else -> packageName.substringAfterLast('.')
            }
        }
    }
}
