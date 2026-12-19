package com.ultrondroid.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ultrondroid.assistant.accessibility.UltronAccessibilityService
import com.ultrondroid.assistant.data.ChatLogEntry
import com.ultrondroid.assistant.data.DatabaseHelper
import com.ultrondroid.assistant.data.EdgeTtsVoice
import com.ultrondroid.assistant.data.LanguageMode
import com.ultrondroid.assistant.data.LlmProvider
import com.ultrondroid.assistant.data.OrbState
import com.ultrondroid.assistant.data.PrefsManager
import com.ultrondroid.assistant.data.ReminderItem
import com.ultrondroid.assistant.data.WakeWordStatus
import com.ultrondroid.assistant.network.LlmClient
import com.ultrondroid.assistant.network.TelegramBotClient
import com.ultrondroid.assistant.network.WebToolClient
import com.ultrondroid.assistant.notification.ChatMessage
import com.ultrondroid.assistant.notification.UltronNotificationListenerService
import com.ultrondroid.assistant.reminder.ReminderScheduler
import com.ultrondroid.assistant.router.LocalCommandRouter
import com.ultrondroid.assistant.service.FloatingOrbService
import com.ultrondroid.assistant.ui.components.UltronRedOrb
import com.ultrondroid.assistant.ui.theme.UltronColors
import com.ultrondroid.assistant.ui.theme.UltronDroidTheme
import com.ultrondroid.assistant.voice.VoiceManager
import com.ultrondroid.assistant.voice.WakeWordManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            UltronDroidTheme {
                UltronDashboardScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UltronDashboardScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val prefs = remember { PrefsManager(context) }
    val db = remember { DatabaseHelper(context) }
    val llmClient = remember { LlmClient(prefs) }
    val telegramClient = remember { TelegramBotClient(prefs) }
    val webToolClient = remember { WebToolClient(prefs) }
    val router = remember { LocalCommandRouter(context, prefs, db, llmClient, telegramClient) }
    val testVoiceManager = remember { VoiceManager(context, prefs) }

    DisposableEffect(Unit) {
        onDispose { testVoiceManager.release() }
    }

    val orbState by FloatingOrbService.orbState.collectAsState()
    val wakeStatus by FloatingOrbService.wakeWordStatus.collectAsState()
    val wakeDetail by FloatingOrbService.wakeWordDetail.collectAsState()
    val wakeModelStatusFlow by FloatingOrbService.wakeWordModelStatus.collectAsState()
    val wakeModelReadyFlow by FloatingOrbService.wakeWordModelReady.collectAsState()
    val lastResponse by FloatingOrbService.lastResponse.collectAsState()
    val incomingChats by UltronNotificationListenerService.recentMessagesFlow.collectAsState()
    val ttsStatus by VoiceManager.ttsStatusFlow.collectAsState()
    val memoryCount by LlmClient.memoryCountFlow.collectAsState()

    // Permission states
    var hasMicPermission by remember { mutableStateOf(checkMicPermission(context)) }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember { mutableStateOf(checkNotificationPermission(context)) }
    var isAccessibilityActive by remember { mutableStateOf(UltronAccessibilityService.isServiceEnabled()) }
    var isNotificationListenerActive by remember {
        mutableStateOf(UltronNotificationListenerService.isServiceEnabled(context))
    }
    var isBatteryIgnored by remember { mutableStateOf(checkBatteryOptimizationIgnored(context)) }

    // Editable settings states
    var allowScreenControl by remember { mutableStateOf(prefs.isScreenControlAllowed()) }
    var chatConfirmGate by remember { mutableStateOf(prefs.isApprovalGateEnabled()) }
    var wakeWordTriggers by remember { mutableStateOf(prefs.getWakeWordTriggers()) }
    var wakeWordEnabled by remember { mutableStateOf(prefs.isWakeWordEnabled()) }
    var localModelAvailable by remember { mutableStateOf(WakeWordManager.checkModelAvailable(context)) }
    var autoListenEnabled by remember { mutableStateOf(prefs.isAutoListenEnabled()) }

    var selectedProvider by remember { mutableStateOf(prefs.getLlmProvider()) }
    var llmApiKey by remember { mutableStateOf(prefs.getLlmApiKey()) }
    var llmModel by remember { mutableStateOf(prefs.getLlmModel()) }
    var languageMode by remember { mutableStateOf(prefs.getLanguageMode()) }
    var edgeTtsBridgeEnabled by remember { mutableStateOf(prefs.isEdgeTtsBridgeEnabled()) }
    var edgeTtsBridgeUrl by remember { mutableStateOf(prefs.getEdgeTtsBridgeUrl()) }
    var edgeTtsVoice by remember { mutableStateOf(prefs.getEdgeTtsVoice()) }
    var voiceDropdownExpanded by remember { mutableStateOf(false) }
    var bridgeHealthStatus by remember { mutableStateOf("Status Bridge: Belum dicek") }
    var bridgeHealthOk by remember { mutableStateOf<Boolean?>(null) }
    var isCheckingBridge by remember { mutableStateOf(false) }

    var tgBotToken by remember { mutableStateOf(prefs.getTelegramBotToken()) }
    var tgChatId by remember { mutableStateOf(prefs.getTelegramChatId()) }
    var tgListenerEnabled by remember { mutableStateOf(prefs.isTelegramListenerEnabled()) }

    // Interactive command bar & lists
    var manualCommand by remember { mutableStateOf("") }
    var isSendingManual by remember { mutableStateOf(false) }
    var reminders by remember { mutableStateOf(db.getAllReminders()) }
    var chatLogs by remember { mutableStateOf(db.getRecentChatLogs(20)) }

    fun refreshLocalData() {
        reminders = db.getAllReminders()
        chatLogs = db.getRecentChatLogs(20)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = checkMicPermission(context)
                hasOverlayPermission = Settings.canDrawOverlays(context)
                hasNotificationPermission = checkNotificationPermission(context)
                isAccessibilityActive = UltronAccessibilityService.isServiceEnabled()
                isNotificationListenerActive = UltronNotificationListenerService.isServiceEnabled(context)
                isBatteryIgnored = checkBatteryOptimizationIgnored(context)
                localModelAvailable = WakeWordManager.checkModelAvailable(context)
                refreshLocalData()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
    }

    Scaffold(
        containerColor = UltronColors.DeepVoid
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Hero HUD Orb Header
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "ULTRONDROID",
                        style = MaterialTheme.typography.headlineMedium,
                        color = UltronColors.TextPrimary
                    )
                    Text(
                        text = "STATUS: ${orbState.labelId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = UltronColors.BrightRed
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Box(
                        modifier = Modifier.clickable {
                            if (hasMicPermission) {
                                startOrbService(context, FloatingOrbService.ACTION_TRIGGER_LISTEN)
                            } else {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    ) {
                        UltronRedOrb(state = orbState, size = 180.dp)
                    }

                    if (!lastResponse.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = lastResponse.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UltronColors.TextSecondary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (!hasMicPermission) {
                                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    return@Button
                                }
                                startOrbService(context, FloatingOrbService.ACTION_REFRESH_OVERLAY)
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = UltronColors.CoreRed)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Aktifkan Orb")
                        }

                        OutlinedButton(
                            onClick = {
                                startOrbService(context, FloatingOrbService.ACTION_STOP_SERVICE)
                            },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, UltronColors.BorderCrimson),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = UltronColors.TextPrimary)
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Hentikan")
                        }
                    }
                }
            }

            // Quick Text Command Tester
            item {
                HudCard(title = "Perintah Cepat (Suara / Teks)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = manualCommand,
                            onValueChange = { manualCommand = it },
                            placeholder = { Text("Contoh: ingatkan saya minum obat dalam 10 menit") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = hudTextFieldColors()
                        )
                        IconButton(
                            onClick = {
                                if (hasMicPermission) {
                                    startOrbService(context, FloatingOrbService.ACTION_TRIGGER_LISTEN)
                                } else {
                                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = "Bicara", tint = UltronColors.BrightRed)
                        }
                        IconButton(
                            enabled = !isSendingManual && manualCommand.isNotBlank(),
                            onClick = {
                                val textToSend = manualCommand.trim()
                                manualCommand = ""
                                isSendingManual = true
                                scope.launch(Dispatchers.IO) {
                                    val result = router.handleInput(textToSend)
                                    withContext(Dispatchers.Main) {
                                        isSendingManual = false
                                        refreshLocalData()
                                        Toast.makeText(context, result.replyText, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Default.Send, contentDescription = "Kirim", tint = UltronColors.CoreRed)
                        }
                    }
                }
            }

            // 2. Permissions & Background Stability Panel
            item {
                HudCard(title = "Izin Sistem & Stabilitas Latar Belakang") {
                    PermissionRow(
                        label = "Mikrofon (STT & Wake Word)",
                        granted = hasMicPermission,
                        actionLabel = if (hasMicPermission) "Aktif" else "Izinkan",
                        onClick = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )
                    PermissionRow(
                        label = "Overlay Mengambang (SYSTEM_ALERT_WINDOW)",
                        granted = hasOverlayPermission,
                        actionLabel = if (hasOverlayPermission) "Aktif" else "Buka Izin",
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            context.startActivity(intent)
                        }
                    )
                    PermissionRow(
                        label = "Notifikasi (Android 13+)",
                        granted = hasNotificationPermission,
                        actionLabel = if (hasNotificationPermission) "Aktif" else "Izinkan",
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    )
                    PermissionRow(
                        label = "Layanan Aksesibilitas",
                        granted = isAccessibilityActive,
                        actionLabel = if (isAccessibilityActive) "Terhubung" else "Buka Pengaturan",
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    )
                    PermissionRow(
                        label = "Akses Notifikasi (Balas Chat)",
                        granted = isNotificationListenerActive,
                        actionLabel = if (isNotificationListenerActive) "Aktif" else "Nonaktif",
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }
                    )
                    PermissionRow(
                        label = "Optimasi Baterai (Anti-Kill)",
                        granted = isBatteryIgnored,
                        actionLabel = if (isBatteryIgnored) "Optimal" else "Nonaktifkan",
                        onClick = { requestIgnoreBatteryOptimizations(context) }
                    )

                    HorizontalDivider(color = UltronColors.BorderCrimson, modifier = Modifier.padding(vertical = 8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Izinkan Aksi Layar Otomatis",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "Approval gate untuk klik, gulir, tangkap layar, dan baca layar.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = allowScreenControl,
                            onCheckedChange = { checked ->
                                allowScreenControl = checked
                                prefs.setScreenControlAllowed(checked)
                            },
                            colors = hudSwitchColors()
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Konfirmasi Sebelum Kirim Chat (Approval Gate)",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "Minta konfirmasi suara sebelum membalas WhatsApp/Telegram/SMS.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = chatConfirmGate,
                            onCheckedChange = { checked ->
                                chatConfirmGate = checked
                                prefs.setApprovalGateEnabled(checked)
                            },
                            colors = hudSwitchColors()
                        )
                    }
                }
            }

            item {
                HudCard(title = "Pesan Masuk Terakhir (${incomingChats.size})") {
                    if (incomingChats.isEmpty()) {
                        Text(
                            text = if (isNotificationListenerActive) {
                                "Menunggu notifikasi chat masuk (WhatsApp, Telegram, atau SMS)."
                            } else {
                                "Aktifkan Akses Notifikasi di atas agar UltronDroid dapat membaca & membalas chat."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = UltronColors.TextSecondary
                        )
                    } else {
                        incomingChats.take(3).forEach { msg ->
                            IncomingChatPreviewRow(msg)
                            HorizontalDivider(
                                color = UltronColors.BorderCrimson.copy(alpha = 0.5f),
                                modifier = Modifier.padding(vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // 3. Wake Word (Offline & Gratis - Vosk)
            item {
                HudCard(title = "Wake Word (Offline & Gratis)") {
                    val statusColor = when (wakeStatus) {
                        WakeWordStatus.ACTIVE -> UltronColors.NominalGreen
                        WakeWordStatus.PAUSED -> UltronColors.WarningAmber
                        WakeWordStatus.ERROR -> UltronColors.BrightRed
                        WakeWordStatus.DISABLED -> UltronColors.TextSecondary
                    }
                    val modelReady = wakeModelReadyFlow ?: localModelAvailable
                    val modelLabel = wakeModelStatusFlow ?: if (localModelAvailable) {
                        "Model siap"
                    } else {
                        "Model belum ditemukan"
                    }

                    Text(
                        text = "Engine: Vosk Offline (Tanpa AccessKey)",
                        style = MaterialTheme.typography.labelSmall,
                        color = UltronColors.BrightRed
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Status Model: $modelLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (modelReady) UltronColors.NominalGreen else UltronColors.WarningAmber
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Status: ${wakeStatus.label}" + if (!wakeDetail.isNullOrBlank()) " — $wakeDetail" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Aktifkan Wake Word (\"Ultron\")",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "100% gratis, offline, tanpa suara beep sistem. Letakkan model di filesDir/vosk-model atau assets/model-en-us.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = wakeWordEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled && !hasMicPermission) {
                                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    return@Switch
                                }
                                wakeWordEnabled = enabled
                                prefs.setWakeWordEnabled(enabled)
                                startOrbService(context, FloatingOrbService.ACTION_SYNC_CONFIG)
                            },
                            colors = hudSwitchColors()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedTextField(
                        value = wakeWordTriggers,
                        onValueChange = { updated ->
                            wakeWordTriggers = updated
                            prefs.setWakeWordTriggers(updated)
                        },
                        label = { Text("Kata Pemicu (Opsional)") },
                        placeholder = { Text(PrefsManager.DEFAULT_WAKE_WORD_TRIGGERS) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )
                }
            }

            // 4. AI Model & Conversation Settings
            item {
                HudCard(
                    title = "Pengaturan AI & Percakapan",
                    trailingAction = {
                        TextButton(
                            onClick = {
                                LlmClient.clearHistory()
                                startOrbService(context, FloatingOrbService.ACTION_RESET_MEMORY)
                                Toast.makeText(context, "Memori percakapan AI direset.", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            val turns = memoryCount / 2
                            Text(
                                text = if (turns > 0) "Reset Memori ($turns/6)" else "Reset Memori",
                                color = UltronColors.BrightRed
                            )
                        }
                    }
                ) {
                    Text(
                        text = "Provider LLM",
                        style = MaterialTheme.typography.labelSmall,
                        color = UltronColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LlmProvider.entries.forEach { provider ->
                            val selected = selectedProvider == provider
                            OutlinedButton(
                                onClick = {
                                    selectedProvider = provider
                                    prefs.setLlmProvider(provider)
                                    llmModel = provider.defaultModel
                                    prefs.setLlmModel(provider.defaultModel)
                                },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) UltronColors.CoreRed else UltronColors.BorderCrimson
                                ),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (selected) UltronColors.DarkCrimson else Color.Transparent,
                                    contentColor = UltronColors.TextPrimary
                                )
                            ) {
                                Text(provider.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = llmApiKey,
                        onValueChange = {
                            llmApiKey = it
                            prefs.setLlmApiKey(it)
                        },
                        label = { Text("API Key (${selectedProvider.label})") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = llmModel,
                        onValueChange = {
                            llmModel = it
                            prefs.setLlmModel(it)
                        },
                        label = { Text("Nama Model AI") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Bahasa STT & TTS",
                        style = MaterialTheme.typography.labelSmall,
                        color = UltronColors.TextSecondary
                    )
                    LanguageMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    languageMode = mode
                                    prefs.setLanguageMode(mode)
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = languageMode == mode,
                                onClick = {
                                    languageMode = mode
                                    prefs.setLanguageMode(mode)
                                },
                                colors = RadioButtonDefaults.colors(selectedColor = UltronColors.CoreRed)
                            )
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextPrimary
                            )
                        }
                    }

                    HorizontalDivider(
                        color = UltronColors.BorderCrimson,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Mode Percakapan Lanjutan (Auto-Listen)",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "Otomatis buka mikrofon 1 putaran setelah TTS selesai; berhenti saat hening atau ucapkan \"stop/cukup/terima kasih/selesai/batal\".",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = autoListenEnabled,
                            onCheckedChange = { enabled ->
                                autoListenEnabled = enabled
                                prefs.setAutoListenEnabled(enabled)
                            },
                            colors = hudSwitchColors()
                        )
                    }
                }
            }

            // 5. Termux Bridge & Neural Voice Panel
            item {
                HudCard(title = "Pengaturan Bridge & Suara (Termux)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Gunakan Edge TTS Bridge (Persis OpenUltron)",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "Memanggil server Python lokal di Termux untuk /tts, /weather, /search, dan /health; otomatis fallback jika offline.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = edgeTtsBridgeEnabled,
                            onCheckedChange = { enabled ->
                                edgeTtsBridgeEnabled = enabled
                                prefs.setEdgeTtsBridgeEnabled(enabled)
                            },
                            colors = hudSwitchColors()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedTextField(
                        value = edgeTtsBridgeUrl,
                        onValueChange = { updated ->
                            edgeTtsBridgeUrl = updated
                            prefs.setEdgeTtsBridgeUrl(updated)
                        },
                        enabled = edgeTtsBridgeEnabled,
                        label = { Text("Base URL Server Termux") },
                        placeholder = { Text(PrefsManager.DEFAULT_EDGE_TTS_BRIDGE_URL) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val healthTint = when (bridgeHealthOk) {
                            true -> UltronColors.NominalGreen
                            false -> UltronColors.WarningAmber
                            null -> UltronColors.TextSecondary
                        }
                        Text(
                            text = bridgeHealthStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = healthTint,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            enabled = !isCheckingBridge,
                            onClick = {
                                val normalized = PrefsManager.normalizeBridgeBaseUrl(edgeTtsBridgeUrl)
                                edgeTtsBridgeUrl = normalized
                                prefs.setEdgeTtsBridgeUrl(normalized)
                                isCheckingBridge = true
                                bridgeHealthOk = null
                                bridgeHealthStatus = "Mengecek $normalized/health..."
                                scope.launch(Dispatchers.IO) {
                                    val result = webToolClient.checkHealth()
                                    withContext(Dispatchers.Main) {
                                        isCheckingBridge = false
                                        result.fold(
                                            onSuccess = { body ->
                                                bridgeHealthOk = true
                                                bridgeHealthStatus = "Bridge Online: $body"
                                            },
                                            onFailure = { err ->
                                                bridgeHealthOk = false
                                                bridgeHealthStatus = "Bridge Offline: ${err.message ?: "tidak terjangkau"}"
                                            }
                                        )
                                    }
                                }
                            },
                            border = BorderStroke(1.dp, UltronColors.BorderCrimson),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = UltronColors.BrightRed)
                        ) {
                            Text(if (isCheckingBridge) "Cek..." else "Cek Koneksi")
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    ExposedDropdownMenuBox(
                        expanded = voiceDropdownExpanded,
                        onExpandedChange = { if (edgeTtsBridgeEnabled) voiceDropdownExpanded = !voiceDropdownExpanded }
                    ) {
                        OutlinedTextField(
                            value = edgeTtsVoice.voiceId,
                            onValueChange = {},
                            readOnly = true,
                            enabled = edgeTtsBridgeEnabled,
                            label = { Text("Pilihan Suara Neural") },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceDropdownExpanded)
                            },
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth(),
                            colors = hudTextFieldColors()
                        )

                        ExposedDropdownMenu(
                            expanded = voiceDropdownExpanded,
                            onDismissRequest = { voiceDropdownExpanded = false },
                            containerColor = UltronColors.SurfaceElevated
                        ) {
                            EdgeTtsVoice.entries.forEach { voiceOption ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = voiceOption.voiceId,
                                            color = UltronColors.TextPrimary
                                        )
                                    },
                                    onClick = {
                                        edgeTtsVoice = voiceOption
                                        prefs.setEdgeTtsVoice(voiceOption)
                                        voiceDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val sampleText = if (edgeTtsVoice == EdgeTtsVoice.ANDREW_US) {
                                "UltronDroid neural voice bridge is online and ready."
                            } else {
                                "Sistem suara neural UltronDroid aktif dan siap melayani perintah."
                            }
                            testVoiceManager.speak(sampleText) {}
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = UltronColors.DarkCrimson)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Tes Suara Neural", color = UltronColors.BrightRed)
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    val statusLabel = ttsStatus ?: if (edgeTtsBridgeEnabled) {
                        "Status TTS: Siap (${edgeTtsVoice.voiceId})"
                    } else {
                        "Status TTS: Menggunakan TTS perangkat"
                    }
                    val statusTint = when {
                        statusLabel.contains("gagal", ignoreCase = true) ||
                            statusLabel.contains("offline", ignoreCase = true) ||
                            statusLabel.contains("timeout", ignoreCase = true) ||
                            statusLabel.contains("error", ignoreCase = true) ||
                            statusLabel.contains("tidak valid", ignoreCase = true) ||
                            statusLabel.contains("kosong", ignoreCase = true) -> UltronColors.WarningAmber
                        statusLabel.contains("berhasil", ignoreCase = true) -> UltronColors.NominalGreen
                        else -> UltronColors.TextSecondary
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusTint
                    )
                }
            }

            // 5. Telegram Bot Configuration
            item {
                HudCard(title = "Integrasi Bot Telegram") {
                    OutlinedTextField(
                        value = tgBotToken,
                        onValueChange = {
                            tgBotToken = it
                            prefs.setTelegramBotToken(it)
                        },
                        label = { Text("Telegram Bot Token") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = tgChatId,
                        onValueChange = {
                            tgChatId = it
                            prefs.setTelegramChatId(it)
                        },
                        label = { Text("Owner Chat ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = hudTextFieldColors()
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Telegram Listener Aktif",
                                style = MaterialTheme.typography.titleMedium,
                                color = UltronColors.TextPrimary
                            )
                            Text(
                                text = "Menerima perintah remote hanya dari Chat ID pemilik.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UltronColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = tgListenerEnabled,
                            onCheckedChange = { enabled ->
                                tgListenerEnabled = enabled
                                prefs.setTelegramListenerEnabled(enabled)
                                startOrbService(context, FloatingOrbService.ACTION_SYNC_CONFIG)
                            },
                            colors = hudSwitchColors()
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val res = telegramClient.sendMessage(
                                    "UltronDroid aktif dan terhubung dari perangkat Android Anda.",
                                    overrideToken = tgBotToken,
                                    overrideChatId = tgChatId
                                )
                                withContext(Dispatchers.Main) {
                                    val msg = if (res.isSuccess) {
                                        "Pesan tes Telegram berhasil dikirim."
                                    } else {
                                        "Gagal: ${res.exceptionOrNull()?.message}"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = UltronColors.DarkCrimson)
                    ) {
                        Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Tes Kirim Telegram", color = UltronColors.BrightRed)
                    }
                }
            }

            // 6. Active Reminders (SQLite)
            item {
                HudCard(
                    title = "Pengingat Terjadwal (${reminders.size})",
                    trailingAction = {
                        IconButton(onClick = { refreshLocalData() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Muat ulang", tint = UltronColors.BrightRed)
                        }
                    }
                ) {
                    if (reminders.isEmpty()) {
                        Text(
                            text = "Belum ada pengingat. Ucapkan \"Ingatkan saya rapat jam 14:30\".",
                            style = MaterialTheme.typography.bodyMedium,
                            color = UltronColors.TextSecondary
                        )
                    } else {
                        reminders.forEach { item ->
                            ReminderRow(
                                item = item,
                                onToggleDone = { checked ->
                                    db.markReminderDone(item.id, checked)
                                    if (checked) {
                                        ReminderScheduler.cancel(context, item.id)
                                    } else {
                                        ReminderScheduler.schedule(context, item.id, item.title, item.triggerTimeMillis)
                                    }
                                    refreshLocalData()
                                },
                                onDelete = {
                                    ReminderScheduler.cancel(context, item.id)
                                    db.deleteReminder(item.id)
                                    refreshLocalData()
                                }
                            )
                        }
                    }
                }
            }

            // 7. Chat Log History (SQLite)
            item {
                HudCard(
                    title = "Riwayat Log Chat (${chatLogs.size})",
                    trailingAction = {
                        TextButton(
                            onClick = {
                                db.clearChatLogs()
                                refreshLocalData()
                            }
                        ) {
                            Text("Hapus Log", color = UltronColors.BrightRed)
                        }
                    }
                ) {
                    if (chatLogs.isEmpty()) {
                        Text(
                            text = "Riwayat percakapan masih kosong.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = UltronColors.TextSecondary
                        )
                    } else {
                        chatLogs.forEach { log ->
                            ChatLogRow(log)
                            HorizontalDivider(
                                color = UltronColors.BorderCrimson.copy(alpha = 0.5f),
                                modifier = Modifier.padding(vertical = 4.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun HudCard(
    title: String,
    trailingAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = UltronColors.SurfaceCard),
        border = BorderStroke(1.dp, UltronColors.BorderCrimson)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = UltronColors.BrightRed,
                    fontWeight = FontWeight.SemiBold
                )
                trailingAction?.invoke()
            }
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun PermissionRow(
    label: String,
    granted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = if (granted) UltronColors.NominalGreen else UltronColors.TextSecondary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = UltronColors.TextPrimary
            )
        }
        TextButton(onClick = onClick) {
            Text(
                text = actionLabel,
                color = if (granted) UltronColors.NominalGreen else UltronColors.BrightRed
            )
        }
    }
}

@Composable
private fun ReminderRow(
    item: ReminderItem,
    onToggleDone: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val timeLabel = remember(item.triggerTimeMillis) {
        SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(item.triggerTimeMillis))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = item.isDone,
            onCheckedChange = onToggleDone,
            colors = CheckboxDefaults.colors(
                checkedColor = UltronColors.CoreRed,
                uncheckedColor = UltronColors.TextSecondary
            )
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (item.isDone) UltronColors.TextSecondary else UltronColors.TextPrimary,
                textDecoration = if (item.isDone) TextDecoration.LineThrough else TextDecoration.None
            )
            Text(
                text = timeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = UltronColors.BrightRed
            )
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Default.Delete, contentDescription = "Hapus", tint = UltronColors.TextSecondary)
        }
    }
}

@Composable
private fun IncomingChatPreviewRow(msg: ChatMessage) {
    val appName = remember(msg.appPackage) {
        UltronNotificationListenerService.friendlyAppName(msg.appPackage)
    }
    val timeLabel = remember(msg.timestamp) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(msg.timestamp))
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${msg.sender} · $appName",
                style = MaterialTheme.typography.labelSmall,
                color = UltronColors.BrightRed
            )
            Text(
                text = timeLabel,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = UltronColors.TextSecondary
            )
        }
        Text(
            text = msg.text,
            style = MaterialTheme.typography.bodyMedium,
            color = UltronColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ChatLogRow(log: ChatLogEntry) {
    val timeLabel = remember(log.timestampMillis) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestampMillis))
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = log.role,
                style = MaterialTheme.typography.labelSmall,
                color = if (log.role == "ULTRON") UltronColors.BrightRed else UltronColors.TextSecondary
            )
            Text(
                text = timeLabel,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = UltronColors.TextSecondary
            )
        }
        Text(
            text = log.message,
            style = MaterialTheme.typography.bodyMedium,
            color = UltronColors.TextPrimary
        )
    }
}

@Composable
private fun hudTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = UltronColors.CoreRed,
    unfocusedBorderColor = UltronColors.BorderCrimson,
    focusedLabelColor = UltronColors.BrightRed,
    unfocusedLabelColor = UltronColors.TextSecondary,
    focusedTextColor = UltronColors.TextPrimary,
    unfocusedTextColor = UltronColors.TextPrimary,
    cursorColor = UltronColors.CoreRed
)

@Composable
private fun hudSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = UltronColors.CoreRed,
    uncheckedThumbColor = UltronColors.TextSecondary,
    uncheckedTrackColor = UltronColors.SurfaceElevated
)

private fun startOrbService(context: Context, action: String) {
    val intent = Intent(context, FloatingOrbService::class.java).apply {
        this.action = action
    }
    if (action == FloatingOrbService.ACTION_STOP_SERVICE) {
        context.startService(intent)
    } else {
        ContextCompat.startForegroundService(context, intent)
    }
}

private fun checkMicPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun checkBatteryOptimizationIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Buka Pengaturan Aplikasi > Baterai untuk menonaktifkan pembatasan.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
