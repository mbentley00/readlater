package com.readlater.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.unit.sp
import com.readlater.app.BuildConfig
import com.readlater.app.R
import com.readlater.app.ReadLaterApp
import com.readlater.app.tts.TtsService
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/** Pre-filled default so a fresh install only needs username + password. */
private const val DEFAULT_SERVER_URL = "https://readlater-mbent.fly.dev"

private const val SHERPA_ENGINE = "com.k2fsa.sherpa.onnx.tts.engine"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ReadLaterApp
    val settings = app.settings
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val appName = androidx.compose.ui.res.stringResource(R.string.app_name)

    var url by remember { mutableStateOf(settings.serverUrl.ifBlank { DEFAULT_SERVER_URL }) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf(settings.token) }
    var rate by remember { mutableStateOf(settings.ttsSpeechRate) }
    var serverRate by remember { mutableStateOf(settings.serverSpeechRate) }
    var podcastRate by remember { mutableStateOf(settings.podcastSpeed) }
    var busy by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    fun save() {
        settings.serverUrl = url
        settings.token = token
        url = settings.serverUrl // reflect trailing-slash trimming
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("Server", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Server URL") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Signing in fetches your account's API token and stores it — " +
                    "your password is not saved on this device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy && username.isNotBlank() && password.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            testResult = try {
                                val newToken = app.apiClient.login(url, username.trim(), password)
                                settings.serverUrl = url
                                settings.token = newToken
                                token = newToken
                                password = ""
                                url = settings.serverUrl
                                "Signed in as ${username.trim()} — connected."
                            } catch (e: Exception) {
                                "Sign-in failed: ${e.message ?: "unknown error"}"
                            }
                            busy = false
                        }
                    }
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text("Sign in")
                    }
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        save()
                        scope.launch {
                            busy = true
                            testResult = try {
                                if (app.apiClient.health()) {
                                    "Connected — server is healthy."
                                } else {
                                    "Server responded, but reported not healthy."
                                }
                            } catch (e: Exception) {
                                "Connection failed: ${e.message ?: "unknown error"}"
                            }
                            busy = false
                        }
                    }
                ) {
                    Text("Test connection")
                }
            }
            testResult?.let { result ->
                Text(
                    text = result,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (result.startsWith("Connected") || result.startsWith("Signed in")) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }

            OutlinedTextField(
                value = token,
                onValueChange = {
                    token = it
                    settings.token = it
                },
                label = { Text("Access token (advanced — set by Sign in)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // The other app of the pair (Earmark ↔ Hark) shares its sign-in:
            // done by itself on first open, and here on demand (e.g. after
            // signing in to a different account over there).
            val siblingName = if (BuildConfig.PODCAST_APP) "Earmark" else "Hark"
            var sibling by remember { mutableStateOf<Pair<String, String>?>(null) }
            LaunchedEffect(Unit) {
                sibling = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.readlater.app.AccountProvider.siblingAccount(context)
                }
            }
            sibling?.takeIf { it.first != settings.serverUrl || it.second != token }?.let { (sUrl, sToken) ->
                OutlinedButton(onClick = {
                    settings.serverUrl = sUrl
                    settings.token = sToken
                    url = settings.serverUrl
                    token = sToken
                    testResult = "Signed in with $siblingName's account — connected."
                }) { Text("Use $siblingName's sign-in") }
            }

            HorizontalDivider()

            Text("Text to speech", style = MaterialTheme.typography.titleMedium)

            // Server voice (Kokoro) — higher-quality audio synthesized on the
            // server and streamed to the app segment by segment as it plays;
            // falls back to the device engine when the server can't be reached.
            var serverVoice by remember { mutableStateOf(settings.useServerVoice) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Server voice (Kokoro)", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Higher-quality neural voice, synthesized on the server and " +
                            "streamed as it plays. Needs a connection; falls back to the " +
                            "device voice without one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = serverVoice, onCheckedChange = {
                    serverVoice = it
                    settings.useServerVoice = it
                })
            }
            if (!serverVoice) {
                Text(
                    "With server voice off, the engine and voice below are used.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Engine + voice pickers. A probe TextToSpeech instance (recreated
            // when the engine changes) enumerates voices and plays previews.
            var enginePref by remember { mutableStateOf(settings.ttsEngine) }
            var voicePref by remember { mutableStateOf(settings.ttsVoice) }
            var engines by remember { mutableStateOf<List<TextToSpeech.EngineInfo>>(emptyList()) }
            var voiceNames by remember { mutableStateOf<List<String>>(emptyList()) }
            var probe by remember { mutableStateOf<TextToSpeech?>(null) }

            val resolvedEngine = enginePref.ifBlank {
                if (runCatching { context.packageManager.getPackageInfo(SHERPA_ENGINE, 0) }.isSuccess) SHERPA_ENGINE else ""
            }
            DisposableEffect(resolvedEngine) {
                var instance: TextToSpeech? = null
                val listener = TextToSpeech.OnInitListener { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        probe = instance
                        engines = instance?.engines ?: emptyList()
                        voiceNames = runCatching {
                            instance?.voices
                                ?.filter { it.locale.language == Locale.getDefault().language }
                                ?.map { it.name }?.sorted()
                        }.getOrNull() ?: emptyList()
                    }
                }
                instance = if (resolvedEngine.isBlank()) TextToSpeech(context, listener)
                else TextToSpeech(context, listener, resolvedEngine)
                onDispose {
                    probe = null
                    instance?.shutdown()
                }
            }

            var engineMenuOpen by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Engine", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.width(64.dp))
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(onClick = { engineMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = engines.firstOrNull { it.name == resolvedEngine }?.label
                                ?: if (enginePref.isBlank()) "Auto" else enginePref,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DropdownMenu(expanded = engineMenuOpen, onDismissRequest = { engineMenuOpen = false }) {
                        DropdownMenuItem(text = { Text("Auto (prefer neural)") }, onClick = {
                            enginePref = ""; voicePref = ""
                            settings.ttsEngine = ""; settings.ttsVoice = ""
                            engineMenuOpen = false
                        })
                        engines.forEach { e ->
                            DropdownMenuItem(text = { Text(e.label) }, onClick = {
                                enginePref = e.name; voicePref = ""
                                settings.ttsEngine = e.name; settings.ttsVoice = ""
                                engineMenuOpen = false
                            })
                        }
                    }
                }
            }

            var voiceMenuOpen by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Voice", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.width(64.dp))
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(onClick = { voiceMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (voicePref.isBlank()) "Auto (best quality)" else voicePref,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DropdownMenu(expanded = voiceMenuOpen, onDismissRequest = { voiceMenuOpen = false }) {
                        DropdownMenuItem(text = { Text("Auto (best quality)") }, onClick = {
                            voicePref = ""; settings.ttsVoice = ""
                            voiceMenuOpen = false
                        })
                        voiceNames.forEach { v ->
                            DropdownMenuItem(text = { Text(v) }, onClick = {
                                voicePref = v; settings.ttsVoice = v
                                voiceMenuOpen = false
                            })
                        }
                    }
                }
            }

            OutlinedButton(onClick = {
                val p = probe ?: return@OutlinedButton
                if (voicePref.isNotBlank()) {
                    runCatching { p.voices?.firstOrNull { it.name == voicePref } }.getOrNull()
                        ?.let { p.voice = it }
                }
                p.setSpeechRate(rate)
                p.speak(
                    "This is how your articles will sound in ReadLater.",
                    TextToSpeech.QUEUE_FLUSH, null, "preview"
                )
            }) {
                Text("Preview voice")
            }
            Text(
                text = "Voice changes apply when playback next starts. Install the sherpa " +
                    "neural engine from Settings on the web app for the best offline voice.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            SpeedRow(
                label = "Device voice speed",
                value = rate,
                onChange = { rate = it; settings.ttsSpeechRate = it }
            )
            SpeedRow(
                label = "Server voice speed",
                value = serverRate,
                onChange = { serverRate = it; settings.serverSpeechRate = it }
            )
            SpeedRow(
                label = "Podcast speed",
                value = podcastRate,
                max = 3.0f,
                onChange = { podcastRate = it; settings.podcastSpeed = it }
            )
            Text(
                text = "For episodes shared into the app, which play as themselves. With voice " +
                    "commands off, a triple tap on your earbuds skips ahead a minute in an episode.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            var voiceCommands by remember { mutableStateOf(settings.voiceCommands) }
            val micLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
            ) { granted -> if (!granted) scope.launch { snackbarHostState.showSnackbar("Voice commands need the microphone") } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Voice commands on triple tap", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Triple-tap your earbuds, wait for the beep, then say \"highlight\", " +
                            "\"next article\" (archives this one), \"go back\" or \"go forward\" " +
                            "(a paragraph, or 30 seconds of an episode), \"pause\" or \"play\". " +
                            "Off: a triple tap archives and skips. Applies from the next time you press play.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = voiceCommands, onCheckedChange = {
                    voiceCommands = it
                    settings.voiceCommands = it
                    if (it && androidx.core.content.ContextCompat.checkSelfPermission(
                            context, android.Manifest.permission.RECORD_AUDIO
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) micLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                })
            }
            var skipAds by remember { mutableStateOf(settings.skipPodcastAds) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Skip ad breaks", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Jumps over the sponsor reads and ad breaks found in an episode's " +
                            "transcript (30 seconds or longer). Takes effect the next time an episode starts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = skipAds, onCheckedChange = {
                    skipAds = it
                    settings.skipPodcastAds = it
                })
            }
            var podcastsTab by remember { mutableStateOf(settings.podcastsTab) }
            // Hark is nothing but podcasts, so there is no tab to turn off.
            if (!BuildConfig.PODCAST_APP) Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Podcasts tab", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Shows podcast episodes under their own Podcasts tab — " +
                            "which opens Hark when it's installed. They're never " +
                            "mixed into the article lists.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = podcastsTab, onCheckedChange = {
                    podcastsTab = it
                    settings.podcastsTab = it
                })
            }

            HorizontalDivider()

            PodcastFeedsSection(app, snackbarHostState)

            HorizontalDivider()

            Text("Background playback", style = MaterialTheme.typography.titleMedium)
            val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            // recomputed whenever the screen recomposes (e.g. returning from the
            // system dialog) so the status reflects the current grant.
            var batteryChecks by remember { mutableStateOf(0) }
            val ignoringBattery = remember(batteryChecks) {
                powerManager.isIgnoringBatteryOptimizations(context.packageName)
            }
            Text(
                text = if (ignoringBattery)
                    "Battery optimization is off for $appName — playback should keep running in the background."
                else
                    "Android may stop playback when $appName is in the background. Allow it to run unrestricted so listening isn't interrupted.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!ignoringBattery) {
                Button(onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                    batteryChecks++
                }) { Text("Allow background playback") }
            } else {
                Text("Allowed ✓", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }

            HorizontalDivider()

            Text("About", style = MaterialTheme.typography.titleMedium)
            var latest by remember { mutableStateOf<Pair<String, Int>?>(null) }
            LaunchedEffect(Unit) { latest = app.apiClient.latestAppVersion() }
            val updateAvailable = (latest?.second ?: 0) > BuildConfig.VERSION_CODE
            Text(
                text = "Version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})" + when {
                    latest == null -> ""
                    updateAvailable -> " — update available: ${latest?.first} (build ${latest?.second})"
                    else -> " — up to date"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (updateAvailable) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface
            )
            OutlinedButton(onClick = {
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(settings.apkDownloadUrl())
                        )
                    )
                }
            }) {
                Text(if (updateAvailable) "Download update" else "Download latest APK")
            }
            Text(
                text = if (BuildConfig.PODCAST_APP)
                    "Hark is Earmark's podcast app: the same account and server, just the " +
                        "episodes. Subscribe to shows above, or share an episode file here from " +
                        "your podcast player, and read or listen to its transcript. Articles " +
                        "stay in Earmark."
                else "Earmark is a self-hosted read-it-later client. Save articles with " +
                    "the ReadLater Firefox extension (or email them in) and they sync here " +
                    "for offline reading, highlighting and listening. Sign in with your " +
                    "account above; create accounts on the server's /signup page.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            // Live TTS event log — makes voice problems diagnosable.
            var showLog by remember { mutableStateOf(false) }
            val log by TtsService.debugLog.collectAsState()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Voice diagnostics", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide" else "Show") }
            }
            if (showLog) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("tts-log", log.joinToString("\n")))
                        scope.launch { snackbarHostState.showSnackbar("Log copied") }
                    }) { Text("Copy") }
                    OutlinedButton(onClick = { TtsService.clearDebugLog() }) { Text("Clear") }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (log.isEmpty()) "No TTS events yet — press play on an article."
                        else log.takeLast(80).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontSize = 11.sp
                        ),
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

/**
 * Podcast subscriptions, the same list as Settings on the web: add a feed URL,
 * see what each has brought in, unsubscribe, or check them all now.
 */
@Composable
private fun PodcastFeedsSection(app: ReadLaterApp, snackbarHostState: SnackbarHostState) {
    val scope = rememberCoroutineScope()
    var feeds by remember { mutableStateOf<List<com.readlater.app.data.RemoteFeed>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var feedUrl by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // text, isError

    suspend fun reload() {
        try {
            feeds = app.apiClient.listFeeds()
            loadError = null
        } catch (e: Exception) {
            loadError = "Couldn't load subscriptions: ${e.message ?: "unknown error"}"
        }
    }
    LaunchedEffect(Unit) { reload() }

    Text("Podcast subscriptions", style = MaterialTheme.typography.titleMedium)
    Text(
        "Paste a podcast's RSS feed. New episodes arrive by themselves, transcribed " +
            "and playing as themselves. Subscribing imports nothing: it starts with " +
            "the next episode published.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    OutlinedTextField(
        value = feedUrl,
        onValueChange = { feedUrl = it },
        label = { Text("Feed URL") },
        placeholder = { Text("https://example.com/podcast/rss") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth()
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            enabled = !busy && feedUrl.isNotBlank(),
            onClick = {
                scope.launch {
                    busy = true
                    message = "Reading that feed…" to false
                    message = try {
                        val added = app.apiClient.addFeed(feedUrl.trim())
                        feedUrl = ""
                        reload()
                        if (added.alreadySubscribed) "Already subscribed to that one." to false
                        else "Subscribed to ${added.title}. Its ${added.existingEpisodes} existing " +
                            "episode(s) are left alone; the next one published arrives here." to false
                    } catch (e: Exception) {
                        (e.message ?: "Couldn't subscribe to that.") to true
                    }
                    busy = false
                }
            }
        ) {
            if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            else Text("Subscribe")
        }
        if (!feeds.isNullOrEmpty()) {
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        message = "Checking…" to false
                        message = try {
                            val n = app.apiClient.checkFeeds()
                            reload()
                            (if (n > 0) "$n new episode(s) — transcribing now; they'll sync in shortly."
                            else "Nothing new.") to false
                        } catch (e: Exception) {
                            "Check failed: ${e.message ?: "unknown error"}" to true
                        }
                        busy = false
                    }
                }
            ) { Text("Check now") }
        }
    }
    message?.let { (text, isError) ->
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
    }
    loadError?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    val list = feeds
    if (list != null && list.isEmpty()) {
        Text(
            "No subscriptions yet.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    list?.forEach { feed ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(feed.title, style = MaterialTheme.typography.bodyLarge)
                val status = buildString {
                    append(if (feed.episodes > 0) "${feed.episodes} episode${if (feed.episodes == 1) "" else "s"}" else "nothing yet")
                    append(" · ")
                    append(
                        when {
                            feed.lastError != null -> feed.lastError
                            feed.lastCheckedAt != null -> "checked " + android.text.format.DateUtils
                                .getRelativeTimeSpanString(feed.lastCheckedAt)
                            else -> "not checked yet"
                        }
                    )
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (feed.lastError != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        try {
                            app.apiClient.deleteFeed(feed.id)
                            feeds = feeds?.filterNot { it.id == feed.id }
                        } catch (e: Exception) {
                            snackbarHostState.showSnackbar("Couldn't unsubscribe: ${e.message}")
                        }
                    }
                }
            ) { Text("Unsubscribe") }
        }
    }
}

/** A labelled speed slider (0.5x..[max] in 0.05 steps). */
@Composable
private fun SpeedRow(label: String, value: Float, max: Float = 2.0f, onChange: (Float) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(String.format(Locale.US, "%.2f×", value), style = MaterialTheme.typography.labelLarge)
        }
        Slider(
            value = value,
            onValueChange = { onChange((it * 20f).roundToInt() / 20f) },
            valueRange = 0.5f..max,
            steps = ((max - 0.5f) * 20f).roundToInt() - 1
        )
    }
}
