package com.readlater.app.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.session.MediaButtonReceiver
import com.readlater.app.MainActivity
import com.readlater.app.R
import com.readlater.app.ReadLaterApp
import com.readlater.app.data.Block
import com.readlater.app.data.HtmlParser
import com.readlater.app.data.isPodcast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Playback state published for the UI (ReaderScreen observes this). */
data class TtsPlaybackState(
    val articleId: String? = null,
    val paragraphIndex: Int = 0,
    val isPlaying: Boolean = false,
    /** Playing but no audio yet — checking the server / synthesizing / downloading. */
    val preparing: Boolean = false,
    /** True when the current audio is the server (Kokoro) voice, false for the device voice. */
    val serverVoice: Boolean = false,
    /** elapsedRealtime() at which the sleep timer will pause playback; 0 = no timer. */
    val sleepTimerEndsAt: Long = 0L,
    /** Binge mode: archive each article on completion and play the next. */
    val autoAdvance: Boolean = false,
    /** Playing a shared podcast episode's own audio (not a voice reading its transcript). */
    val podcast: Boolean = false,
    /** Sleep mode: a random long archive article at a fixed speed (see EXTRA_SPEED). */
    val sleepMode: Boolean = false
)

/**
 * Foreground service that reads an article aloud paragraph by paragraph, keeps
 * a partial wake lock so playback survives the screen turning off, and exposes
 * media controls through a MediaSession-styled notification.
 *
 * It is also a media browser service, which is what Android Auto (and Android's
 * own "resume media" cards) look for: without one an app isn't listed in the
 * car, and isn't offered for resumption when the phone connects. Auto binds to
 * it; everything else starts it.
 */
class TtsService : MediaBrowserServiceCompat() {

    companion object {
        const val ACTION_ATTACH = "com.readlater.app.tts.action.ATTACH"
        const val ACTION_PLAY = "com.readlater.app.tts.action.PLAY"
        const val ACTION_PAUSE = "com.readlater.app.tts.action.PAUSE"
        const val ACTION_RESUME = "com.readlater.app.tts.action.RESUME"
        const val ACTION_NEXT = "com.readlater.app.tts.action.NEXT"
        private const val CUSTOM_ARCHIVE_NEXT = "com.readlater.app.tts.custom.ARCHIVE_NEXT"
        private const val CUSTOM_RANDOM = "com.readlater.app.tts.custom.RANDOM"
        const val ACTION_PREV = "com.readlater.app.tts.action.PREV"
        const val ACTION_STOP = "com.readlater.app.tts.action.STOP"
        const val ACTION_SET_POSITION = "com.readlater.app.tts.action.SET_POSITION"
        const val ACTION_SET_SLEEP_TIMER = "com.readlater.app.tts.action.SET_SLEEP_TIMER"
        const val ACTION_TOGGLE_AUTO_ADVANCE = "com.readlater.app.tts.action.TOGGLE_AUTO_ADVANCE"
        /** The podcast speed setting changed: re-apply it from where playback is. */
        const val ACTION_SET_SPEED = "com.readlater.app.tts.action.SET_SPEED"
        /** Skip ahead in an episode by EXTRA_SKIP_MS (the reader's button). */
        const val ACTION_SKIP_AHEAD = "com.readlater.app.tts.action.SKIP_AHEAD"
        const val EXTRA_SKIP_MS = "skipMs"
        /** Archive the article currently playing and roll on to the next inbox
         *  article, playing it — the UI equivalent of the headset triple-tap, so
         *  archiving during a play-through continues the playlist instead of
         *  stopping it. */
        const val ACTION_ARCHIVE_AND_NEXT = "com.readlater.app.tts.action.ARCHIVE_AND_NEXT"

        const val EXTRA_ARTICLE_ID = "articleId"
        const val EXTRA_START_PARAGRAPH = "startParagraph"
        const val EXTRA_SLEEP_MINUTES = "sleepMinutes"

        /** On ACTION_PLAY: speak at this rate instead of the voice settings,
         *  without changing them — sleep mode. Lasts until Stop, or until a
         *  PLAY that sets the queue mode (EXTRA_AUTO_ADVANCE), i.e. a normal
         *  listen started from the reader. */
        const val EXTRA_SPEED = "speed"

        /** On ACTION_PLAY: also switch auto-advance on, so this article plays and
         *  then keeps going through the inbox. Only ever enables it — the
         *  internal PLAY that hops to the next article omits it and must not
         *  clear the mode it is running under. */
        const val EXTRA_AUTO_ADVANCE = "autoAdvance"

        /** On ACTION_PLAY: load the article but leave it paused (internal —
         *  archiving mid-queue while paused queues the next one up, silent). */
        private const val EXTRA_START_PAUSED = "startPaused"

        private const val CHANNEL_ID = "tts_playback"
        private const val NOTIFICATION_ID = 1001

        /** How far a triple headset tap skips ahead in a podcast episode. */
        /** A paragraph past both of these is "long": a highlight gesture takes
         *  a few sentences of it rather than the whole thing. */
        private const val LONG_PARAGRAPH_CHARS = 700
        private const val LONG_PARAGRAPH_SENTENCES = 5
        private val SENTENCE = Regex("""[^.!?]+(?:[.!?]+["”’)\]]*|$)\s*""")

        /**
         * The part of [text] a highlight gesture at character [at] should save:
         * all of it when it is short or the position is unknown (null);
         * otherwise the sentence at [at] with two before it (what you just
         * heard, which is usually what made you tap) and one after.
         */
        internal fun sentenceWindow(text: String, at: Int?): String {
            val sentences = SENTENCE.findAll(text).map { it.range }.toList()
            if (at == null || text.length <= LONG_PARAGRAPH_CHARS || sentences.size <= LONG_PARAGRAPH_SENTENCES) {
                return text.trim()
            }
            val i = sentences.indexOfFirst { at <= it.last }.let { if (it < 0) sentences.lastIndex else it }
            val from = (i - 2).coerceAtLeast(0)
            val to = (i + 1).coerceAtMost(sentences.lastIndex)
            return text.substring(sentences[from].first, sentences[to].last + 1).trim()
        }

        private const val PODCAST_SKIP_MS = 60_000
        private const val BROWSE_ROOT = "__root__"
        private const val BROWSE_RECENT = "__recent__"
        private const val BROWSE_INBOX = "__inbox__"
        private const val BROWSE_SHOWS = "__shows__"
        /** Not a list: the row at the top of the inbox that plays at random. */
        private const val BROWSE_RANDOM = "__random__"
        private const val BROWSE_SHOW_PREFIX = "__show__:"
        /** Most articles listed in the car (Auto shows a long list poorly anyway). */
        private const val BROWSE_LIMIT = 100
        /** How far ahead Android Auto's "Up next" list reaches. */
        private const val QUEUE_LIMIT = 50
        /** How far "go back" / "go forward" move in a podcast episode. */
        private const val PODCAST_VOICE_SKIP_MS = 30_000

        /** How far the reader's skip button goes — shorter, because it is aimed
         *  with your eyes on the transcript rather than blind from an earbud. */
        private const val BUTTON_SKIP_MS = 30_000

        /** How many upcoming paragraphs to keep synthesized ahead of playback. */
        private const val PREFETCH_AHEAD = 3

        /** Consecutive fallen-back paragraphs before the file path is abandoned
         *  for the rest of the article. */
        private const val MAX_FALLBACK_RUN = 3
        /** Streamed server voice: segments downloaded at once, and how far ahead. */
        private const val CLOUD_FETCH_THREADS = 3
        private const val CLOUD_FETCH_AHEAD = 4

        /** A saved position inside this fraction of an article doesn't count as
         *  progress worth resuming — playback starts at the top instead. */
        private const val RESUME_FLOOR_FRACTION = 0.05f
        /** A headset that drops and comes back within this long resumes on its own. */
        private const val NOISY_RECONNECT_WINDOW_MS = 20_000L
        /** Paused this long, the service gives up and clears its notification. */
        private const val PAUSED_IDLE_STOP_MS = 60 * 60_000L

        /** Deliberate pause between paragraphs for the neural (Kaldi/sherpa)
         *  voice — its delivery runs paragraphs together, so a beat helps. */
        private const val KALDI_PARAGRAPH_GAP_MS = 500L

        /** Beat inserted between paragraphs for the system (e.g. Google) voice,
         *  which otherwise runs paragraphs together with no pause. */
        private const val DEVICE_PARAGRAPH_GAP_MS = 500L

        /** Current playback state, observable from anywhere. */
        val stateFlow = MutableStateFlow(TtsPlaybackState())

        /**
         * Rolling TTS event log shown under Settings → Voice diagnostics. Mirrored
         * to an app-private file so it survives the process being killed — which
         * is exactly the event most worth diagnosing (a lost listening position
         * after Android reclaimed the app). [initDebugLog] loads the tail back in
         * on the next start; a "process started" line marks each boundary.
         */
        val debugLog = MutableStateFlow<List<String>>(emptyList())
        private const val LOG_KEEP = 400          // lines held in memory / shown
        private const val LOG_FILE_MAX = 256 * 1024 // bytes before the file is trimmed
        private var logFile: java.io.File? = null
        private val logExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "tts-debug-log").apply { isDaemon = true }
        }

        fun initDebugLog(context: android.content.Context) {
            val f = java.io.File(context.filesDir, "tts-debug.log")
            logFile = f
            val tail = runCatching { if (f.exists()) f.readLines().takeLast(LOG_KEEP) else emptyList() }
                .getOrDefault(emptyList())
            debugLog.value = tail
            logDbg("---- process started")
        }

        fun logDbg(msg: String) {
            val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            val line = "$ts $msg"
            debugLog.value = (debugLog.value + line).takeLast(LOG_KEEP)
            val f = logFile ?: return
            logExecutor.execute {
                runCatching {
                    f.appendText(line + "\n")
                    if (f.length() > LOG_FILE_MAX) {
                        val keep = f.readLines().takeLast(LOG_KEEP)
                        f.writeText(keep.joinToString("\n") + "\n")
                    }
                }
            }
        }

        fun clearDebugLog() {
            debugLog.value = emptyList()
            val f = logFile ?: return
            logExecutor.execute { runCatching { f.writeText("") } }
        }
    }

    private val app get() = application as ReadLaterApp
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var mediaSession: MediaSessionCompat? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private var articleId: String? = null
    private var articleTitle = ""
    private var articleSite = ""
    private var articleByline = ""
    private var articleUrl = ""

    /** Author · publisher for the lock-screen subtitle. */
    private fun articleSubtitle(): String =
        listOf(articleByline, articleSite).filter { it.isNotBlank() }.joinToString(" · ")
    private var blocks: List<Block> = emptyList()
    private var currentIndex = 0
    private var isPlaying = false

    // Playing always runs on into a next article (sleep mode aside). With
    // auto-advance ("binge") on, finishing one also archives it. Survives
    // pause/resume and the hop between articles; cleared only by Stop.
    // Hark only ever plays through: an episode that finishes is archived and
    // the next one starts, however playback was begun and whatever stops it.
    private var autoAdvance = com.readlater.app.BuildConfig.PODCAST_APP
        set(value) { field = value || com.readlater.app.BuildConfig.PODCAST_APP }

    /** Sleep mode's fixed speed; 0 = use the voice settings. */
    private var rateOverride = 0f
    private fun deviceRate(): Float = if (rateOverride > 0f) rateOverride else app.settings.ttsSpeechRate
    private fun serverRate(): Float = if (rateOverride > 0f) rateOverride else app.settings.serverSpeechRate
    // elapsedRealtime() when the current paragraph began playing — lets a
    // double-tap highlight tell "just crossed into this paragraph" from
    // "well into it" without per-word position tracking.
    private var paragraphStartedAtMs = 0L

    /** Estimated speech duration of each block at the current rate (ms). */
    private var blockDurationsMs: LongArray = LongArray(0)
    private var totalDurationMs = 0L

    override fun onCreate() {
        super.onCreate()
        logDbg("service created")
        createChannel()
        mediaSession = MediaSessionCompat(this, "ReadLaterTts").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    ensureStarted()
                    handleResume()
                }
                // "Get ready to resume", without making a sound.
                override fun onPrepare() = publishResumeTarget()
                // Android Auto: an item picked from the browse list, or a
                // voice request ("play ... on Earmark").
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = playFromBrowser(mediaId)
                override fun onPlayFromSearch(query: String?, extras: Bundle?) = playFromSearch(query)
                override fun onPause() = handlePause()
                override fun onSkipToNext() = handleNext()
                override fun onSkipToPrevious() = handlePrev()
                // A pick from Android Auto's "Up next" list.
                override fun onSkipToQueueItem(id: Long) = skipToQueueItem(id)
                override fun onStop() = handleStop()
                // The extra buttons in Android Auto. Archiving is a deliberate
                // press, so no second confirm; paused stays paused on the next one.
                override fun onCustomAction(action: String?, extras: Bundle?) {
                    if (action == CUSTOM_RANDOM) { playRandom(); return }
                    if (action != CUSTOM_ARCHIVE_NEXT) return
                    logDbg("custom action: archive & next")
                    disarmArchive()
                    handleArchiveAndNext()
                }

                // Lock-screen seekbar drag → jump to the matching paragraph.
                override fun onSeekTo(pos: Long) {
                    if (blocks.isEmpty()) return
                    if (podcastFile != null) { seekPodcastTo(pos.toInt()); return }
                    var acc = 0L
                    var idx = 0
                    for (i in blockDurationsMs.indices) {
                        if (acc + blockDurationsMs[i] > pos) { idx = i; break }
                        acc += blockDurationsMs[i]
                        idx = i
                    }
                    currentIndex = nextSpeakable(idx) ?: return
                    articleId?.let { app.repository.saveTtsPositionLocal(it, currentIndex) }
                    if (isPlaying) playFromCurrent() else {
                        discardPlayer()
                        publishState()
                        updatePlaybackState()
                        updateNotification()
                    }
                }

                // Headset buttons: 1 click play/pause, 2 clicks forward ~30s,
                // 3 clicks highlight the paragraph being read. Wired headsets
                // send HEADSETHOOK/PLAY_PAUSE clicks we count ourselves; most
                // Bluetooth earbuds translate multi-taps into NEXT/PREVIOUS,
                // so those are mapped to the same actions.
                override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                    val event = mediaKeyOf(mediaButtonEvent)
                    if (event != null && isOurMediaKey(event.keyCode)) {
                        // Consume both DOWN and UP so the system doesn't also
                        // route the key to another media app; act on DOWN only,
                        // debounced against double-delivery (the cause of the
                        // "pause then resume" glitch on Bluetooth earbuds).
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            logDbg("media button keyCode=${event.keyCode}")
                            dispatchMediaKey(event.keyCode)
                        }
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
            })
            // Route media buttons here even while paused (paused sessions
            // otherwise lose routing to whatever app played music last).
            setMediaButtonReceiver(
                PendingIntent.getBroadcast(
                    this@TtsService,
                    0,
                    Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this@TtsService, MediaButtonReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            isActive = true
            // Before anything has played, still offer play (resume the last
            // article) and browsing to Android Auto.
            setPlaybackState(idlePlaybackState(PlaybackStateCompat.STATE_STOPPED))
        }
        sessionToken = mediaSession?.sessionToken
        publishResumeTarget()
    }

    private fun idlePlaybackState(state: Int): PlaybackStateCompat =
        PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_PREPARE or
                    PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
            )
            .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 0f)
            .addCustomAction(CUSTOM_RANDOM, "Play something random", R.drawable.ic_shuffle)
            .build()

    /**
     * With nothing loaded, show the article Play would resume as a paused item.
     * Android Auto connects to a fresh service, and one reporting "stopped" with
     * no title looks like it has nothing to carry on with, so the car goes to
     * another app. Nothing is loaded or played here.
     */
    private fun publishResumeTarget() {
        val id = app.settings.resumeArticleId.takeIf { it.isNotBlank() } ?: return
        scope.launch {
            val a = withContext(Dispatchers.IO) { app.database.articleDao().getById(id) } ?: return@launch
            // A real load that got here first owns the session.
            if (articleId != null || reviving) return@launch
            mediaSession?.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, a.id)
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, a.title)
                    .putString(
                        MediaMetadataCompat.METADATA_KEY_ARTIST,
                        listOfNotNull(a.byline, a.siteName).filter { it.isNotBlank() }.joinToString(" · ")
                    )
                    .build()
            )
            mediaSession?.setPlaybackState(idlePlaybackState(PlaybackStateCompat.STATE_PAUSED))
        }
    }

    // -------------------------------------------------------- media browser (Android Auto)

    /** Whether we've been started (not just bound by Android Auto). */
    private var started = false

    /**
     * Android Auto binds rather than starts us, and a bound-only service dies
     * the moment the car lets go. Playing from the car starts us properly
     * (and so in the foreground) first.
     */
    private fun ensureStarted() {
        if (started) return
        runCatching {
            ContextCompat.startForegroundService(
                this, Intent(this, TtsService::class.java).setAction(ACTION_ATTACH)
            )
        }.onFailure { logDbg("couldn't start for a bound play: ${it.javaClass.simpleName}") }
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): MediaBrowserServiceCompat.BrowserRoot {
        // EXTRA_RECENT: the system (or the car) asking what to offer to resume.
        val recent = rootHints?.getBoolean(MediaBrowserServiceCompat.BrowserRoot.EXTRA_RECENT) == true
        val extras = Bundle().apply { if (recent) putBoolean(MediaBrowserServiceCompat.BrowserRoot.EXTRA_RECENT, true) }
        return MediaBrowserServiceCompat.BrowserRoot(if (recent) BROWSE_RECENT else BROWSE_ROOT, extras)
    }

    override fun onLoadChildren(parentId: String, result: MediaBrowserServiceCompat.Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        result.detach()
        scope.launch {
            val items = runCatching { browseChildren(parentId) }
                .onFailure { logDbg("browse $parentId failed: ${it.message}") }
                .getOrDefault(emptyList())
            result.sendResult(items.toMutableList())
        }
    }

    /** The lists last shown in the car (by what was browsed, most recent
     *  last), so playing from one walks on through it. */
    private val browsedLists = LinkedHashMap<String, List<String>>()

    private fun rememberBrowsed(parentId: String, ids: List<String>) = synchronized(browsedLists) {
        browsedLists.remove(parentId)
        browsedLists[parentId] = ids
    }

    /** The most recently browsed list holding [id], if any. */
    private fun browsedListOf(id: String): List<String>? = synchronized(browsedLists) {
        browsedLists.values.lastOrNull { id in it }
    }

    private fun browseFolder(id: String, title: String, subtitle: String? = null) = MediaBrowserCompat.MediaItem(
        MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(subtitle).build(),
        MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
    )

    private suspend fun browseChildren(parentId: String): List<MediaBrowserCompat.MediaItem> =
        withContext(Dispatchers.IO) {
            val dao = app.database.articleDao()
            val resume = app.settings.resumeArticleId.takeIf { it.isNotBlank() }?.let { dao.getById(it) }
            when {
                parentId == BROWSE_RECENT -> listOfNotNull(resume?.let { browseItem(it) })
                parentId == BROWSE_ROOT ->
                    if (com.readlater.app.BuildConfig.PODCAST_APP) listOf(
                        browseFolder(BROWSE_INBOX, "Episodes"),
                        browseFolder(BROWSE_SHOWS, "Recent shows")
                    ) else listOf(browseFolder(BROWSE_INBOX, "Inbox"))
                // Shows, the one last listened to first; each opens its episodes.
                parentId == BROWSE_SHOWS -> app.repository.showsByRecentListen().take(BROWSE_LIMIT).map {
                    val n = it.episodes.size
                    browseFolder(BROWSE_SHOW_PREFIX + it.key, it.title, if (n == 1) "1 episode" else "$n episodes")
                }
                parentId.startsWith(BROWSE_SHOW_PREFIX) -> {
                    val key = parentId.removePrefix(BROWSE_SHOW_PREFIX)
                    val episodes = app.repository.showsByRecentListen().firstOrNull { it.key == key }
                        ?.episodes.orEmpty()
                    // The one you were in the middle of first, then newest first.
                    val ordered = (episodes.filter { it.id == resume?.id } +
                        episodes.filter { it.id != resume?.id }).take(BROWSE_LIMIT)
                    rememberBrowsed(parentId, ordered.map { it.id })
                    ordered.map { browseItem(it) }
                }
                parentId == BROWSE_INBOX -> {
                    val podcasts = com.readlater.app.BuildConfig.PODCAST_APP
                    val inbox = dao.inboxOnce()
                        .filter { it.isPodcast() == podcasts }
                        .sortedByDescending { it.savedAt }
                    // What you were listening to first, then newest first.
                    val ordered = (listOfNotNull(resume?.takeIf { r -> inbox.any { it.id == r.id } }) +
                        inbox.filter { it.id != resume?.id }).take(BROWSE_LIMIT)
                    rememberBrowsed(parentId, ordered.map { it.id })
                    (if (ordered.size > 1) listOf(randomItem()) else emptyList()) + ordered.map { browseItem(it) }
                }
                else -> emptyList()
            }
        }

    private fun randomItem() = MediaBrowserCompat.MediaItem(
        MediaDescriptionCompat.Builder()
            .setMediaId(BROWSE_RANDOM)
            .setTitle("Play something random")
            .setSubtitle(if (com.readlater.app.BuildConfig.PODCAST_APP) "Shuffle your episodes" else "Shuffle your inbox")
            .setIconUri(android.net.Uri.parse("android.resource://$packageName/${R.drawable.ic_shuffle}"))
            .build(),
        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
    )

    private fun browseItem(a: com.readlater.app.data.ArticleEntity) = MediaBrowserCompat.MediaItem(
        MediaDescriptionCompat.Builder()
            .setMediaId(a.id)
            .setTitle(a.title)
            .setSubtitle(
                a.siteName?.takeIf { it.isNotBlank() }
                    ?: runCatching { android.net.Uri.parse(a.url).host?.removePrefix("www.") }.getOrNull()
            )
            .build(),
        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
    )

    /** Play an article picked in the car, fetching its text first if the
     *  phone only has the listing. */
    private fun playFromBrowser(id: String?, fromQueue: Boolean = false) {
        if (id == BROWSE_RANDOM) { playRandom(); return }
        if (id.isNullOrBlank() || id.startsWith("__")) return
        ensureStarted()
        if (!fromQueue) browsedListOf(id)?.let { app.repository.playQueue = it }
        scope.launch {
            val a = withContext(Dispatchers.IO) { app.database.articleDao().getById(id) } ?: return@launch
            if (a.html.isNullOrBlank()) app.repository.fetchArticleBody(id)
            handlePlay(
                Intent(this@TtsService, TtsService::class.java)
                    .setAction(ACTION_PLAY)
                    .putExtra(EXTRA_ARTICLE_ID, id)
                    .putExtra(EXTRA_START_PARAGRAPH, -1)
            )
        }
    }

    /** Shuffle the inbox and play from the top of it. What was playing keeps
     *  its place and stays where it was; "Up next" holds the rest of the
     *  shuffle. */
    private fun playRandom() {
        logDbg("play something random")
        ensureStarted()
        scope.launch {
            val playing = articleId
            val pick = app.repository.shuffleInbox(playing)
            if (pick == null) {
                Toast.makeText(this@TtsService, "Nothing else to play", Toast.LENGTH_SHORT).show()
                if (articleId == null) handleStop(forget = false) // started for nothing
                return@launch
            }
            articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
            handlePlay(
                Intent(this@TtsService, TtsService::class.java)
                    .setAction(ACTION_PLAY)
                    .putExtra(EXTRA_ARTICLE_ID, pick.id)
                    .putExtra(EXTRA_START_PARAGRAPH, -1)
                    .putExtra(EXTRA_SPEED, 0f) // a pick of your own ends sleep mode
            )
        }
    }

    // -------------------------------------------------------- "Up next" (Android Auto)

    /** The article ids in the session's queue, in order, the playing one first.
     *  A queue item's id is its index here. */
    private var sessionQueueIds: List<String> = emptyList()
    /** What [sessionQueueIds] was built from: the playing article and the view
     *  list (by identity: the app swaps in a new list rather than changing one). */
    private var sessionQueueFor: String? = null
    private var sessionQueueView: List<String>? = null

    /**
     * Publish what plays after this article as the session's queue, so Android
     * Auto's player offers an "Up next" list you can pick from: the rest of the
     * book, then the rest of the view it was started from, then the inbox:
     * the order playing on takes.
     */
    private fun refreshSessionQueue() {
        val current = articleId
        if (current == null) {
            if (sessionQueueFor != null) {
                sessionQueueFor = null
                sessionQueueView = null
                sessionQueueIds = emptyList()
                mediaSession?.setQueue(null)
            }
            return
        }
        val view = app.repository.playQueue
        if (current == sessionQueueFor && view === sessionQueueView) return
        sessionQueueFor = current
        sessionQueueView = view
        scope.launch {
            val rows = runCatching { withContext(Dispatchers.IO) { upNext(current, view) } }
                .onFailure { logDbg("up next failed: ${it.message}") }
                .getOrNull() ?: return@launch
            if (articleId != current) return@launch
            sessionQueueIds = rows.map { it.id }
            mediaSession?.setQueueTitle("Up next")
            mediaSession?.setQueue(rows.mapIndexed { i, a ->
                MediaSessionCompat.QueueItem(browseItem(a).description, i.toLong())
            })
            updatePlaybackState()
        }
    }

    /** [current] and what follows it, as listing rows, at most [QUEUE_LIMIT]. */
    private suspend fun upNext(current: String, view: List<String>): List<com.readlater.app.data.ArticleEntity> {
        val repo = app.repository
        val dao = app.database.articleDao()
        val chapters = repo.bookOf(current)?.chapters?.let { it.drop(it.indexOf(current) + 1) }.orEmpty()
        val i = repo.queueIndexOf(view, current)
        var rest = if (i >= 0) view.drop(i + 1).take(QUEUE_LIMIT) else emptyList()
        if (rest.size < QUEUE_LIMIT) {
            val cur = dao.listingsByIds(listOf(current)).firstOrNull() ?: return emptyList()
            rest = rest + repo.inboxAfter(cur)
        }
        val ids = (listOf(current) + chapters + rest).distinct().take(QUEUE_LIMIT)
        val byId = dao.listingsByIds(ids).associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    private fun skipToQueueItem(queueId: Long) {
        val target = sessionQueueIds.getOrNull(queueId.toInt()) ?: return
        if (target == articleId) return
        logDbg("up next: skip to ${queueId}")
        // Picked from the inbox fallback: make that the view, so play-through
        // carries on down the list you just picked from.
        val repo = app.repository
        if (repo.queueIndexOf(repo.playQueue, target) < 0) repo.playQueue = sessionQueueIds
        playFromBrowser(target, fromQueue = true)
    }

    /** "Play <title> on Earmark": the inbox article whose title best matches,
     *  or, with nothing named, carry on with the last one. */
    private fun playFromSearch(query: String?) {
        val q = query?.trim().orEmpty().lowercase()
        if (q.isEmpty()) { ensureStarted(); handleResume(); return }
        scope.launch {
            val podcasts = com.readlater.app.BuildConfig.PODCAST_APP
            val inbox = withContext(Dispatchers.IO) { app.database.articleDao().inboxOnce() }
                .filter { it.isPodcast() == podcasts }
            val words = q.split(' ').filter { it.length > 2 }
            val best = inbox.maxByOrNull { a ->
                val t = a.title.lowercase()
                (if (q in t) 100 else 0) + words.count { it in t }
            }?.takeIf { a -> words.any { it in a.title.lowercase() } || q in a.title.lowercase() }
            if (best != null) playFromBrowser(best.id) else { ensureStarted(); handleResume() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        started = true
        when (intent?.action) {
            // Started for a play that came in over the car's binding: claim the
            // foreground now (startForegroundService requires it promptly).
            ACTION_ATTACH -> startInForeground()
            ACTION_PLAY -> handlePlay(intent)
            ACTION_PAUSE -> handlePause()
            ACTION_RESUME -> handleResume()
            ACTION_NEXT -> handleNext()
            ACTION_PREV -> handlePrev()
            ACTION_STOP -> handleStop()
            ACTION_SET_POSITION -> handleSetPosition(intent)
            ACTION_SET_SLEEP_TIMER -> handleSetSleepTimer(intent.getIntExtra(EXTRA_SLEEP_MINUTES, 0))
            ACTION_TOGGLE_AUTO_ADVANCE -> handleToggleAutoAdvance()
            ACTION_SET_SPEED -> handleSetSpeed()
            ACTION_SKIP_AHEAD -> handleSkipPodcast(
                intent.getIntExtra(EXTRA_SKIP_MS, BUTTON_SKIP_MS), announce = false
            )
            ACTION_ARCHIVE_AND_NEXT -> handleArchiveAndNext()
            // System-delivered media buttons (MediaButtonReceiver in the
            // manifest) route into the session callback.
            Intent.ACTION_MEDIA_BUTTON -> {
                // The receiver used startForegroundService, which crashes the
                // app unless we go foreground, whatever the key turns out to be.
                startInForeground()
                // Act on our keys here and now: MediaButtonReceiver.handleIntent
                // delivers them to the session callback later, so the check
                // below stopped the service before Play had been seen.
                val event = mediaKeyOf(intent)
                if (event != null && isOurMediaKey(event.keyCode)) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        logDbg("media button keyCode=${event.keyCode} (via receiver)")
                        dispatchMediaKey(event.keyCode)
                    }
                } else {
                    MediaButtonReceiver.handleIntent(mediaSession, intent)
                }
                // A cold start from a key that didn't bring anything back
                // (pause, next…) has nothing to do.
                if (articleId == null && !reviving) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            else -> if (articleId == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    // -------------------------------------------------------- audio focus
    // Holding audio focus is what makes Android treat us as the current
    // media app — without it, headset buttons keep routing to whatever
    // played music last.
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByFocusLoss = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        mainHandler.post {
            logDbg("audio focus change=$change")
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (isPlaying) {
                        pausedByFocusLoss = true
                        handlePause()
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (pausedByFocusLoss && !isPlaying) {
                        pausedByFocusLoss = false
                        handleResume()
                    }
                }
            }
        }
    }

    private val playbackAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun requestAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (focusRequest == null) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAudioAttributes)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
        }
        am.requestAudioFocus(focusRequest!!)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.abandonAudioFocusRequest(it)
        }
        pausedByFocusLoss = false
    }

    /**
     * The user swiped the app out of Recents. The service can be torn down
     * without warning from here, so bank the position now.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        logDbg("task removed (swiped from Recents) playing=$isPlaying")
        articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        logDbg("service destroyed (playing=$isPlaying idx=$currentIndex)")
        voice.cancel()
        // Best-effort: persist the listening position as we're torn down (the
        // repository scope is app-lived, so this survives us). Not gated on
        // isPlaying — a paused service can still be holding a position the user
        // moved with next/prev, and that is exactly the state the system is
        // most likely to reclaim.
        articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
        stateFlow.value = TtsPlaybackState()
        cancelPausedTimers()
        releaseWakeLock()
        abandonAudioFocus()
        clearSynthCache()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        mediaSession?.release()
        mediaSession = null
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ actions

    /** An article loaded paused (see EXTRA_START_PAUSED) that has never been
     *  started: resuming it must run the full play path — podcast, server
     *  voice or device voice — not just continue a player that doesn't exist. */
    private var pendingStart = false

    private fun handlePlay(intent: Intent) {
        val requestedId = intent.getStringExtra(EXTRA_ARTICLE_ID) ?: articleId
        val startParagraph = intent.getIntExtra(EXTRA_START_PARAGRAPH, -1)
        val startPaused = intent.getBooleanExtra(EXTRA_START_PAUSED, false)
        // Nothing loaded: Android closed the player (or the process) since the
        // last listen, so the in-memory queue mode is gone with it.
        val freshService = articleId == null
        pendingStart = false
        logDbg("PLAY requested article=$requestedId start=$startParagraph${if (startPaused) " (paused)" else ""}")
        if (requestedId == null) {
            stopSelf()
            return
        }
        // Go foreground immediately: startForegroundService() requires it quickly.
        startInForeground()
        cancelPausedTimers()
        scope.launch {
            val article = withContext(Dispatchers.IO) {
                app.database.articleDao().getById(requestedId)
            }
            val html = article?.html
            if (article == null || html.isNullOrBlank()) {
                handleStop()
                return@launch
            }
            articleId = article.id
            // Queue mode is set ONLY when the caller says so explicitly: the two
            // reader buttons pass the extra (queued = true, regular = false) so
            // starting a plain listen also turns play-through OFF. Every internal
            // hop (handleArchiveAndNext) omits the extra and must inherit the mode
            // it's running under, so absence means "leave autoAdvance unchanged".
            if (intent.hasExtra(EXTRA_AUTO_ADVANCE)) {
                autoAdvance = intent.getBooleanExtra(EXTRA_AUTO_ADVANCE, false)
            } else if (freshService && article.id == app.settings.resumeArticleId) {
                // Picking the same listen back up after Android stopped it (the
                // reader's play button, the resume prompt, the car's Recent):
                // carry on in the mode it was in, as a headset Play does.
                autoAdvance = app.settings.resumeAutoAdvance
                logDbg("resuming after a stop → play-through ${if (autoAdvance) "on" else "off"}")
            }
            // Sleep mode's speed: set by its PLAY; a reader-started listen
            // (which always states its queue mode) goes back to the settings.
            if (intent.hasExtra(EXTRA_SPEED)) {
                rateOverride = intent.getFloatExtra(EXTRA_SPEED, 0f).coerceIn(0f, 2f)
            } else if (intent.hasExtra(EXTRA_AUTO_ADVANCE)) {
                rateOverride = 0f
            }
            disarmArchive() // a pending confirmation never carries to a new article
            reviving = false
            // Make this the cold-start resume target: if the process is killed
            // while listening, reopening returns to this article.
            app.settings.lastArticleId = article.id
            // ...and the target for a Play press after Android closes the player.
            app.settings.resumeArticleId = article.id
            app.settings.resumeAutoAdvance = autoAdvance
            if (com.readlater.app.BuildConfig.PODCAST_APP) app.repository.noteShowListened(article)
            articleTitle = article.title
            articleSite = article.siteName?.takeIf { it.isNotBlank() }
                ?: runCatching { android.net.Uri.parse(article.url).host?.removePrefix("www.") }.getOrNull().orEmpty()
            articleByline = article.byline.orEmpty()
            articleUrl = article.url
            blocks = HtmlParser.parse(html)
            if (blocks.isEmpty()) {
                handleStop()
                return@launch
            }
            // Default resume point: the listening position, falling back to the
            // scroll position for articles never played before.
            val saved = if (article.ttsParagraph > 0) article.ttsParagraph else article.readParagraph
            // Barely into it isn't "in progress": resuming at paragraph 2 of 60
            // drops you past the opening for no real benefit, so the first 5%
            // rounds down to the top. Only applies to the saved position — an
            // explicit start index is always honoured.
            val resumeAt = if (saved < blocks.size * RESUME_FLOOR_FRACTION) 0 else saved
            currentIndex = (if (startParagraph >= 0) startParagraph else resumeAt)
                .coerceIn(0, blocks.size - 1)
            // Logged after the decision, so the persisted log records what the
            // saved positions were AND where playback actually began.
            logDbg(
                "loaded ${blocks.size} blocks, ${blocks.count { speakableText(it) != null }} speakable" +
                    " — tts=${article.ttsParagraph} read=${article.readParagraph} -> start at $currentIndex" +
                    " — ${article.title.take(40)}"
            )
            isPlaying = !startPaused
            audioStarted = false
            clearSynthCache() // article or rate may have changed; drop stale audio
            publishState() // show "preparing" immediately while we set up audio
            updateNotification()
            recomputeDurations()
            updateMetadata()
            if (startPaused) {
                // Queued up, not playing: the article, title and position are
                // all in place; play (from anywhere) starts it for real.
                pendingStart = true
                updatePlaybackState()
                mainHandler.removeCallbacks(idleStopRunnable)
                mainHandler.postDelayed(idleStopRunnable, PAUSED_IDLE_STOP_MS)
                return@launch
            }
            acquireWakeLock()
            requestAudioFocus()
            skipAds = app.settings.skipPodcastAds
            speakableBlocks = blocks.indices.filter { speakableText(blocks[it]) != null }
            // An episode plays as itself — the voices are only for articles
            // with no audio of their own. One shared into the app is already
            // here; one from a subscribed feed is fetched the first time you
            // play it.
            val episode = withContext(Dispatchers.IO) {
                app.podcastFiles.forArticle(article.id, article.url)
            }?.let { replaceHostCopy(article, it) } ?: downloadEpisode(article)
            if (episode != null && startPodcast(episode, article.id)) return@launch
            // Prefer the server (Kokoro) voice when enabled and available;
            // otherwise (incl. not-yet-generated) fall back to the device voice.
            // Sleep mode always wants the server voice, and waits for it:
            // there's time, and it is the voice worth falling asleep to.
            val sleep = rateOverride > 0f
            if ((app.settings.useServerVoice || sleep) && tryStartServerVoice(article.id, wait = sleep)) {
                return@launch
            }
            // The server check/wait can take time; bail if the user cancelled
            // or switched articles meanwhile.
            if (!isPlaying || articleId != article.id) return@launch
            initTts() // re-checks the preferred engine; no-op when unchanged
            if (ttsReady) speakCurrent()
        }
    }

    private fun handlePause() {
        if (articleId == null) {
            stopSelf()
            return
        }
        if (!isPlaying) return
        logDbg("PAUSE (idx=$currentIndex)")
        isPlaying = false
        playToken++          // invalidate any pending watchdog
        cancelAudioWatchdog()
        if (!usingSpeakFallback) {
            // Capture the exact position so resume continues mid-sentence — but
            // only if the player is wired up. The opus (cloud) path assigns
            // audioTrack asynchronously, so it can briefly be null while the
            // decode thread is already playing; fall back to the current block.
            if (audioTrack != null) {
                if (deviceStreamMode) {
                    val head = (audioTrack?.playbackHeadPosition?.toLong() ?: 0L) and 0xFFFFFFFFL
                    val b = synchronized(deviceBoundaries) { deviceBoundaries.lastOrNull { it.first <= head } }
                    if (b != null) {
                        currentIndex = b.second
                        resumePositionMs = b.third + ((head - b.first) * 1000 / trackSampleRate).toInt()
                    } else resumePositionMs = 0
                } else if (cloudStream) {
                    val pos = trackPositionMs()
                    val m = synchronized(cloudMarks) { cloudMarks.lastOrNull { it.startMs <= pos } }
                    if (m != null) {
                        currentIndex = m.block
                        cloudResumePara = m.para
                        resumePositionMs = m.msIntoPara + (pos - m.startMs).coerceAtLeast(0)
                    } else resumePositionMs = 0
                } else {
                    resumePositionMs = trackPositionMs()
                }
            } else if (warmPendingFromMs >= 0) {
                // Paused during the output warm-up: nothing has played yet.
                resumePositionMs = warmPendingFromMs
            } else {
                resumePositionMs = msForBlock(currentIndex)
            }
            // ALWAYS tear down the player. releasePlayer() bumps playThreadGen,
            // which is the only thing that stops a running server-stream thread.
            // Gating this on audioTrack != null (as before) let the cloud decode
            // thread keep playing past a pause, so resume jumped ahead.
            releasePlayer()
        } else {
            tts?.stop() // fallback speak(): position is lost, resume re-speaks
        }
        releaseWakeLock()
        // The notification is pinned while paused, so don't leave it up forever.
        mainHandler.removeCallbacks(idleStopRunnable)
        mainHandler.postDelayed(idleStopRunnable, PAUSED_IDLE_STOP_MS)
        // Pushing save: sync the paused position to the server right away.
        articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
        publishState()
        updatePlaybackState()
        updateNotification()
    }

    /** Set while a Play press is reloading the last article after the service
     *  was closed; cleared once handlePlay has it. */
    private var reviving = false

    /**
     * Android sometimes closes the paused player (its notification and
     * lock-screen controls go with it). A Play press from the headset or lock
     * screen then lands on an empty service: reload the last article at its
     * saved position instead of ignoring the press.
     */
    private fun reviveLastArticle(): Boolean {
        if (reviving) return true
        val id = app.settings.resumeArticleId.takeIf { it.isNotBlank() } ?: return false
        logDbg("PLAY on a closed player → reloading $id")
        reviving = true
        handlePlay(
            Intent(this, TtsService::class.java)
                .setAction(ACTION_PLAY)
                .putExtra(EXTRA_ARTICLE_ID, id)
                .putExtra(EXTRA_AUTO_ADVANCE, app.settings.resumeAutoAdvance)
        )
        return true
    }

    private fun handleResume() {
        if (articleId == null) {
            if (!reviveLastArticle()) stopSelf()
            return
        }
        if (isPlaying) return
        if (pendingStart) {
            logDbg("RESUME of a queued-up article → starting it (idx=$currentIndex)")
            handlePlay(
                Intent(this, TtsService::class.java)
                    .setAction(ACTION_PLAY)
                    .putExtra(EXTRA_ARTICLE_ID, articleId)
                    // explicit, so next/prev taken while it sat paused is kept
                    .putExtra(EXTRA_START_PARAGRAPH, currentIndex)
            )
            return
        }
        logDbg("RESUME (idx=$currentIndex)")
        cancelPausedTimers()
        isPlaying = true
        acquireWakeLock()
        requestAudioFocus()
        publishState()
        updatePlaybackState()
        updateNotification()
        // An episode or the server voice plays a file: waiting on the device
        // engine here held every podcast resume up by its load time — the
        // neural voice takes a couple of seconds, and an episode never starts it.
        if (serverMode) { resumeSpeaking(); return }
        // Continue from the current sentence (initTts re-checks the engine).
        initTts()
        if (ttsReady) resumeSpeaking()
    }

    private fun handleNext() {
        if (articleId == null) {
            stopSelf()
            return
        }
        val next = nextSpeakable(currentIndex + 1) ?: return
        currentIndex = next
        articleId?.let { app.repository.saveTtsPositionLocal(it, next) }
        if (isPlaying) playFromCurrent() else {
            discardPlayer()
            publishState()
            updateNotification()
        }
    }

    private fun handlePrev() {
        if (articleId == null) {
            stopSelf()
            return
        }
        val prev = prevSpeakable(currentIndex - 1) ?: return
        currentIndex = prev
        articleId?.let { app.repository.saveTtsPositionLocal(it, prev) }
        if (isPlaying) playFromCurrent() else {
            discardPlayer()
            publishState()
            updateNotification()
        }
    }

    // -------------------------------------------------------- progress timeline

    /** Estimate per-block speech durations so the media session can expose a
     *  seekable timeline (lock-screen progress bar). */
    private fun recomputeDurations() {
        val rate = deviceRate()
        blockDurationsMs = LongArray(blocks.size) { i ->
            val len = speakableText(blocks[i])?.length ?: 0
            (len / (baseCharsPerSecond * rate) * 1000).toLong()
        }
        totalDurationMs = blockDurationsMs.sum()
    }

    private fun positionMs(index: Int): Long {
        var acc = 0L
        for (i in 0 until index.coerceIn(0, blockDurationsMs.size)) acc += blockDurationsMs[i]
        return acc
    }

    // -------------------------------------------------------- media buttons

    /** Estimated characters spoken per second at 1.0× rate (≈180 wpm). */
    private val baseCharsPerSecond = 15f
    /** Rough characters per word (incl. trailing space) for word estimates. */
    private val avgCharsPerWord = 6f
    /** Double-tap this far into a new paragraph → the user means the one that
     *  just finished, so highlight the previous paragraph instead. */
    private val prevParagraphWordWindow = 7
    /** Past this fraction of an article, one triple-tap archives (no confirm). */
    private val nearEndFraction = 0.8f
    /** In playlist ("play through") mode the accidental-skip guard is relaxed:
     *  once you're this far in, a single triple-tap archives and advances, since
     *  skipping to the next is the whole point of the mode. */
    private val playlistSkipFraction = 0.30f

    private var lastButtonAt = 0L
    private val buttonDebounceMs = 500L

    // Archive-and-next is destructive and easy to trigger by accident, so it
    // needs two triple-taps: the first arms it, the second within the window
    // commits. Armed against a specific article — if playback has since moved
    // on, the stale arm must not archive whatever is playing now.
    private val archiveConfirmWindowMs = 5_000L
    private var archiveArmedFor: String? = null
    private var archiveArmedAt = 0L

    private fun mediaKeyOf(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }

    private fun isOurMediaKey(code: Int) = code == KeyEvent.KEYCODE_HEADSETHOOK ||
        code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
        code == KeyEvent.KEYCODE_MEDIA_PLAY ||
        code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
        code == KeyEvent.KEYCODE_MEDIA_NEXT ||
        code == KeyEvent.KEYCODE_MEDIA_PREVIOUS

    /** Dispatch a media key with debounce so a single physical tap (which some
     *  Bluetooth earbuds deliver more than once) doesn't toggle twice. On the
     *  Pixel Buds a single tap is play/pause, double tap is NEXT (→ highlight),
     *  and triple tap is PREVIOUS (→ archive and play the next article, which
     *  takes two triple-taps within five seconds — or, in a podcast episode,
     *  skip ahead a minute). */
    private fun dispatchMediaKey(code: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastButtonAt < buttonDebounceMs) {
            logDbg("  (debounced $code)")
            return
        }
        lastButtonAt = now
        when (code) {
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (isPlaying) handlePause() else handleResume()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (!isPlaying) handleResume()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (isPlaying) handlePause()
            KeyEvent.KEYCODE_MEDIA_NEXT -> handleHighlightCurrent()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> when {
                voiceCommandsReady() -> handleVoiceCommand()
                podcastFile != null -> handleSkipPodcast(PODCAST_SKIP_MS)
                else -> handleArchiveAndNextConfirmed()
            }
        }
    }

    // -------------------------------------------------------- voice commands

    private val voice by lazy { VoiceCommands(this) }
    /** Whether the service was started with microphone access (see startInForeground). */
    private var micForeground = false

    private fun voiceCommandsReady(): Boolean =
        app.settings.voiceCommands && articleId != null &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < 34 || micForeground) &&
            voice.available()

    /**
     * Triple headset tap: pause, beep, listen for one command, act on it.
     * Playback carries on afterwards if it was playing, unless the command
     * was to pause (or moved to another article, which handles its own play).
     */
    private fun handleVoiceCommand() {
        if (voice.listening) { voice.cancel(); return }
        val wasPlaying = isPlaying
        // Where we are now, before pausing (and the listening) moves it on.
        val highlightPick = pickHighlight()
        if (wasPlaying) handlePause()
        voice.listen { cmd, heard ->
            logDbg("voice: '$heard' -> $cmd")
            val resume = wasPlaying
            when (cmd) {
                VoiceCommand.HIGHLIGHT -> {
                    handleHighlightCurrent(highlightPick)
                    if (resume) handleResume()
                }
                VoiceCommand.NEXT_ARTICLE -> {
                    // Archive and play the next one — what the triple-tap did
                    // before. Said out loud, it's deliberate: no second confirm.
                    disarmArchive()
                    handleArchiveAndNext(keepPlaying = resume)
                }
                VoiceCommand.BACK -> {
                    if (podcastFile != null) handleSkipPodcast(-PODCAST_VOICE_SKIP_MS) else handlePrev()
                    if (resume) handleResume()
                }
                VoiceCommand.FORWARD -> {
                    if (podcastFile != null) handleSkipPodcast(PODCAST_VOICE_SKIP_MS) else handleNext()
                    if (resume) handleResume()
                }
                VoiceCommand.PAUSE -> {}
                VoiceCommand.RESUME -> handleResume()
                null -> {
                    Toast.makeText(this, heard?.let { "Didn't catch a command: \"$it\"" } ?: "Didn't catch that", Toast.LENGTH_SHORT).show()
                    if (resume) handleResume()
                }
            }
        }
    }

    /**
     * Triple headset tap. The first one arms; a second within
     * [archiveConfirmWindowMs] archives and advances. Anything else — a
     * different article, or the window lapsing — silently disarms, so a stray
     * triple-tap in your pocket costs nothing.
     */
    private fun handleArchiveAndNextConfirmed() {
        val id = articleId ?: return
        // A single triple-tap archives without confirmation when there's little
        // left to lose: near the end always, or — in playlist mode — once you're
        // past playlistSkipFraction, since skipping on is exactly what you're doing.
        val progress = playbackProgress()
        if (progress >= nearEndFraction || (autoAdvance && progress >= playlistSkipFraction)) {
            disarmArchive()
            handleArchiveAndNext()
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val armed = archiveArmedFor == id && now - archiveArmedAt <= archiveConfirmWindowMs
        if (armed) {
            disarmArchive()
            handleArchiveAndNext()
        } else {
            archiveArmedFor = id
            archiveArmedAt = now
            Toast.makeText(this, "Triple-tap again to archive & skip", Toast.LENGTH_SHORT).show()
        }
    }

    /** Record that a new paragraph just started playing (for #3's word estimate). */
    private fun markParagraphStart() { paragraphStartedAtMs = android.os.SystemClock.elapsedRealtime() }

    /** Fraction of the article listened so far (0..1), by paragraph position. */
    private fun playbackProgress(): Float {
        if (speakableBlocks.isEmpty()) return 0f
        val pos = speakableBlocks.indexOf(currentIndex).coerceAtLeast(0)
        return (pos + 1).toFloat() / speakableBlocks.size
    }

    /** Forget any pending archive confirmation (window lapsed, or we moved on). */
    private fun disarmArchive() {
        archiveArmedFor = null
        archiveArmedAt = 0L
    }

    /** Skip forward by roughly 30 seconds of estimated speech, paragraph-granular. */
    private fun handleForward30() {
        if (articleId == null || blocks.isEmpty()) return
        var remaining = 30f * baseCharsPerSecond * deviceRate()
        var idx = currentIndex
        while (true) {
            remaining -= (blocks.getOrNull(idx)?.let { speakableText(it) }?.length ?: 0)
            val next = nextSpeakable(idx + 1) ?: break
            idx = next
            if (remaining <= 0) break
        }
        if (idx != currentIndex) {
            currentIndex = idx
            articleId?.let { app.repository.saveTtsPositionLocal(it, idx) }
            if (isPlaying) playFromCurrent() else {
                publishState()
                updateNotification()
            }
        }
    }

    /** What a highlight gesture would save right now: the paragraph, and the
     *  part of it (all of it unless it is long). */
    private class HighlightPick(val paragraph: Int, val text: String, val previous: Boolean, val partial: Boolean)

    /**
     * Pick what the double tap (or "highlight") saves. If we only just crossed
     * into the current paragraph, the listener almost certainly meant the one
     * that just finished, so it's that one — its closing sentences if it is
     * long. Otherwise the current paragraph, or, when it is long, the sentence
     * being read with two before it and one after ([sentenceWindow]).
     */
    private fun pickHighlight(): HighlightPick? {
        val words = wordsIntoCurrentParagraph()
        val previous = words < prevParagraphWordWindow
        val target = if (previous) prevSpeakable(currentIndex - 1) ?: currentIndex else currentIndex
        val text = blocks.getOrNull(target)?.let { speakableText(it) } ?: return null
        val at = when {
            target != currentIndex -> text.length            // the end of the one that finished
            words == Float.MAX_VALUE -> null                  // position unknown: the whole paragraph
            else -> (words * avgCharsPerWord).toInt()
        }
        val part = sentenceWindow(text, at)
        return HighlightPick(target, part, target != currentIndex, part.length < text.trim().length)
    }

    /** Save the currently spoken paragraph as a highlight (double headset tap). */
    private fun handleHighlightCurrent(pick: HighlightPick? = pickHighlight()) {
        val id = articleId ?: return
        pick ?: return
        // A short beat before committing, as requested — makes the gesture feel
        // deliberate. The target is captured now, so a paragraph advancing in
        // the meantime doesn't change what gets highlighted.
        mainHandler.postDelayed({
            app.repository.addHighlight(id, pick.text, null, pick.paragraph)
            Toast.makeText(
                this,
                when {
                    pick.previous && pick.partial -> "End of previous paragraph highlighted"
                    pick.previous -> "Previous paragraph highlighted"
                    pick.partial -> "Passage highlighted"
                    else -> "Paragraph highlighted"
                },
                Toast.LENGTH_SHORT
            ).show()
        }, 250)
    }

    /** Estimated words spoken so far within the current paragraph. Uses exact
     *  playback ms for the server voice; falls back to elapsed wall-time since
     *  the paragraph began for the device voice. */
    private fun wordsIntoCurrentParagraph(): Float {
        // A podcast's ms are the recording's own, spoken at a natural pace.
        val rate = when {
            podcastFile != null -> 1.0f
            serverMode -> serverRate()
            else -> deviceRate()
        }
        val msInto = if (serverMode && serverOffsetsMs.isNotEmpty()) {
            (trackPositionMs() - msForBlock(currentIndex)).coerceAtLeast(0)
        } else if (isPlaying && paragraphStartedAtMs > 0) {
            (android.os.SystemClock.elapsedRealtime() - paragraphStartedAtMs).toInt().coerceAtLeast(0)
        } else {
            return Float.MAX_VALUE // unknown → treat as "well into it", highlight current
        }
        val chars = msInto / 1000f * baseCharsPerSecond * rate
        return chars / avgCharsPerWord
    }

    /** Archive the current article and advance to the next article in the view the
     *  listener was on (falls back to the inbox), playing it (triple headset tap /
     *  play-through completion / archive-and-next). */
    private fun handleArchiveAndNext(keepPlaying: Boolean = isPlaying) {
        val id = articleId ?: return
        // Archiving while paused queues the next article up paused; only a
        // live session (or a natural completion) rolls straight into it.
        scope.launch {
            val current = withContext(Dispatchers.IO) { app.database.articleDao().getById(id) } ?: return@launch
            app.repository.markHeard(id)
            val next = app.repository.nextAfterInView(current)
            if (!current.archived) app.repository.toggleArchive(current)
            Toast.makeText(this@TtsService, "Archived", Toast.LENGTH_SHORT).show()
            if (next != null) {
                handlePlay(
                    Intent(this@TtsService, TtsService::class.java)
                        .setAction(ACTION_PLAY)
                        .putExtra(EXTRA_ARTICLE_ID, next.id)
                        // -1, not 0: the queue reaching an article you were part
                        // way through should pick up where you left off, exactly
                        // as pressing play on it would. A literal 0 counts as an
                        // explicit "start at the top" and outranks the saved
                        // position, which is what used to restart these.
                        .putExtra(EXTRA_START_PARAGRAPH, -1)
                        .putExtra(EXTRA_START_PAUSED, !keepPlaying)
                )
            } else {
                handleStop()
            }
        }
    }

    /** An article finished playing on its own: roll on to the next, archiving
     *  this one in auto-advance ("binge") mode and otherwise just resetting it
     *  to the top. Sleep mode stops instead, except within a book. This is the
     *  single choke point every completion path uses. */
    private fun handleArticleComplete() {
        if (podcastFile != null) {
            // Listened to the end: the episode's audio is done with (tens of
            // MB). The transcript stays; playing it again reads it aloud.
            logDbg("podcast complete — deleting the episode file")
            app.podcastFiles.delete(articleId, articleUrl)
        }
        if (autoAdvance) {
            logDbg("auto-advance: article complete → chime & next")
            playChime() // gentle hand-off cue; only on natural completion in queue mode
            handleArchiveAndNext() // keeps autoAdvance on; stops only when nothing is left
        } else {
            currentIndex = 0
            // Nothing is archived here: that stays the play-through mode's job.
            val finished = articleId
            val sleeping = rateOverride > 0f
            if (finished == null ||
                (sleeping && app.repository.bookOf(finished)?.chapterAfter(finished) == null)
            ) {
                handleStop()
                return
            }
            logDbg("article complete → next")
            playChime()
            app.repository.markHeard(finished)
            app.repository.saveTtsPosition(finished, 0) // as a stop would
            scope.launch {
                val current = withContext(Dispatchers.IO) { app.database.articleDao().getById(finished) }
                val next = when {
                    sleeping -> app.repository.nextChapter(finished)
                    current != null -> app.repository.nextAfterInView(current)
                    else -> null
                }
                // Stopped, paused or sent elsewhere while that was looked up.
                if (articleId != finished || !isPlaying) return@launch
                if (next != null) {
                    handlePlay(
                        Intent(this@TtsService, TtsService::class.java)
                            .setAction(ACTION_PLAY)
                            .putExtra(EXTRA_ARTICLE_ID, next.id)
                            // -1: pick up where you left off, like pressing play on it
                            .putExtra(EXTRA_START_PARAGRAPH, -1)
                    )
                } else {
                    handleStop() // nothing else to play
                }
            }
        }
    }

    /**
     * A short cue played when an article finishes on its own during queued
     * ("play through") playback — the hand-off to the next article. The sound is
     * res/raw/openhat.wav, stored as 16-bit PCM so we can hand the bytes straight
     * to an AudioTrack with no decoder involved. Played on its own one-shot track;
     * we already hold audio focus, so it routes to the same output (e.g. your
     * headphones) and lands in the short gap before the next article's audio
     * begins. Best-effort — never let it disrupt playback.
     */
    private fun playChime() {
        runCatching {
            val bytes = resources.openRawResource(R.raw.openhat).use { it.readBytes() }

            // Minimal RIFF walk: the asset is ours and known-16-bit, but read the
            // format out of the file anyway so swapping the .wav can't desync this.
            fun le16(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
            fun le32(o: Int) = le16(o) or (le16(o + 2) shl 16)
            require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "openhat.wav is not RIFF/WAVE" }
            var sr = 0; var channels = 0; var bits = 0
            var dataOffset = -1; var dataLen = 0
            var p = 12
            while (p + 8 <= bytes.size) {
                val id = String(bytes, p, 4, Charsets.US_ASCII)
                val size = le32(p + 4)
                if (size < 0) break
                when (id) {
                    "fmt " -> { channels = le16(p + 10); sr = le32(p + 12); bits = le16(p + 22) }
                    "data" -> { dataOffset = p + 8; dataLen = minOf(size, bytes.size - dataOffset) }
                }
                p += 8 + size + (size and 1)
            }
            require(sr > 0 && channels > 0 && bits == 16 && dataOffset >= 0) {
                "openhat.wav must be 16-bit PCM (got ${bits}-bit, ${channels}ch @ ${sr}Hz)"
            }

            val pcm = ShortArray(dataLen / 2) {
                val o = dataOffset + it * 2
                (((bytes[o].toInt() and 0xFF) or (bytes[o + 1].toInt() shl 8)).toShort())
            }
            val durationMs = (pcm.size.toLong() * 1000 / (sr.toLong() * channels)).toInt()

            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(playbackAudioAttributes)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(
                            if (channels >= 2) android.media.AudioFormat.CHANNEL_OUT_STEREO
                            else android.media.AudioFormat.CHANNEL_OUT_MONO
                        )
                        .build()
                )
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            outputActiveAt = android.os.SystemClock.elapsedRealtime() + durationMs
            // static tracks don't self-release; tear down once it's finished
            mainHandler.postDelayed({ runCatching { track.stop(); track.release() } }, (durationMs + 250).toLong())
        }.onFailure { logDbg("chime failed: ${it.message}") }
    }

    /** Toggle binge mode. Turning it on while playing just arms the archive-on-
     *  complete behavior; turning it on while idle also starts playback. */
    private fun handleToggleAutoAdvance() {
        if (com.readlater.app.BuildConfig.PODCAST_APP) return // always on there
        autoAdvance = !autoAdvance
        // Kept for a resume after Android closes the player, like a PLAY's mode.
        if (articleId != null && articleId == app.settings.resumeArticleId) {
            app.settings.resumeAutoAdvance = autoAdvance
        }
        Toast.makeText(
            this,
            if (autoAdvance) "Auto-advance on — archives & plays the next when each finishes"
            else "Auto-advance off",
            Toast.LENGTH_SHORT
        ).show()
        if (autoAdvance && !isPlaying) {
            if (articleId != null) handleResume()
        }
        publishState()
        updateNotification()
    }

    /** Move the listening position without changing play/pause state —
     *  works while playing (re-speaks from there), paused, or idle. */
    private fun handleSetPosition(intent: Intent) {
        val requested = intent.getIntExtra(EXTRA_START_PARAGRAPH, -1)
        if (requested < 0 || blocks.isEmpty() || articleId == null) return
        currentIndex = nextSpeakable(requested.coerceIn(0, blocks.size - 1)) ?: return
        articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
        if (isPlaying) playFromCurrent() else {
            discardPlayer() // paused mid-paragraph audio is now stale
            publishState()
            updatePlaybackState()
            updateNotification()
        }
    }

    // ---- sleep timer: pause playback after N minutes (0 = cancel).
    private var sleepTimerEndsAt = 0L
    private val sleepRunnable = Runnable {
        sleepTimerEndsAt = 0L
        if (isPlaying) handlePause()
        Toast.makeText(this, "Sleep timer — paused", Toast.LENGTH_SHORT).show()
        publishState()
    }
    private fun handleSetSleepTimer(minutes: Int) {
        mainHandler.removeCallbacks(sleepRunnable)
        if (minutes > 0) {
            sleepTimerEndsAt = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L
            mainHandler.postDelayed(sleepRunnable, minutes * 60_000L)
            Toast.makeText(this, "Sleep timer set for $minutes min", Toast.LENGTH_SHORT).show()
        } else {
            sleepTimerEndsAt = 0L
            Toast.makeText(this, "Sleep timer off", Toast.LENGTH_SHORT).show()
        }
        publishState()
    }

    /** [forget] = false keeps the article as the Play-to-resume target (used
     *  when we only tidy away a long-paused player). */
    private fun handleStop(forget: Boolean = true) {
        logDbg("STOP (idx=$currentIndex)${if (forget) "" else " (kept for resume)"}")
        pendingStart = false
        reviving = false
        if (forget) app.settings.resumeArticleId = ""
        voice.cancel()
        cancelPausedTimers()
        isPlaying = false
        disarmArchive()
        autoAdvance = false // Stop is the "user intervenes" that ends a binge
        rateOverride = 0f // ...and sleep mode
        tts?.stop()
        mainHandler.removeCallbacks(sleepRunnable)
        sleepTimerEndsAt = 0L
        clearSynthCache()
        releaseWakeLock()
        abandonAudioFocus()
        // Pushing save: sync the final position to the server on the way out.
        articleId?.let { app.repository.saveTtsPosition(it, currentIndex) }
        stateFlow.value = TtsPlaybackState()
        updatePlaybackState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------ speech

    /** Neural Piper voices (sherpa-onnx engine) — preferred when installed. */
    private val sherpaEngine = "com.k2fsa.sherpa.onnx.tts.engine"
    private var initializedEngine: String? = null

    private fun isEngineInstalled(pkg: String): Boolean =
        runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun initTts() {
        val chosen = app.settings.ttsEngine
        var preferred = when {
            chosen.isNotBlank() && isEngineInstalled(chosen) -> chosen
            chosen.isBlank() && isEngineInstalled(sherpaEngine) -> sherpaEngine
            else -> null
        }
        if (preferred != null && preferred == engineBlockedThisSession) preferred = null
        // Re-init when the preferred engine changed (e.g. sherpa was installed
        // or the user picked a different engine while this service was alive).
        if (tts != null && preferred != initializedEngine) {
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
        if (tts != null) return
        initializedEngine = preferred
        logDbg("initTts engine=${preferred ?: "system default"} (pref='${chosen}' blocked=${engineBlockedThisSession != null})")
        initTtsWith(preferred)
    }

    private var initGen = 0

    private fun initTtsWith(engine: String?) {
        val myGen = ++initGen
        logDbg("init engine=${engine ?: "system default"}")
        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                if (myGen != initGen) return@post // superseded (e.g. watchdog restarted init)
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setAudioAttributes(playbackAudioAttributes)
                    tts?.setOnUtteranceProgressListener(utteranceListener)
                    tts?.let(::pickBestVoice)
                    logDbg("engine READY: ${initializedEngine ?: "system default"} voice=${runCatching { tts?.voice?.name }.getOrNull()}")
                    if (isPlaying) resumeSpeaking()
                } else if (engine != null) {
                    logDbg("engine INIT FAILED status=$status: $engine — falling back")
                    Toast.makeText(
                        this@TtsService,
                        "Voice engine failed to start — using the system voice",
                        Toast.LENGTH_LONG
                    ).show()
                    engineBlockedThisSession = engine
                    tts = null
                    initializedEngine = null
                    initTtsWith(null)
                } else {
                    logDbg("system engine init failed status=$status")
                    handleStop()
                }
            }
        }
        tts = if (engine != null) TextToSpeech(this, listener, engine) else TextToSpeech(this, listener)
        // Init watchdog: some engines never call onInit (hung model load) — that
        // looked like a dead play button. Fall back if init is silent for 8s.
        mainHandler.postDelayed({
            if (myGen == initGen && !ttsReady) {
                logDbg("INIT WATCHDOG: ${engine ?: "system"} never signalled init")
                if (engine != null) {
                    engineBlockedThisSession = engine
                    runCatching { tts?.shutdown() }
                    tts = null
                    initializedEngine = null
                    initTtsWith(null)
                } else {
                    Toast.makeText(this, "Text-to-speech isn't responding on this device", Toast.LENGTH_LONG).show()
                    handleStop()
                }
            }
        }, 8_000)
    }

    /**
     * Apply the user's chosen voice when set and available; otherwise upgrade
     * to the highest-quality installed voice for the current language
     * (ties broken in favor of offline voices, so playback survives dead spots).
     */
    private fun pickBestVoice(engine: TextToSpeech) {
        val wanted = app.settings.ttsVoice
        if (wanted.isNotBlank()) {
            val match = runCatching { engine.voices?.firstOrNull { it.name == wanted } }.getOrNull()
            if (match != null) {
                engine.voice = match
                return
            }
        }
        try {
            val current = engine.voice ?: return
            val language = current.locale?.language ?: return
            val best = engine.voices
                ?.filter {
                    it.locale.language == language &&
                        !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                ?.maxWithOrNull(
                    compareBy({ it.quality }, { if (it.isNetworkConnectionRequired) 0 else 1 })
                ) ?: return
            if (best.quality > current.quality) engine.voice = best
        } catch (_: Exception) {
            // Some engines throw from getVoices(); keep the default voice.
        }
    }

    // Playback: the engine SYNTHESIZES each paragraph to a WAV file; we read the
    // raw PCM and stream it to an AudioTrack in OUR process. MediaPlayer failed
    // here (the media service can't decode/route our private files), and — more
    // importantly — audio played by our process is what makes Android route the
    // headset media buttons to Earmark instead of the last music app. Pause/
    // resume seeks by byte offset for true mid-sentence resume. If a file can't
    // be parsed/played we fall back to speak() (audio works, buttons may not).
    // Read on the main thread (handlePause), written on the opus decode thread.
    @Volatile private var audioTrack: android.media.AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile private var playThreadGen = 0
    private var trackSampleRate = 22050
    private var trackChannels = 1
    private var trackStartMs = 0
    private var trackSpeed = 1.0f // AudioTrack playback speed (server audio only)
    private var preparedIdx = -1
    private val readyFiles = mutableSetOf<Int>()
    private val synthesizing = mutableSetOf<Int>()
    // A block whose text exceeds the engine's input limit is synthesized in
    // pieces (see chunkForSynthesis) and the piece WAVs are joined into the one
    // tts-<idx>.wav the rest of the pipeline expects. These track how many
    // pieces a block was split into and how many have come back.
    private val synthPartTotal = mutableMapOf<Int, Int>()
    private val synthPartDone = mutableMapOf<Int, Int>()
    private var awaitingIdx = -1
    private var awaitingFromMs = 0
    private var resumePositionMs = 0
    private var usingSpeakFallback = false
    private var fallbackToasted = false

    /** Paragraphs whose synthesis has already been retried once, so a file that
     *  keeps coming back empty can't retry forever. */
    private val synthRetried = mutableSetOf<Int>()

    /** How many paragraphs in a row have fallen back to speak(). The fallback
     *  latch is lifted at each paragraph boundary (one transient empty file
     *  should not cost the whole article its mid-paragraph resume), but an
     *  engine that genuinely cannot write files stops being retried once this
     *  reaches [MAX_FALLBACK_RUN]. */
    private var fallbackRun = 0
    private var audioStarted = false
    private var playToken = 0

    // --- Continuous device playback: consecutive paragraph WAVs are streamed
    // through ONE AudioTrack (no per-paragraph track recreation, which was the
    // source of the gaps on short paragraphs). deviceBoundaries maps each
    // paragraph's start frame on the track timeline so the highlight follows the
    // real play head and pause/resume can locate the current paragraph + offset.
    private var deviceStreamMode = false
    private val deviceBoundaries = mutableListOf<Triple<Long, Int, Int>>() // startFrame, blockIdx, fromMs
    @Volatile private var deviceAudibleBaseFrame = 0L
    @Volatile private var deviceAudibleFromMs = 0

    private fun synthFile(idx: Int) = java.io.File(cacheDir, "tts-$idx.wav")
    private fun synthPartFile(idx: Int, k: Int) = java.io.File(cacheDir, "tts-$idx.p$k.wav")

    /** Android's TextToSpeech rejects input longer than getMaxSpeechInputLength()
     *  (4000 on every shipping engine); the call returns ERROR and nothing plays.
     *  A newsletter that parses into one big block hits exactly this, which looked
     *  like "TTS stops after a paragraph or two." Keep a margin under the limit. */
    private val maxSynthChars = 3500

    /** Split [text] into <= maxSynthChars pieces, preferring sentence boundaries
     *  and falling back to word boundaries for a single runaway sentence. Short
     *  text (the common case) returns a single piece unchanged. */
    private fun chunkForSynthesis(text: String): List<String> {
        if (text.length <= maxSynthChars) return listOf(text)
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotBlank()) { chunks.add(cur.toString().trim()); cur.setLength(0) } }
        val sentences = Regex("[^.!?]+[.!?]+\\s*|[^.!?]+$").findAll(text).map { it.value }.toList()
            .ifEmpty { listOf(text) }
        for (s in sentences) {
            if (s.length > maxSynthChars) {
                // A single sentence longer than the limit: hard-split on spaces.
                flush()
                var rest = s
                while (rest.length > maxSynthChars) {
                    val cut = rest.lastIndexOf(' ', maxSynthChars).let { if (it <= 0) maxSynthChars else it }
                    chunks.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut)
                }
                if (rest.isNotBlank()) cur.append(rest)
            } else {
                if (cur.length + s.length > maxSynthChars) flush()
                cur.append(s)
            }
        }
        flush()
        return chunks.ifEmpty { listOf(text.take(maxSynthChars)) }
    }

    /** Concatenate the piece WAVs of a split block (see synthesize) into the
     *  single tts-<idx>.wav the streamer plays. Runs off the main thread — several
     *  MB of PCM. Returns false (→ speak fallback) if any piece is unreadable. */
    private fun concatWavParts(idx: Int, total: Int): Boolean {
        return try {
            var sampleRate = 0
            var channels = 0
            val pcm = java.io.ByteArrayOutputStream()
            for (k in 0 until total) {
                val info = parseWav(synthPartFile(idx, k)) ?: return false
                if (sampleRate == 0) { sampleRate = info.sampleRate; channels = info.channels }
                java.io.RandomAccessFile(synthPartFile(idx, k), "r").use { raf ->
                    raf.seek(info.dataOffset)
                    var remaining = info.dataLen
                    val buf = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        pcm.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            if (sampleRate == 0 || pcm.size() == 0) return false
            writeWav(synthFile(idx), pcm.toByteArray(), sampleRate, channels)
            for (k in 0 until total) synthPartFile(idx, k).delete()
            true
        } catch (e: Exception) { logDbg("concat err: ${e.message}"); false }
    }

    /** Write 16-bit PCM out as a mono/stereo WAV. */
    private fun writeWav(file: java.io.File, pcm: ByteArray, sampleRate: Int, channels: Int) {
        fun i32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v shr 8) and 0xff).toByte(),
            ((v shr 16) and 0xff).toByte(), ((v shr 24) and 0xff).toByte()
        )
        fun i16(v: Int) = byteArrayOf((v and 0xff).toByte(), ((v shr 8) and 0xff).toByte())
        java.io.FileOutputStream(file).use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII)); out.write(i32(36 + pcm.size))
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII)); out.write(i32(16)); out.write(i16(1))
            out.write(i16(channels)); out.write(i32(sampleRate))
            out.write(i32(sampleRate * channels * 2)); out.write(i16(channels * 2)); out.write(i16(16))
            out.write("data".toByteArray(Charsets.US_ASCII)); out.write(i32(pcm.size)); out.write(pcm)
        }
    }

    /** All pieces of a split block are back — join them and hand off exactly like
     *  a single-shot synth would. */
    private fun onSynthPartDone(idx: Int) {
        val total = synthPartTotal[idx] ?: return
        val done = (synthPartDone[idx] ?: 0) + 1
        synthPartDone[idx] = done
        if (done < total) return
        synthPartDone.remove(idx)
        synthPartTotal.remove(idx)
        Thread {
            val ok = concatWavParts(idx, total)
            mainHandler.post {
                synthesizing.remove(idx)
                if (ok && synthFile(idx).length() > 128) {
                    readyFiles.add(idx)
                    logDbg("synth done (joined $total) idx=$idx (${synthFile(idx).length()} bytes)")
                    if (idx == awaitingIdx && isPlaying) { awaitingIdx = -1; startFilePlayback(idx, awaitingFromMs) }
                } else {
                    logDbg("synth join FAILED idx=$idx")
                    if (idx == awaitingIdx && isPlaying) { awaitingIdx = -1; beginSpeakFallback("join failed") }
                }
            }
        }.also { it.isDaemon = true }.start()
    }

    // --- Podcast episodes: an episode shared into the app is kept on the phone
    // (PodcastFiles) and played as itself through the same decode-and-stream
    // path as the server voice, so earbud buttons, pause/resume mid-sentence
    // and the paragraph highlight all work unchanged. The server stamps each
    // transcript paragraph with its start time (data-t), which becomes the
    // offsets table the server voice gets from its own metadata.
    private var podcastFile: java.io.File? = null
    private var podcastDurationMs = 0L
    /** Settings.skipPodcastAds, as of when the article was loaded: it decides
     *  which paragraphs are speakable, so it must not change underneath them. */
    private var skipAds = true
    /** The episode's ad breaks to jump over, as [start, end) in ms. Empty when
     *  skipping is off or the transcript's times are not this file's. */
    @Volatile private var podcastAds: List<Pair<Int, Int>> = emptyList()
    /** Exact frame positions when the episode is an MP3 (see Mp3Index); null
     *  for other formats, which MediaExtractor seeks exactly by itself. */
    @Volatile private var podcastIndex: Mp3Index? = null

    /** Start playing a stored episode. False if it can't be read, so the
     *  caller falls back to reading the transcript aloud. */
    private suspend fun startPodcast(episode: java.io.File, id: String): Boolean {
        val index = withContext(Dispatchers.IO) { Mp3Index.build(episode) }
        // The retriever estimates an MP3's length from its bitrate, which is
        // wrong for one stitched from pieces; counting frames is not.
        val durationMs = index?.durationMs?.takeIf { it > 0 }
            ?: withContext(Dispatchers.IO) { audioDurationMs(episode) }
        if (id != articleId || !isPlaying) return false // superseded meanwhile
        if (durationMs <= 0) { logDbg("episode unreadable (${episode.name}) — reading the transcript"); return false }
        podcastFile = episode
        podcastIndex = index
        podcastDurationMs = durationMs
        serverOffsetsMs = podcastOffsets(durationMs)
        // adBreaks hashes the whole file; a read failure there means no skipping, not a crash.
        podcastAds = if (skipAds) withContext(Dispatchers.IO) {
            runCatching { adBreaks(episode, durationMs) }.getOrDefault(emptyList())
        } else emptyList()
        if (id != articleId || !isPlaying) return false
        serverMode = true
        val timed = speakableBlocks.count { (blocks[it] as? Block.Paragraph)?.startSec != null }
        logDbg("podcast: ${episode.length()} bytes, ${durationMs / 1000}s, $timed/${speakableBlocks.size} paragraphs timed, speed ${app.settings.podcastSpeed}, ${podcastAds.size} ad breaks, ${if (index != null) "frame-exact seeks" else "extractor seeks"}")
        updateMetadata()
        startServerStream(msForBlock(currentIndex))
        return true
    }

    /**
     * The ad breaks marked in the transcript, if its times fit this file. A
     * shared episode is the very file the server transcribed. One fetched from
     * a feed may not be — hosts stitch different ads into each download — and
     * jumping by someone else's times would cut the show instead of the ads.
     * Same bytes (the article's url is their hash) or the same length to within
     * a couple of seconds counts as the same cut; anything else skips nothing.
     */
    private fun adBreaks(episode: java.io.File, durationMs: Long): List<Pair<Int, Int>> {
        val ads = blocks.mapNotNull { b ->
            val p = b as? Block.Paragraph ?: return@mapNotNull null
            val start = p.startSec ?: return@mapNotNull null
            val end = p.adEndSec ?: return@mapNotNull null
            p to ((start * 1000).toInt() to (end * 1000).toInt())
        }
        if (ads.isEmpty()) return emptyList()
        val sameBytes = articleUrl == com.readlater.app.data.PodcastFiles.URL_PREFIX +
            com.readlater.app.data.PodcastFiles.hashOf(episode)
        val transcribedMs = ads.firstNotNullOfOrNull { it.first.audioSec }?.let { (it * 1000).toLong() }
        val sameLength = transcribedMs != null && kotlin.math.abs(transcribedMs - durationMs) <= 2000
        if (!sameBytes && !sameLength) {
            logDbg("ads not skipped: this download is ${durationMs / 1000}s, the transcript's was " +
                "${transcribedMs?.div(1000) ?: "?"}s — a different cut")
            return emptyList()
        }
        // Every paragraph of a break carries the same end; a break is the
        // earliest start among them.
        return ads.map { it.second }.groupBy { it.second }
            .map { (end, spans) -> spans.minOf { it.first } to end }
            .sortedBy { it.first }
    }

    /** The ad break playback at [ms] is inside, if any. Not within its last
     *  second: landing there is what jumping out of it looks like. */
    private fun adAt(ms: Int): Pair<Int, Int>? =
        if (podcastFile == null) null // the server voice reading a transcript has no ads to jump
        else podcastAds.firstOrNull { (start, end) -> ms >= start && ms < end - 1000 }

    /** Jump over an ad break; one that runs to the end ends the episode. */
    private fun skipAd(ad: Pair<Int, Int>) {
        val secs = (ad.second - maxOf(ad.first, trackPositionMs())) / 1000
        logDbg("ad break ${ad.first / 1000}s–${ad.second / 1000}s: skipping ${secs}s")
        if (podcastDurationMs > 0 && ad.second >= podcastDurationMs - 1000) {
            handleArticleComplete()
            return
        }
        seekPodcastTo(ad.second)
        Toast.makeText(this, "Skipped ad break (${secs}s)", Toast.LENGTH_SHORT).show()
    }

    /**
     * Fetch a feed episode's audio so it can be played as itself: the server's
     * copy (the bytes it transcribed, so the transcript's times and ad breaks
     * are this file's), else the host's. Null when there is nothing to fetch,
     * the network is the wrong kind, or it failed — every one of which falls
     * back to a voice reading the transcript, which is a worse listen but not
     * a broken one.
     *
     * Metered networks are left alone: an episode is tens of megabytes, and
     * spending someone's data allowance because they pressed play is not a
     * decision this should make quietly.
     */
    private suspend fun downloadEpisode(article: com.readlater.app.data.ArticleEntity): java.io.File? {
        val url = article.audioUrl?.takeIf { it.isNotBlank() } ?: return null
        if (isMetered()) {
            logDbg("episode not downloaded (metered network) — reading the transcript")
            Toast.makeText(this, "Episode audio waits for Wi-Fi — reading the transcript for now", Toast.LENGTH_LONG).show()
            return null
        }
        Toast.makeText(this, "Downloading the episode…", Toast.LENGTH_SHORT).show()
        return fetchEpisode(article, url, serverOnly = false)
    }

    /**
     * An episode downloaded before the server kept its copy came from the
     * host, ads stitched in its own way, and drifts from the transcript at
     * every break. Swap it for the server's copy when there is one and the
     * network allows; otherwise play what is here. The check is a hash of
     * the file, which ad skipping takes anyway.
     */
    private suspend fun replaceHostCopy(
        article: com.readlater.app.data.ArticleEntity,
        file: java.io.File,
    ): java.io.File {
        val url = article.audioUrl?.takeIf { it.isNotBlank() } ?: return file // shared: the very file
        if (!article.url.startsWith(com.readlater.app.data.PodcastFiles.URL_PREFIX)) return file
        if (article.id in noServerCopy) return file
        val same = withContext(Dispatchers.IO) {
            runCatching {
                article.url == com.readlater.app.data.PodcastFiles.URL_PREFIX +
                    com.readlater.app.data.PodcastFiles.hashOf(file)
            }.getOrDefault(true)
        }
        if (same || isMetered()) return file
        logDbg("stored episode is the host's cut — fetching the server's copy")
        return fetchEpisode(article, url, serverOnly = true) ?: file
    }

    /** Episodes the server had no copy of (from before it kept them), so a
     *  host copy of one isn't re-hashed and re-asked about on every play. */
    private val noServerCopy = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Unknown counts as metered: better to read the transcript than to
     *  spend a data allowance on a guess. */
    private fun isMetered(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return runCatching { cm.isActiveNetworkMetered }.getOrDefault(true)
    }

    private suspend fun fetchEpisode(
        article: com.readlater.app.data.ArticleEntity,
        url: String,
        serverOnly: Boolean,
    ): java.io.File? {
        acquireWifiLock()
        return try {
            withContext(Dispatchers.IO) {
                // This runs on the service's main scope, where anything thrown
                // takes the whole app down — so a full disk or a failed move
                // is a failed download, not a crash.
                var spool: java.io.File? = null
                try {
                    spool = app.podcastFiles.spoolFile()
                    val api = app.apiClient
                    val fromServer = article.id !in noServerCopy &&
                        runCatching { api.downloadServerEpisode(article.id, spool) }.getOrDefault(false)
                    if (!fromServer) noServerCopy.add(article.id)
                    val from = when {
                        fromServer -> "server"
                        !serverOnly && runCatching { api.downloadEpisode(url, spool) }.getOrDefault(false) -> "host"
                        else -> null
                    }
                    logDbg("episode for ${article.id}: ${from?.let { "downloaded from the $it" } ?: "download failed"}")
                    if (from == null) {
                        spool.delete()
                        null
                    } else {
                        // Named after the article either way (see PodcastFiles);
                        // the server names its copy by the same extension.
                        val ext = url.substringBefore('?').substringAfterLast('.', "mp3")
                        app.podcastFiles.keep(spool, article.id, ext)
                    }
                } catch (e: java.io.IOException) {
                    spool?.delete()
                    logDbg("episode download failed: ${e.message}")
                    null
                }
            }
        } finally {
            releaseWifiLock()
        }
    }

    private fun audioDurationMs(file: java.io.File): Long {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * Start time (ms) of each speakable block. Transcript paragraphs carry their
     * own; any without one (a transcript made before timestamps, or the
     * "Transcribing…" stub) are placed by where their text falls between the
     * nearest known times, with the start and end of the episode as bounds.
     */
    private fun podcastOffsets(durationMs: Long): IntArray {
        val n = speakableBlocks.size
        val charAt = LongArray(n + 1)
        for (i in 0 until n) charAt[i + 1] = charAt[i] + (speakableText(blocks[speakableBlocks[i]])?.length ?: 0)
        val known = arrayOfNulls<Long>(n + 1)
        for (i in 0 until n) {
            known[i] = (blocks[speakableBlocks[i]] as? Block.Paragraph)?.startSec?.let { (it * 1000).toLong() }
        }
        if (known[0] == null) known[0] = 0L
        known[n] = durationMs
        val out = IntArray(n)
        var prev = 0 // index of the last known anchor
        var last = 0L
        for (i in 0 until n) {
            val t = known[i] ?: run {
                val next = (i + 1..n).first { known[it] != null }
                val t0 = known[prev]!!
                val t1 = known[next]!!
                val span = (charAt[next] - charAt[prev]).coerceAtLeast(1)
                t0 + (t1 - t0) * (charAt[i] - charAt[prev]) / span
            }
            if (known[i] != null) prev = i
            last = maxOf(last, t.coerceIn(0L, durationMs)) // the lookup needs them in order
            out[i] = last.toInt()
        }
        return out
    }

    /** Where playback is in the episode (ms), playing or paused. */
    private fun podcastPositionMs(): Int = when {
        isPlaying -> trackPositionMs()
        resumePositionMs > 0 -> resumePositionMs
        else -> msForBlock(currentIndex)
    }

    /** Jump to [ms] in the episode, keeping play/pause as it is. */
    private fun seekPodcastTo(ms: Int) {
        if (podcastFile == null) return
        val target = ms.coerceIn(0, podcastDurationMs.toInt().coerceAtLeast(0))
        currentIndex = blockForMs(target)
        articleId?.let { app.repository.saveTtsPositionLocal(it, currentIndex) }
        if (isPlaying) {
            startServerStream(target)
        } else {
            discardPlayer()
            resumePositionMs = target
            publishState()
        }
        updatePlaybackState()
        updateNotification()
    }

    /** Skip ahead in an episode. Past the end is the end. [announce] is for the
     *  blind gesture: with the reader open you can see the transcript move. */
    private fun handleSkipPodcast(deltaMs: Int, announce: Boolean = true) {
        val target = (podcastPositionMs() + deltaMs).coerceAtLeast(0)
        logDbg("podcast skip ${deltaMs / 1000}s → ${target / 1000}s of ${podcastDurationMs / 1000}s")
        if (podcastDurationMs > 0 && target >= podcastDurationMs) {
            handleArticleComplete()
            return
        }
        seekPodcastTo(target)
        if (announce) Toast.makeText(
            this,
            if (deltaMs < 0) "Back ${-deltaMs / 1000}s" else "Skipped ahead ${deltaMs / 1000}s",
            Toast.LENGTH_SHORT
        ).show()
    }

    /** The podcast speed changed in the reader: carry on from here at the new speed. */
    private fun handleSetSpeed() {
        if (podcastFile == null || !isPlaying) return
        startServerStream(trackPositionMs())
        updatePlaybackState()
    }

    /** Position and length for the lock-screen timeline: real for an episode,
     *  estimated from the text for a voice. */
    private fun timelinePositionMs(): Long =
        if (podcastFile != null) podcastPositionMs().toLong() else positionMs(currentIndex)

    private fun timelineDurationMs(): Long =
        if (podcastFile != null && podcastDurationMs > 0) podcastDurationMs else totalDurationMs

    // --- Server voice (Kokoro): one downloaded WAV for the whole article,
    // played continuously; playback time maps to app paragraphs via the
    // server's per-paragraph offsets so highlight/resume keep working.
    private var serverMode = false
    private var serverFormat = "wav"
    private var serverOffsetsMs = IntArray(0)
    private var speakableBlocks: List<Int> = emptyList() // app block indices that are speakable
    private fun serverAudioFile(id: String, ext: String) = java.io.File(cacheDir, "server-$id.$ext")

    // --- Server voice, STREAMED: when the whole-article audio isn't made yet,
    // the server makes it a few sentences at a time as we ask (see
    // ttsstream.js), so playback starts after one short segment instead of
    // after the whole article. Segments play back to back through one
    // AudioTrack, like deviceStreamMode. serverMode stays true alongside.
    // Positions here are paragraph-relative: resumePositionMs is ms into the
    // paused paragraph (cloudResumePara, the server's paragraph index).
    private var cloudStream = false
    private var cloudVersion = ""
    private var cloudSegParas = IntArray(0) // server paragraph spoken by each segment
    private var cloudParagraphs = 0
    private var cloudResumePara = -1
    /** Where each written segment begins on the track: source ms since the
     *  track started, the app block and server paragraph it speaks, and how far
     *  into that paragraph it starts. */
    private class CloudMark(val startMs: Int, val block: Int, val para: Int, val msIntoPara: Int)
    private val cloudMarks = mutableListOf<CloudMark>()
    /** Named by the stream ([gen]) too: a stopped stream's late downloads and
     *  cleanup must not touch the files of the one that replaced it. */
    private fun cloudSegFile(gen: Int, k: Int) = java.io.File(cacheDir, "cloudseg-$gen-$k.opus")
    private fun deleteCloudSegFiles() {
        cacheDir.listFiles()?.filter { it.name.startsWith("cloudseg-") }?.forEach { it.delete() }
    }

    // Map between server paragraph index and app speakable-block position. When
    // the two segmentations have the same count this is 1:1; when they differ
    // (the server splits <p>/<li> differently than the reader) we map
    // proportionally so the highlight tracks across the whole article instead
    // of stalling partway.
    /** How many paragraphs the server's audio has, however it is being played. */
    private fun serverParaCount(): Int = if (cloudStream) cloudParagraphs else serverOffsetsMs.size

    private fun blockForServerParagraph(p: Int): Int {
        if (speakableBlocks.isEmpty()) return currentIndex
        val n = serverParaCount()
        val m = speakableBlocks.size
        val q = if (n == m || n <= 1) p else Math.round(p.toDouble() * (m - 1) / (n - 1)).toInt()
        return speakableBlocks[q.coerceIn(0, m - 1)]
    }

    private fun serverParagraphForBlock(blockIdx: Int): Int {
        val n = serverParaCount()
        val m = speakableBlocks.size
        if (n == 0 || m == 0) return 0
        val q = speakableBlocks.indexOfFirst { it >= blockIdx }.let { if (it < 0) m - 1 else it }
        val p = if (n == m || m <= 1) q else Math.round(q.toDouble() * (n - 1) / (m - 1)).toInt()
        return p.coerceIn(0, n - 1)
    }

    /** App block index playing at time [ms]. */
    private fun blockForMs(ms: Int): Int {
        if (serverOffsetsMs.isEmpty() || speakableBlocks.isEmpty()) return currentIndex
        var p = 0
        for (i in serverOffsetsMs.indices) { if (serverOffsetsMs[i] <= ms) p = i else break }
        return blockForServerParagraph(p)
    }

    /** Playback time (ms) at which app block [blockIdx] starts. */
    private fun msForBlock(blockIdx: Int): Int {
        if (serverOffsetsMs.isEmpty() || speakableBlocks.isEmpty()) return 0
        return serverOffsetsMs[serverParagraphForBlock(blockIdx)]
    }

    /** Resume playback of the current paragraph in whichever mode is active. */
    private fun playFromCurrent() {
        when {
            cloudStream -> startCloudStream(currentIndex, 0, -1)
            serverMode -> startServerStream(msForBlock(currentIndex))
            else -> speakCurrent()
        }
    }

    // What playbackHeadPosition counts, once a playback speed is set, is not
    // the same on every device: some report the frames RENDERED to the output
    // (so the head advances in real time, and the source position advances
    // speed× faster), others the SOURCE frames handed over and consumed (the
    // head itself advances speed× faster, and already is the source position).
    //
    // This code assumed the first. On a device that does the second, a podcast
    // at 2× ran the transcript through at twice the real pace — the highlight
    // drifting further ahead the longer you listened. It was invisible for the
    // voices because they play at about 1×, where the two readings coincide.
    //
    // So measure it instead of believing either: compare the head's rate
    // against the wall clock a second or so into playback, and keep the factor
    // that turns head frames into source frames.
    private var trackPlayAt = 0L
    @Volatile private var headFactor = 0f // 0 = not measured yet

    /** How long playback must run before the head's rate can be told apart. */
    private val calibrateAfterMs = 1500L

    // ---- output warm-up ----------------------------------------------------
    //
    // Bluetooth earbuds (and some audio outputs) fade in when audio starts after
    // the link has been idle: the first second of speech came out ramping up
    // from silence, and the opening words were hard to hear. So when nothing of
    // ours has played for a moment, play a short stretch of silence first and
    // start the real track once it has finished — the ramp happens over
    // nothing. Back-to-back starts (skips, next article) find the output still
    // awake and start at once. Silence goes on its own one-shot track, so none
    // of the position bookkeeping on the real track moves.
    private var outputActiveAt = 0L
    private var warmGen = 0
    /** Where the start waiting on a warm-up will play from (-1 = none waiting). */
    private var warmPendingFromMs = -1
    private val warmIdleMs = 1500L
    private val warmUpMs = 700

    /** True (and a warm-up is under way) when [start] will be called later. */
    private fun warmOutputFirst(fromMs: Int, start: () -> Unit): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (audioTrack != null || now - outputActiveAt < warmIdleMs) return false
        outputActiveAt = now
        val myWarm = ++warmGen
        warmPendingFromMs = fromMs
        val sr = 48_000
        val silence = ShortArray(sr * warmUpMs / 1000)
        val t = runCatching {
            android.media.AudioTrack.Builder()
                .setAudioAttributes(playbackAudioAttributes)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(silence.size * 2)
                .build()
                .also { it.write(silence, 0, silence.size); it.play() }
        }.getOrElse { logDbg("warm-up failed: ${it.message}"); return false }
        mainHandler.postDelayed({
            runCatching { t.stop(); t.release() }
            // Superseded (pause, stop, another start) → that path owns the player now.
            if (myWarm == warmGen) warmPendingFromMs = -1
            if (myWarm == warmGen && isPlaying) {
                outputActiveAt = android.os.SystemClock.elapsedRealtime()
                start()
            }
        }, warmUpMs.toLong())
        return true
    }

    /** Called right after AudioTrack.play() — the clock the measurement uses. */
    private fun markTrackStarted() {
        trackPlayAt = android.os.SystemClock.elapsedRealtime()
        headFactor = 0f
    }

    /** ms of SOURCE audio played on the current AudioTrack. */
    private fun trackPositionMs(): Int {
        val t = audioTrack ?: return trackStartMs
        val frames = runCatching { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
        val elapsed = android.os.SystemClock.elapsedRealtime() - trackPlayAt
        if (headFactor == 0f) {
            if (trackPlayAt == 0L || elapsed < calibrateAfterMs || frames < trackSampleRate / 4) {
                // Not enough to measure yet. Audio moves through the source at
                // the playback speed, so the wall clock is the better guess for
                // the first second — and it is only ever this first second.
                return trackStartMs + (elapsed.coerceAtLeast(0L) * trackSpeed).toInt()
            }
            headFactor = measureHeadFactor(frames, elapsed)
        }
        return trackStartMs + (frames * 1000.0 / trackSampleRate * headFactor).toInt()
    }

    /** 1.0 when the head already counts source frames, the playback speed when
     *  it counts rendered ones. The two candidates are a whole speed factor
     *  apart, so the boundary sits between them and noise cannot reach it. */
    private fun measureHeadFactor(frames: Long, elapsedMs: Long): Float {
        if (trackSpeed <= 1.02f) return 1f // the two readings coincide anyway
        val framesPerSecond = frames * 1000.0 / elapsedMs
        val boundary = trackSampleRate * Math.sqrt(trackSpeed.toDouble())
        val f = if (framesPerSecond > boundary) 1f else trackSpeed
        logDbg("playback head: ${framesPerSecond.toInt()} frames/s at ${trackSampleRate}Hz," +
            " speed=$trackSpeed → head counts ${if (f == 1f) "source" else "rendered"} frames")
        return f
    }

    /** How far the head must reach for [sourceFrames] of audio to have been
     *  heard. Depends on what the head counts, so it goes through the same
     *  measured factor — otherwise the end of an episode is called early. */
    private fun headFramesToDrain(sourceFrames: Long): Long {
        val f = if (headFactor > 0f) headFactor else trackSpeed.coerceAtLeast(1f)
        return (sourceFrames / f).toLong()
    }

    /**
     * Run a started AudioTrack at [speed], pitch preserved, and record the speed
     * that actually took.
     *
     * Two traps, both of which bit. The track must ALREADY BE PLAYING: setting
     * playbackParams on a track that hasn't started throws IllegalStateException
     * on plenty of devices, and that throw used to be swallowed whole — so an
     * episode played at 1× while trackSpeed said 2×, and since the highlight,
     * the resume position and the end-of-audio wait are all derived from
     * trackSpeed, the transcript ran through at twice the pace of the audio.
     * And the device may clamp or refuse a rate anyway. So the asked-for speed
     * is never assumed: [trackSpeed] is read back from the track, and if the
     * two differ the log says so.
     */
    private fun applyTrackSpeed(track: android.media.AudioTrack, speed: Float) {
        trackSpeed = 1.0f
        val wanted = speed.coerceIn(0.25f, 4.0f)
        try {
            // Mutate the track's own params rather than a fresh PlaybackParams:
            // a blank one carries "unset" fields that some devices reject.
            track.playbackParams = track.playbackParams.setSpeed(wanted).setPitch(1.0f)
        } catch (e: Exception) {
            logDbg("playback speed ${wanted}× refused (buffer ${track.bufferSizeInFrames} frames): ${e.message}")
        }
        val effective = runCatching { track.playbackParams.speed }.getOrDefault(0f)
        trackSpeed = if (effective > 0.05f) effective else 1.0f
        if (kotlin.math.abs(trackSpeed - wanted) > 0.01f) {
            logDbg("playback speed asked ${wanted}×, running at ${trackSpeed}×")
        }
    }

    private fun releasePlayer() {
        playThreadGen++            // signal any streaming thread to stop
        warmGen++                  // and any start still waiting on a warm-up
        warmPendingFromMs = -1
        deviceStreamMode = false
        val t = audioTrack
        if (t != null) outputActiveAt = android.os.SystemClock.elapsedRealtime()
        audioTrack = null
        playThread = null
        preparedIdx = -1
        runCatching { t?.pause() }
        runCatching { t?.flush() }
        runCatching { t?.release() }
    }

    /** Release the player and forget the paused position (position changed). */
    private fun discardPlayer() {
        releasePlayer()
        resumePositionMs = 0
        cloudResumePara = -1
        playToken++
        cancelAudioWatchdog()
    }

    /** Full reset: new article or stop. */
    private fun clearSynthCache() {
        discardPlayer()
        readyFiles.clear()
        synthesizing.clear()
        synthPartTotal.clear()
        synthPartDone.clear()
        awaitingIdx = -1
        usingSpeakFallback = false
        fallbackToasted = false
        synthRetried.clear()
        fallbackRun = 0
        serverMode = false
        cloudStream = false
        cloudSegParas = IntArray(0)
        deleteCloudSegFiles()
        podcastFile = null
        podcastDurationMs = 0L
        podcastAds = emptyList()
        podcastIndex = null
        cacheDir.listFiles()?.filter { it.name.startsWith("tts-") }?.forEach { it.delete() }
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            if (utteranceId?.startsWith("spk-") == true) mainHandler.post {
                audioStarted = true
                cancelAudioWatchdog()
                logDbg("speaking (fallback) idx=$currentIndex")
                updateNotification()
            }
        }

        override fun onDone(utteranceId: String?) {
            val id = utteranceId ?: return
            mainHandler.post {
                when {
                    id.startsWith("synth-") -> {
                        val rest = id.removePrefix("synth-")
                        // "synth-<idx>-<k>" is one piece of a split block; wait
                        // for onSynthPartDone to join them. "synth-<idx>" is the
                        // single-shot form.
                        if (rest.contains('-')) {
                            onSynthPartDone(rest.substringBefore('-').toIntOrNull() ?: return@post)
                            return@post
                        }
                        val idx = rest.toIntOrNull() ?: return@post
                        synthesizing.remove(idx)
                        val f = synthFile(idx)
                        if (f.exists() && f.length() > 128) {
                            readyFiles.add(idx)
                            logDbg("synth done idx=$idx (${f.length()} bytes)")
                            if (idx == awaitingIdx && isPlaying) { awaitingIdx = -1; startFilePlayback(idx, awaitingFromMs) }
                        } else {
                            logDbg("synth EMPTY idx=$idx")
                            // Usually a transient engine hiccup rather than a
                            // paragraph the engine can't say: the same engine
                            // handles the paragraphs either side of it fine. Give
                            // it one more go before dropping to speak(), which
                            // cannot resume mid-paragraph. awaitingIdx stays set,
                            // so playback still follows the retry.
                            if (synthRetried.add(idx)) {
                                logDbg("synth retry idx=$idx")
                                runCatching { synthFile(idx).delete() }
                                synthesize(idx)
                            } else if (idx == awaitingIdx && isPlaying) {
                                awaitingIdx = -1
                                beginSpeakFallback("empty synth file")
                            }
                        }
                    }
                    id.startsWith("spk-") -> {
                        val rest = id.removePrefix("spk-")
                        // "spk-<idx>-<k>" is a non-final piece — don't advance yet.
                        if (rest.contains('-')) return@post
                        val idx = rest.toIntOrNull() ?: return@post
                        if (usingSpeakFallback && isPlaying && idx == currentIndex) {
                            logDbg("done (fallback) idx=$idx")
                            advanceAndSpeak()
                        }
                    }
                }
            }
        }

        private fun failed(utteranceId: String?) {
            val id = utteranceId ?: return
            mainHandler.post {
                if (id.startsWith("synth-")) {
                    // Covers both "synth-<idx>" and a piece "synth-<idx>-<k>":
                    // any piece failing fails the whole block (→ speak fallback).
                    val idx = id.removePrefix("synth-").substringBefore('-').toIntOrNull() ?: return@post
                    synthesizing.remove(idx)
                    synthPartTotal.remove(idx)
                    synthPartDone.remove(idx)
                    logDbg("synth ERROR idx=$idx")
                    if (idx == awaitingIdx && isPlaying) { awaitingIdx = -1; beginSpeakFallback("synth error") }
                } else if (id.startsWith("spk-") && isPlaying) {
                    logDbg("fallback speak ERROR")
                    failEngineAndRetry("The voice engine reported an error")
                }
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) = failed(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = failed(utteranceId)
    }

    private fun advanceAndSpeak() {
        val next = nextSpeakable(currentIndex + 1)
        if (next == null) {
            // Genuinely finished the article. Reset the listening position so a
            // replay starts from the top rather than the last paragraph.
            logDbg("article complete at idx=$currentIndex / ${blocks.size} blocks")
            handleArticleComplete()
        } else {
            currentIndex = next
            articleId?.let { app.repository.saveTtsPositionLocal(it, next) }
            // A new paragraph is a fresh chance at the file path. Without this
            // the flag set for ONE bad paragraph survived to the end of the
            // article, and every pause after it resumed from the paragraph top
            // (resumeSpeaking hard-codes 0 in fallback). Given up on only once
            // the engine has failed this many paragraphs in a row.
            if (usingSpeakFallback && fallbackRun < MAX_FALLBACK_RUN) {
                logDbg("retrying file synthesis at idx=$next (fallback run=$fallbackRun)")
                usingSpeakFallback = false
            }
            // Neural voice: insert a short beat before the next paragraph so it's
            // easier to follow. Skipped for the system voice (which already
            // pauses at paragraph breaks). Cancelled if the user pauses/seeks.
            if (initializedEngine == sherpaEngine) {
                val token = playToken
                mainHandler.postDelayed({
                    if (isPlaying && playToken == token && currentIndex == next) speakCurrent()
                }, KALDI_PARAGRAPH_GAP_MS)
            } else {
                speakCurrent()
            }
        }
    }

    /** Start the current paragraph from the beginning. */
    private fun speakCurrent() {
        val idx = nextSpeakable(currentIndex) ?: run { handleStop(); return }
        currentIndex = idx
        resumePositionMs = 0
        markParagraphStart()
        playParagraph(idx, 0)
    }

    /** Resume: continue the current paragraph from where we paused (we release
     *  the AudioTrack on pause, so we re-stream from the saved byte offset). */
    private fun resumeSpeaking() {
        if (cloudStream) {
            // resumePositionMs is ms into the paused paragraph here (zeroed by
            // a paused next/prev/seek, like the other modes).
            startCloudStream(currentIndex, resumePositionMs, cloudResumePara)
            return
        }
        if (serverMode) {
            // A paused next/prev/seek discards the player and zeroes the saved
            // offset; start from the paragraph it moved to, not the top.
            startServerStream(if (resumePositionMs > 0) resumePositionMs else msForBlock(currentIndex))
            return
        }
        val idx = nextSpeakable(currentIndex) ?: run { handleStop(); return }
        currentIndex = idx
        playParagraph(idx, if (usingSpeakFallback) 0 else resumePositionMs)
    }

    private fun playParagraph(idx: Int, fromMs: Int) {
        if (tts == null || !ttsReady) { initTts(); return } // onInit → resumeSpeaking
        audioStarted = false
        playToken++
        if (usingSpeakFallback) { speakFallback(idx); return }
        if (readyFiles.contains(idx) && synthFile(idx).exists()) {
            startFilePlayback(idx, fromMs)
        } else {
            awaitingIdx = idx
            awaitingFromMs = fromMs
            releasePlayer()
            synthesize(idx)
            armAudioWatchdog(playToken)
            publishState(); updatePlaybackState(); updateNotification()
        }
    }

    /** Queue synthesis of the next few paragraphs so short ones don't outrun
     *  the engine (the cause of gaps between short paragraphs). synthesize() is
     *  idempotent, so re-requesting already-ready/in-flight ones is free. */
    private fun prefetchAhead(fromIdx: Int) {
        var p = fromIdx
        var queued = 0
        while (queued < PREFETCH_AHEAD) {
            val n = nextSpeakable(p + 1) ?: break
            synthesize(n)
            p = n
            queued++
        }
    }

    private fun synthesize(idx: Int) {
        if (idx < 0 || synthesizing.contains(idx) || readyFiles.contains(idx)) return
        val engine = tts ?: return
        val text = synthTextFor(idx) ?: return
        synthesizing.add(idx)
        engine.setSpeechRate(deviceRate())
        val chunks = chunkForSynthesis(text)
        if (chunks.size == 1) {
            logDbg("synth queue idx=$idx (${text.length} chars) engine=${initializedEngine ?: "system"}")
            val res = engine.synthesizeToFile(text, android.os.Bundle(), synthFile(idx), "synth-$idx")
            if (res != TextToSpeech.SUCCESS) {
                synthesizing.remove(idx)
                logDbg("synth REJECTED idx=$idx code=$res")
                if (idx == awaitingIdx) beginSpeakFallback("synth rejected")
            }
            return
        }
        // Oversized block: synthesize each piece to its own file; onSynthPartDone
        // joins them once all pieces are back. Piece ids are "synth-<idx>-<k>";
        // the un-suffixed "synth-<idx>" stays the single-shot form.
        logDbg("synth queue idx=$idx in ${chunks.size} pieces (${text.length} chars) engine=${initializedEngine ?: "system"}")
        synthPartTotal[idx] = chunks.size
        synthPartDone[idx] = 0
        for ((k, chunk) in chunks.withIndex()) {
            val res = engine.synthesizeToFile(chunk, android.os.Bundle(), synthPartFile(idx, k), "synth-$idx-$k")
            if (res != TextToSpeech.SUCCESS) {
                synthesizing.remove(idx)
                synthPartTotal.remove(idx)
                synthPartDone.remove(idx)
                logDbg("synth piece REJECTED idx=$idx k=$k code=$res")
                if (idx == awaitingIdx) beginSpeakFallback("synth piece rejected")
                return
            }
        }
    }

    /** Parsed PCM WAV layout. */
    private data class WavInfo(val sampleRate: Int, val channels: Int, val bits: Int, val dataOffset: Long, val dataLen: Long)

    private fun parseWav(file: java.io.File): WavInfo? = try {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val riff = ByteArray(12); raf.readFully(riff)
            fun tag(b: ByteArray, o: Int) = String(b, o, 4, Charsets.US_ASCII)
            if (tag(riff, 0) != "RIFF" || tag(riff, 8) != "WAVE") return null
            var sampleRate = 0; var channels = 0; var bits = 0
            var dataOffset = -1L; var dataLen = 0L
            val hdr = ByteArray(8)
            while (raf.filePointer + 8 <= raf.length()) {
                raf.readFully(hdr)
                val id = tag(hdr, 0)
                // little-endian chunk size
                val size = ((hdr[4].toLong() and 0xFF)) or ((hdr[5].toLong() and 0xFF) shl 8) or
                    ((hdr[6].toLong() and 0xFF) shl 16) or ((hdr[7].toLong() and 0xFF) shl 24)
                if (id == "fmt ") {
                    val fmt = ByteArray(size.toInt().coerceAtLeast(16)); raf.readFully(fmt, 0, minOf(fmt.size, size.toInt()))
                    channels = (fmt[2].toInt() and 0xFF) or ((fmt[3].toInt() and 0xFF) shl 8)
                    sampleRate = (fmt[4].toInt() and 0xFF) or ((fmt[5].toInt() and 0xFF) shl 8) or
                        ((fmt[6].toInt() and 0xFF) shl 16) or ((fmt[7].toInt() and 0xFF) shl 24)
                    bits = (fmt[14].toInt() and 0xFF) or ((fmt[15].toInt() and 0xFF) shl 8)
                    if (size.toInt() > fmt.size) raf.seek(raf.filePointer + (size - fmt.size))
                } else if (id == "data") {
                    dataOffset = raf.filePointer
                    dataLen = minOf(size, raf.length() - dataOffset)
                    break
                } else {
                    raf.seek(raf.filePointer + size + (size and 1)) // chunks are word-aligned
                }
            }
            if (sampleRate <= 0 || bits != 16 || channels <= 0 || dataOffset < 0) null
            else WavInfo(sampleRate, channels, bits, dataOffset, dataLen)
        }
    } catch (e: Exception) { logDbg("WAV parse err: ${e.message}"); null }

    /**
     * Play from [idx] onward through ONE continuous AudioTrack, feeding
     * consecutive paragraph WAVs into it back-to-back. This removes the gap that
     * used to appear between paragraphs (each previously got its own AudioTrack,
     * and the teardown/setup was audible — worst on short paragraphs). The
     * highlight follows the real play head via [deviceBoundaries]; the neural
     * (sherpa) engine gets a short silence between paragraphs, the system voice
     * plays gaplessly. The first paragraph's file must already be synthesized
     * (the caller guarantees this); later ones are awaited from the prefetch.
     */
    private fun startFilePlayback(idx: Int, fromMs: Int) {
        if (warmOutputFirst(fromMs) { startFilePlayback(idx, fromMs) }) return
        releasePlayer()
        val file0 = synthFile(idx)
        val wav0 = parseWav(file0) ?: run { logDbg("bad WAV idx=$idx"); beginSpeakFallback("unparseable wav"); return }
        try {
            val channelMask = if (wav0.channels >= 2) android.media.AudioFormat.CHANNEL_OUT_STEREO
                else android.media.AudioFormat.CHANNEL_OUT_MONO
            val minBuf = android.media.AudioTrack.getMinBufferSize(
                wav0.sampleRate, channelMask, android.media.AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(64 * 1024)
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(playbackAudioAttributes)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setSampleRate(wav0.sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            trackSampleRate = wav0.sampleRate
            trackChannels = wav0.channels
            trackStartMs = fromMs
            trackSpeed = 1.0f // device audio is already synthesized at the set rate
            preparedIdx = idx
            currentIndex = idx
            audioStarted = true
            deviceStreamMode = true
            synchronized(deviceBoundaries) { deviceBoundaries.clear() }
            cancelAudioWatchdog()
            track.play()
            markTrackStarted()
            fallbackRun = 0 // audio is actually coming out of the file path again
            logDbg("playing (stream) idx=$idx sr=${wav0.sampleRate} ch=${wav0.channels} from=${fromMs}ms")
            prefetchAhead(idx)
            publishState(); updatePlaybackState(); updateNotification()

            val silenceMs = if (initializedEngine == sherpaEngine) KALDI_PARAGRAPH_GAP_MS else DEVICE_PARAGRAPH_GAP_MS
            val myGen = ++playThreadGen
            playThread = Thread {
                try {
                    var para = idx
                    var firstPara = true
                    var writtenFrames = 0L
                    var lastHi = -1
                    val toDelete = ArrayDeque<Int>() // delete with a lag so resume keeps the audible file
                    while (myGen == playThreadGen) {
                        val f = synthFile(para)
                        // wait for this paragraph's audio (prefetch usually has it ready)
                        var waited = 0
                        while (myGen == playThreadGen &&
                            !(readyFiles.contains(para) && f.exists() && f.length() > 128)) {
                            mainHandler.post { if (!synthesizing.contains(para) && !readyFiles.contains(para)) synthesize(para) }
                            Thread.sleep(30); waited += 30
                            if (waited > 15000) { // synthesis stalled — fall back to system speak
                                mainHandler.post { if (myGen == playThreadGen && isPlaying) beginSpeakFallback("synth stall idx=$para") }
                                return@Thread
                            }
                        }
                        if (myGen != playThreadGen) break
                        val wav = parseWav(f) ?: run {
                            mainHandler.post { if (myGen == playThreadGen && isPlaying) beginSpeakFallback("bad wav idx=$para") }
                            return@Thread
                        }
                        val frameBytes = wav.channels * 2
                        val fromForPara = if (firstPara) fromMs else 0
                        synchronized(deviceBoundaries) { deviceBoundaries.add(Triple(writtenFrames, para, fromForPara)) }
                        val curPara = para
                        mainHandler.post { if (myGen == playThreadGen && isPlaying) prefetchAhead(curPara) }

                        val startByte = wav.dataOffset + (fromForPara.toLong() * wav.sampleRate / 1000 * frameBytes)
                            .coerceIn(0L, wav.dataLen)
                        java.io.RandomAccessFile(f, "r").use { raf ->
                            raf.seek(startByte)
                            val buf = ByteArray(16 * 1024)
                            var remaining = wav.dataOffset + wav.dataLen - startByte
                            while (myGen == playThreadGen && remaining > 0) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = raf.read(buf, 0, toRead)
                                if (n <= 0) break
                                var off = 0
                                while (off < n && myGen == playThreadGen) {
                                    val w = track.write(buf, off, n - off)
                                    if (w <= 0) { off = -1; break }
                                    off += w
                                    writtenFrames += w / frameBytes
                                }
                                if (off < 0) break
                                remaining -= n
                                // move the highlight to whatever paragraph is actually audible
                                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                val b = synchronized(deviceBoundaries) { deviceBoundaries.lastOrNull { it.first <= head } }
                                if (b != null && b.second != lastHi) {
                                    lastHi = b.second
                                    deviceAudibleBaseFrame = b.first
                                    deviceAudibleFromMs = b.third
                                    mainHandler.post {
                                        if (myGen == playThreadGen && isPlaying && deviceStreamMode) {
                                            currentIndex = b.second
                                            preparedIdx = b.second
                                            markParagraphStart()
                                            articleId?.let { app.repository.saveTtsPositionLocal(it, b.second) }
                                            publishState(); updateNotification()
                                        }
                                    }
                                }
                            }
                        }
                        firstPara = false
                        toDelete.addLast(curPara)
                        while (toDelete.size > 2) { // keep the last two behind the writer for resume
                            val old = toDelete.removeFirst()
                            mainHandler.post { synthFile(old).delete(); readyFiles.remove(old) }
                        }

                        val next = nextSpeakable(para + 1)
                        if (next == null) {
                            val deadline = System.currentTimeMillis() +
                                (writtenFrames * 1000L / trackSampleRate) + 2000
                            while (myGen == playThreadGen &&
                                (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < writtenFrames &&
                                System.currentTimeMillis() < deadline
                            ) Thread.sleep(40)
                            if (myGen == playThreadGen) mainHandler.post {
                                if (myGen == playThreadGen && isPlaying && deviceStreamMode) {
                                    logDbg("stream complete at idx=$para (${writtenFrames} frames)")
                                    handleArticleComplete()
                                }
                            }
                            return@Thread
                        }
                        // neural engine: a short beat between paragraphs (gapless otherwise)
                        if (silenceMs > 0 && myGen == playThreadGen) {
                            var silFrames = silenceMs * wav.sampleRate / 1000
                            val sil = ByteArray(8 * 1024)
                            while (silFrames > 0 && myGen == playThreadGen) {
                                val want = minOf(sil.size.toLong(), silFrames * frameBytes).toInt()
                                val w = track.write(sil, 0, want)
                                if (w <= 0) break
                                writtenFrames += w / frameBytes
                                silFrames -= w / frameBytes
                            }
                        }
                        para = next
                    }
                } catch (e: Exception) {
                    mainHandler.post {
                        if (myGen == playThreadGen) {
                            logDbg("stream ERROR: ${e.message}")
                            if (isPlaying) beginSpeakFallback("stream error")
                        }
                    }
                }
            }.also { it.isDaemon = true; it.start() }
        } catch (e: Exception) {
            logDbg("AudioTrack INIT ERROR idx=$idx: ${e.message}")
            beginSpeakFallback("audiotrack init")
        }
    }

    /**
     * Try to play server-synthesized (Kokoro) audio. Returns true if it started.
     * Whole-article audio the server already has is downloaded and played as
     * one file; otherwise it is streamed, segment by segment ([startCloudStream]).
     * False (the caller uses the device voice) when the server can't be reached.
     */
    private suspend fun tryStartServerVoice(id: String, wait: Boolean = false): Boolean {
        // Bounded check so a slow/cold server doesn't delay the device-voice
        // fallback. Peek: a status check that doesn't start whole-article
        // generation — streaming makes only what is listened to.
        // Sleep mode ([wait]) gives a cold server longer before settling.
        val initial = kotlinx.coroutines.withTimeoutOrNull(if (wait) 15_000L else 5000L) { app.apiClient.audioMeta(id, peek = true) }
        if (initial == null) {
            logDbg("server audio check slow/failed — device voice")
            return false
        }
        if (!initial.enabled) return false
        if (!initial.ready) return tryStartCloudStream(id, wait)
        val meta = initial

        val fmt = if (meta.format == "opus") "opus" else "wav"
        val file = serverAudioFile(id, fmt)
        if (file.length() < 44) {
            logDbg("downloading server audio ($fmt) for $id")
            // The WiFi lock is held ONLY for the transfer: once the file is on
            // disk, playback is entirely local and needs no radio at all.
            acquireWifiLock()
            val ok = try {
                app.apiClient.downloadAudio(id, fmt, file)
            } finally {
                releaseWifiLock()
            }
            if (!ok) { logDbg("server audio download failed"); return false }
        }
        if (id != articleId || !isPlaying) return false // superseded while downloading
        serverOffsetsMs = meta.offsetsMs
        serverFormat = fmt
        serverMode = true
        logDbg("server voice ($fmt): ${serverOffsetsMs.size} paragraphs vs ${speakableBlocks.size} blocks, ${file.length()} bytes")
        startServerStream(msForBlock(currentIndex))
        return true
    }

    /** Fetch the segment list and start streaming the article. */
    private suspend fun tryStartCloudStream(id: String, wait: Boolean): Boolean {
        val list = kotlinx.coroutines.withTimeoutOrNull(if (wait) 20_000L else 8000L) {
            app.apiClient.audioSegments(id)
        } ?: run { logDbg("server voice can't be streamed — device voice"); return false }
        if (id != articleId || !isPlaying) return false
        cloudVersion = list.version
        cloudSegParas = list.segments
        cloudParagraphs = list.paragraphs
        cloudResumePara = -1
        serverOffsetsMs = IntArray(0)
        serverMode = true
        cloudStream = true
        logDbg("server voice (stream): ${list.segments.size} segments, ${list.paragraphs} paragraphs vs ${speakableBlocks.size} blocks")
        startCloudStream(currentIndex, 0, -1)
        return true
    }

    /** Drop streaming and carry on with the device voice from where we are. */
    private fun cloudFallback(why: String) {
        logDbg("server voice stream: $why — device voice")
        cloudStream = false
        serverMode = false
        releasePlayer()
        speakCurrent()
    }

    /**
     * Stream from app block [blockIdx], [fromMs] into it. [para] is the server
     * paragraph to start in when known (a pause records it); otherwise the
     * block's. Segments are fetched a few ahead on background threads, each
     * decoded whole (a few seconds of audio) and written to one AudioTrack;
     * [cloudMarks] keep the highlight on what is actually audible.
     */
    private fun startCloudStream(blockIdx: Int, fromMs: Int, para: Int) {
        if (warmOutputFirst(fromMs) { startCloudStream(blockIdx, fromMs, para) }) return
        releasePlayer()
        val id = articleId ?: return
        val segParas = cloudSegParas
        val version = cloudVersion
        val p0 = if (para >= 0 && blockForServerParagraph(para) == blockIdx) para else serverParagraphForBlock(blockIdx)
        cloudResumePara = -1
        val startSeg = segParas.indexOfFirst { it >= p0 }
        if (startSeg < 0) { handleArticleComplete(); return }
        audioStarted = false
        trackStartMs = 0
        synchronized(cloudMarks) { cloudMarks.clear() }
        deleteCloudSegFiles() // whatever an earlier stream left behind
        acquireWifiLock() // the radio is needed the whole way through; released on pause/stop
        logDbg("stream (server) from block=$blockIdx para=$p0 seg=$startSeg/${segParas.size} +${fromMs}ms")
        publishState(); updatePlaybackState(); updateNotification()
        val speed = serverRate()
        val myGen = ++playThreadGen
        playThread = Thread {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(CLOUD_FETCH_THREADS)
            val fetches = HashMap<Int, java.util.concurrent.Future<Boolean>>()
            fun fetch(k: Int) = fetches.getOrPut(k) {
                pool.submit<Boolean> { app.apiClient.downloadAudioSegment(id, version, k, cloudSegFile(myGen, k)) }
            }
            var track: android.media.AudioTrack? = null
            try {
                var skipFrames = -1L         // still to skip in the starting paragraph (-1: not yet known)
                var writtenFrames = 0L
                var sampleRate = 0
                var frameBytes = 2
                var curPara = -1
                var paraFrames = 0L          // frames into curPara where the next write lands
                var lastBlock = -1
                var k = startSeg
                while (k < segParas.size && myGen == playThreadGen) {
                    for (j in k until minOf(segParas.size, k + CLOUD_FETCH_AHEAD)) fetch(j)
                    // Wait for it, but notice a pause/skip meanwhile (the download
                    // can take a while; this thread must not outlive its stream).
                    var ok: Boolean? = null
                    val f = fetch(k)
                    while (ok == null && myGen == playThreadGen) {
                        ok = try {
                            f.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (_: java.util.concurrent.TimeoutException) {
                            null
                        } catch (_: Exception) {
                            false
                        }
                    }
                    fetches.remove(k)
                    if (myGen != playThreadGen) break
                    if (ok != true) {
                        mainHandler.post { if (myGen == playThreadGen && isPlaying && cloudStream) cloudFallback("segment $k failed") }
                        return@Thread
                    }
                    if (segParas[k] != curPara) {
                        if (curPara >= 0) skipFrames = 0 // the skip only applies to the starting paragraph
                        curPara = segParas[k]
                        paraFrames = 0
                    }
                    val segPara = curPara
                    val block = blockForServerParagraph(segPara)
                    var marked = false
                    // Decoded straight into the track as it comes: the first
                    // sound needs one Opus frame, not the whole segment.
                    val done = decodeOpusStream(cloudSegFile(myGen, k)) { chunk, sr, ch ->
                        if (myGen != playThreadGen) return@decodeOpusStream false
                        var t = track
                        if (t == null) {
                            sampleRate = sr
                            frameBytes = ch * 2
                            val channelMask = if (ch >= 2) android.media.AudioFormat.CHANNEL_OUT_STEREO
                                else android.media.AudioFormat.CHANNEL_OUT_MONO
                            t = android.media.AudioTrack.Builder()
                                .setAudioAttributes(playbackAudioAttributes)
                                .setAudioFormat(
                                    android.media.AudioFormat.Builder()
                                        .setSampleRate(sr)
                                        .setChannelMask(channelMask)
                                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                        .build()
                                )
                                .setBufferSizeInBytes(fileTrackBufferBytes(sr, channelMask, frameBytes, speed))
                                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                                .build()
                            track = t
                            trackSampleRate = sr
                            trackChannels = ch
                            audioTrack = t // published before play(), so a pause can release it
                            if (myGen != playThreadGen) return@decodeOpusStream false
                            t.play()
                            markTrackStarted()
                            applyTrackSpeed(t, speed) // after play(): see applyTrackSpeed
                            val sp = trackSpeed
                            mainHandler.post {
                                if (myGen == playThreadGen && isPlaying && cloudStream) {
                                    audioStarted = true
                                    logDbg("playing (server stream) sr=$sr speed=$sp")
                                    publishState(); updatePlaybackState(); updateNotification()
                                }
                            }
                        }
                        if (skipFrames < 0) skipFrames = fromMs.toLong() * sampleRate / 1000
                        val chunkFrames = chunk.size / frameBytes
                        var off = 0
                        if (skipFrames > 0) {
                            val sk = minOf(skipFrames, chunkFrames.toLong())
                            skipFrames -= sk
                            paraFrames += sk
                            off = (sk * frameBytes).toInt()
                        }
                        if (off < chunk.size && !marked) {
                            marked = true
                            synchronized(cloudMarks) {
                                cloudMarks.add(CloudMark(
                                    (writtenFrames * 1000 / sampleRate).toInt(), block, segPara,
                                    (paraFrames * 1000 / sampleRate).toInt()
                                ))
                            }
                        }
                        while (off < chunk.size && myGen == playThreadGen) {
                            val w = t.write(chunk, off, chunk.size - off)
                            if (w <= 0) return@decodeOpusStream false
                            off += w
                            writtenFrames += w / frameBytes
                            paraFrames += w / frameBytes
                        }
                        // highlight whatever is actually audible
                        val pos = trackPositionMs()
                        val m = synchronized(cloudMarks) { cloudMarks.lastOrNull { it.startMs <= pos } }
                        if (m != null && m.block != lastBlock) {
                            lastBlock = m.block
                            mainHandler.post {
                                if (myGen == playThreadGen && isPlaying && cloudStream) {
                                    currentIndex = m.block
                                    markParagraphStart()
                                    articleId?.let { app.repository.saveTtsPositionLocal(it, m.block) }
                                    publishState(); updateNotification()
                                }
                            }
                        }
                        myGen == playThreadGen
                    }
                    cloudSegFile(myGen, k).delete()
                    if (myGen != playThreadGen) break
                    if (!done) {
                        mainHandler.post { if (myGen == playThreadGen && isPlaying && cloudStream) cloudFallback("segment $k undecodable") }
                        return@Thread
                    }
                    k++
                }
                // the last segment is written: let it play out, then finish
                val t = track
                if (t != null && myGen == playThreadGen && k >= segParas.size) {
                    val framesToDrain = headFramesToDrain(writtenFrames)
                    val deadline = System.currentTimeMillis() + (framesToDrain * 1000L / trackSampleRate) + 2000
                    while (myGen == playThreadGen &&
                        (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < framesToDrain &&
                        System.currentTimeMillis() < deadline
                    ) {
                        val pos = trackPositionMs()
                        val m = synchronized(cloudMarks) { cloudMarks.lastOrNull { it.startMs <= pos } }
                        if (m != null && m.block != lastBlock) {
                            lastBlock = m.block
                            mainHandler.post {
                                if (myGen == playThreadGen && isPlaying && cloudStream) {
                                    currentIndex = m.block
                                    markParagraphStart()
                                    articleId?.let { app.repository.saveTtsPositionLocal(it, m.block) }
                                    publishState(); updateNotification()
                                }
                            }
                        }
                        Thread.sleep(40)
                    }
                    if (myGen == playThreadGen) mainHandler.post {
                        if (myGen == playThreadGen && isPlaying && cloudStream) {
                            logDbg("server stream complete ($writtenFrames frames)")
                            handleArticleComplete()
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (myGen == playThreadGen && isPlaying && cloudStream) cloudFallback("error ${e.message}")
                }
            } finally {
                pool.shutdownNow()
                for (j in fetches.keys) cloudSegFile(myGen, j).delete()
                // As in the opus path: a track a pause didn't get to release goes here.
                if (audioTrack !== track) runCatching { track?.pause(); track?.flush(); track?.release() }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    /**
     * Decode a small Ogg Opus file (one streamed segment), handing each piece
     * of 16-bit PCM to [onPcm] (bytes, sample rate, channels) as it comes out;
     * [onPcm] returns false to stop. True when the whole file was decoded.
     */
    private fun decodeOpusStream(file: java.io.File, onPcm: (ByteArray, Int, Int) -> Boolean): Boolean {
        var extractor: android.media.MediaExtractor? = null
        var codec: android.media.MediaCodec? = null
        return try {
            val ex = android.media.MediaExtractor().apply { setDataSource(file.absolutePath) }
            extractor = ex
            val trackIdx = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            val format = ex.getTrackFormat(trackIdx)
            ex.selectTrack(trackIdx)
            var sampleRate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            val c = android.media.MediaCodec.createDecoderByType(format.getString(android.media.MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            val info = android.media.MediaCodec.BufferInfo()
            var inEos = false
            while (true) {
                // Keep the decoder fed without sitting on either side: an
                // input wait only when there's nothing to drain.
                if (!inEos) {
                    val inIdx = c.dequeueInputBuffer(2_000)
                    if (inIdx >= 0) {
                        val sz = ex.readSampleData(c.getInputBuffer(inIdx)!!, 0)
                        if (sz < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, if (inEos) 10_000 else 2_000)
                if (outIdx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // What the decoder actually puts out (Opus decodes at 48 kHz).
                    val of = c.outputFormat
                    sampleRate = of.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                    channels = of.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                } else if (outIdx >= 0) {
                    var keepGoing = true
                    if (info.size > 0) {
                        val buf = c.getOutputBuffer(outIdx)!!
                        val chunk = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(chunk)
                        keepGoing = onPcm(chunk, sampleRate, channels)
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (!keepGoing) return false
                    if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } catch (e: Exception) {
            logDbg("segment decode failed: ${e.message}")
            false
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            runCatching { extractor?.release() }
        }
    }

    /** Play the downloaded server audio, decoding Opus when needed. */
    private fun startServerStream(fromMs: Int) {
        if (podcastFile != null || serverFormat == "opus") startServerStreamOpus(fromMs) else startServerStreamWav(fromMs)
    }

    /** Speed for the whole-file player: the podcast setting for an episode,
     *  the server voice's otherwise. */
    private fun fileSpeed(): Float =
        if (podcastFile != null) app.settings.podcastSpeed else serverRate()

    /**
     * Buffer for a whole-file track that will run at [speed]. AudioTrack only
     * accepts a speed above 1× if the buffer holds the output's latency's worth
     * of audio AT that speed, and refuses it outright otherwise — which is why
     * episodes played at 1× whatever the setting said. A flat 64 KB was 1.4 s of
     * the mono 24 kHz server voice but only 0.37 s of a stereo 44.1 kHz episode,
     * short of what 2× needs on a Bluetooth output's long latency. So: a second
     * of playback at the speed, never less than the old floor.
     */
    private fun fileTrackBufferBytes(sampleRate: Int, channelMask: Int, frameBytes: Int, speed: Float): Int {
        val s = speed.coerceIn(1f, 4f)
        val minBuf = android.media.AudioTrack.getMinBufferSize(
            sampleRate, channelMask, android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        return maxOf(64 * 1024, (minBuf * s * 2).toInt(), (sampleRate.toLong() * frameBytes * s).toInt())
    }

    /** Stream the whole-article server WAV via AudioTrack from [fromMs], updating
     *  the current paragraph from playback time as it goes. */
    private fun startServerStreamWav(fromMs: Int) {
        if (warmOutputFirst(fromMs) { startServerStreamWav(fromMs) }) return
        releasePlayer()
        val file = serverAudioFile(articleId ?: return, "wav")
        val wav = parseWav(file) ?: run {
            logDbg("server WAV parse failed — device voice")
            serverMode = false; speakCurrent(); return
        }
        try {
            val channelMask = if (wav.channels >= 2) android.media.AudioFormat.CHANNEL_OUT_STEREO
                else android.media.AudioFormat.CHANNEL_OUT_MONO
            val minBuf = fileTrackBufferBytes(wav.sampleRate, channelMask, wav.channels * 2, serverRate())
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(playbackAudioAttributes)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setSampleRate(wav.sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            trackSampleRate = wav.sampleRate
            trackChannels = wav.channels
            trackStartMs = fromMs
            audioStarted = true
            cancelAudioWatchdog()
            track.play()
            markTrackStarted()
            applyTrackSpeed(track, serverRate()) // after play(): see applyTrackSpeed
            logDbg("playing (server) from=${fromMs}ms speed=$trackSpeed")
            publishState(); updatePlaybackState(); updateNotification()

            val frameBytes = wav.channels * 2
            val startByte = wav.dataOffset + (fromMs.toLong() * wav.sampleRate / 1000 * frameBytes)
                .coerceIn(0L, wav.dataLen)
            val myGen = ++playThreadGen
            playThread = Thread {
                try {
                    var bytesWritten = 0L
                    var lastBlock = -1
                    java.io.RandomAccessFile(file, "r").use { raf ->
                        raf.seek(startByte)
                        val buf = ByteArray(16 * 1024)
                        var remaining = wav.dataOffset + wav.dataLen - startByte
                        while (myGen == playThreadGen && remaining > 0) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = raf.read(buf, 0, toRead)
                            if (n <= 0) break
                            var off = 0
                            while (off < n && myGen == playThreadGen) {
                                val w = track.write(buf, off, n - off)
                                if (w <= 0) { off = -1; break }
                                off += w
                                bytesWritten += w
                            }
                            if (off < 0) break
                            remaining -= n
                            // advance the highlighted paragraph as playback moves
                            val blk = blockForMs(trackPositionMs())
                            if (blk != lastBlock) {
                                lastBlock = blk
                                mainHandler.post {
                                    if (myGen == playThreadGen && isPlaying && serverMode) {
                                        currentIndex = blk
                                        articleId?.let { app.repository.saveTtsPositionLocal(it, blk) }
                                        publishState(); updateNotification()
                                    }
                                }
                            }
                        }
                    }
                    val framesToDrain = headFramesToDrain(bytesWritten / frameBytes)
                    val deadline = System.currentTimeMillis() +
                        (framesToDrain * 1000L / trackSampleRate) + 2000
                    while (myGen == playThreadGen &&
                        (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < framesToDrain &&
                        System.currentTimeMillis() < deadline
                    ) Thread.sleep(40)
                    if (myGen == playThreadGen) mainHandler.post {
                        if (myGen == playThreadGen && isPlaying && serverMode) {
                            logDbg("server complete (${bytesWritten}B)")
                            handleArticleComplete()
                        }
                    }
                } catch (e: Exception) {
                    mainHandler.post {
                        if (myGen == playThreadGen) { logDbg("server stream ERROR: ${e.message}"); if (isPlaying) handleStop() }
                    }
                }
            }.also { it.isDaemon = true; it.start() }
        } catch (e: Exception) {
            logDbg("server AudioTrack INIT ERROR: ${e.message}")
            serverMode = false; speakCurrent()
        }
    }

    /** Decode the whole-article Opus (Ogg) with MediaCodec and play the PCM
     *  through our AudioTrack — same in-process playback as the WAV path, just
     *  with a decode step. Seeks by time; tracks the paragraph from playback. */
    private fun startServerStreamOpus(fromMs: Int) {
        if (warmOutputFirst(fromMs) { startServerStreamOpus(fromMs) }) return
        releasePlayer()
        val file = podcastFile ?: serverAudioFile(articleId ?: return, "opus")
        if (file.length() < 4) {
            logDbg("${if (podcastFile != null) "episode" else "opus"} file missing — device voice")
            serverMode = false; podcastFile = null; speakCurrent(); return
        }
        trackStartMs = fromMs
        audioStarted = false
        // An MP3 episode starts at a frame boundary from its index rather than
        // through seekTo, whose landing spot it can't be trusted to report.
        val startAt = if (fromMs > 0 && podcastFile != null) podcastIndex?.frameAt(fromMs) else null
        val myGen = ++playThreadGen
        playThread = Thread {
            var extractor: android.media.MediaExtractor? = null
            var codec: android.media.MediaCodec? = null
            var track: android.media.AudioTrack? = null
            var fis: java.io.FileInputStream? = null
            try {
                fis = java.io.FileInputStream(file)
                var exact = false
                if (startAt != null) {
                    extractor = runCatching {
                        android.media.MediaExtractor().apply {
                            setDataSource(fis!!.fd, startAt.first, file.length() - startAt.first)
                        }
                    }.onFailure { logDbg("frame-exact start failed (${it.message}) — seeking instead") }
                        .getOrNull()
                    exact = extractor != null
                }
                if (extractor == null) {
                    extractor = android.media.MediaExtractor().apply { setDataSource(fis!!.fd) }
                }
                var trackIdx = -1
                var format: android.media.MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if (f.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                        trackIdx = i; format = f; break
                    }
                }
                if (trackIdx < 0 || format == null) throw IllegalStateException("no audio track in opus")
                extractor.selectTrack(trackIdx)
                if (exact) {
                    trackStartMs = startAt!!.second
                } else if (fromMs > 0) {
                    extractor.seekTo(fromMs * 1000L, android.media.MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    // Count from where the seek actually landed (the sync point
                    // before fromMs), so the highlight doesn't run ahead of the audio.
                    val landed = extractor.sampleTime
                    if (landed >= 0) trackStartMs = (landed / 1000L).toInt()
                }
                val mime = format.getString(android.media.MediaFormat.KEY_MIME)!!
                val sampleRate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                val channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                codec = android.media.MediaCodec.createDecoderByType(mime).apply { configure(format, null, null, 0); start() }
                val channelMask = if (channels >= 2) android.media.AudioFormat.CHANNEL_OUT_STEREO
                    else android.media.AudioFormat.CHANNEL_OUT_MONO
                val minBuf = fileTrackBufferBytes(sampleRate, channelMask, channels * 2, fileSpeed())
                track = android.media.AudioTrack.Builder()
                    .setAudioAttributes(playbackAudioAttributes)
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                    .build()
                trackSampleRate = sampleRate
                trackChannels = channels
                val frameBytes = channels * 2
                // Publish the track BEFORE playing, so a pause arriving during
                // opus startup can find and release it (audioTrack is @Volatile).
                // The WAV path already does this synchronously; opus must too.
                audioTrack = track
                track.play()
                markTrackStarted()
                applyTrackSpeed(track, fileSpeed()) // after play(): see applyTrackSpeed
                val speed = trackSpeed
                mainHandler.post {
                    if (myGen == playThreadGen && isPlaying && serverMode) {
                        audioStarted = true
                        cancelAudioWatchdog()
                        logDbg("playing (server opus) sr=$sampleRate ch=$channels from=${fromMs}ms speed=$speed")
                        publishState(); updatePlaybackState(); updateNotification()
                    }
                }
                val info = android.media.MediaCodec.BufferInfo()
                var sawInputEOS = false
                var sawOutputEOS = false
                var bytesWritten = 0L
                var lastBlock = -1
                var adPosted = false
                while (myGen == playThreadGen && !sawOutputEOS) {
                    if (!sawInputEOS) {
                        val inIdx = codec.dequeueInputBuffer(10000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sz = extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10000)
                    if (outIdx >= 0) {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(chunk)
                            outBuf.clear()
                            var off = 0
                            while (off < chunk.size && myGen == playThreadGen) {
                                val w = track.write(chunk, off, chunk.size - off)
                                if (w <= 0) { off = -1; break }
                                off += w; bytesWritten += w
                            }
                            if (off < 0) break
                            // Track the ACTUAL playback head (trackPositionMs), not the
                            // decoder's presentation time — the decoder writes ~0.5-1s
                            // ahead of playback, which made the highlight skip ahead early.
                            val pos = trackPositionMs()
                            val ad = if (adPosted) null else adAt(pos)
                            if (ad != null) {
                                // Once per stream: the jump restarts it, ending this thread.
                                adPosted = true
                                mainHandler.post { if (myGen == playThreadGen && isPlaying) skipAd(ad) }
                            }
                            val blk = blockForMs(pos)
                            if (blk != lastBlock) {
                                lastBlock = blk
                                mainHandler.post {
                                    if (myGen == playThreadGen && isPlaying && serverMode) {
                                        currentIndex = blk
                                        articleId?.let { app.repository.saveTtsPositionLocal(it, blk) }
                                        publishState(); updateNotification()
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEOS = true
                    }
                }
                // let the buffered PCM finish playing
                val framesToDrain = headFramesToDrain(bytesWritten / frameBytes)
                val deadline = System.currentTimeMillis() + (framesToDrain * 1000L / trackSampleRate) + 2000
                while (myGen == playThreadGen &&
                    (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < framesToDrain &&
                    System.currentTimeMillis() < deadline
                ) Thread.sleep(40)
                if (myGen == playThreadGen && sawOutputEOS) mainHandler.post {
                    if (myGen == playThreadGen && isPlaying && serverMode) {
                        logDbg("server opus complete (${bytesWritten}B)")
                        handleArticleComplete()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (myGen == playThreadGen) {
                        logDbg("${if (podcastFile != null) "episode" else "server opus"} ERROR: ${e.message} — device voice")
                        if (isPlaying && serverMode) { serverMode = false; podcastFile = null; releasePlayer(); speakCurrent() }
                    }
                }
            } finally {
                runCatching { codec?.stop() }; runCatching { codec?.release() }
                runCatching { extractor?.release() }
                runCatching { fis?.close() }
                // Normally releasePlayer() owns audioTrack. But if a pause raced
                // startup and released a different (or null) reference, this
                // track is orphaned — release it here so it can't keep playing.
                if (audioTrack !== track) runCatching { track?.pause(); track?.flush(); track?.release() }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    // Fallback: engine can't produce a playable file → use speak(). Audio still
    // works; headset buttons may not route (the engine owns the audio then).
    private fun beginSpeakFallback(why: String) {
        logDbg("SPEAK FALLBACK ($why) — headset buttons may not route now")
        usingSpeakFallback = true
        fallbackRun++
        releasePlayer()
        if (!fallbackToasted) {
            fallbackToasted = true
            Toast.makeText(this, "This voice streams through the system; headset controls may be limited", Toast.LENGTH_LONG).show()
        }
        speakFallback(currentIndex)
    }

    private fun speakFallback(idx: Int) {
        val engine = tts ?: return
        val text = synthTextFor(idx) ?: run { advanceAndSpeak(); return }
        currentIndex = idx
        audioStarted = false
        playToken++
        engine.setSpeechRate(deviceRate())
        // Same input-length limit applies to speak(); split long blocks and queue
        // the pieces. Only the last piece carries the un-suffixed "spk-<idx>" id
        // that advances to the next paragraph.
        val chunks = chunkForSynthesis(text)
        logDbg("speak (fallback) idx=$idx pieces=${chunks.size}")
        for ((k, chunk) in chunks.withIndex()) {
            val mode = if (k == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val uttId = if (k == chunks.size - 1) "spk-$idx" else "spk-$idx-$k"
            val res = engine.speak(chunk, mode, null, uttId)
            if (res != TextToSpeech.SUCCESS) {
                logDbg("fallback speak REJECTED code=$res")
                failEngineAndRetry("The voice engine rejected the request")
                return
            }
        }
        armAudioWatchdog(playToken)
        publishState(); updatePlaybackState(); updateNotification()
    }

    // If no audio starts, fall back / skip instead of sitting silent.
    private var audioWatchdogGen = 0
    private fun cancelAudioWatchdog() { audioWatchdogGen++ }
    private fun armAudioWatchdog(token: Int) {
        val w = ++audioWatchdogGen
        mainHandler.postDelayed({
            if (w == audioWatchdogGen && isPlaying && token == playToken && !audioStarted) {
                logDbg("WATCHDOG: no audio (token=$token)")
                if (!usingSpeakFallback) beginSpeakFallback("watchdog: no audio")
                else failEngineAndRetry("The selected voice isn't responding")
            }
        }, 12_000)
    }

    private fun failEngineAndRetry(reason: String) {
        logDbg("engine fallback: $reason (was ${initializedEngine ?: "system default"})")
        cancelAudioWatchdog()
        if (initializedEngine == null) {
            Toast.makeText(this, "$reason — skipping paragraph", Toast.LENGTH_LONG).show()
            advanceAndSpeak()
            return
        }
        Toast.makeText(this, "$reason — using the system voice", Toast.LENGTH_LONG).show()
        engineBlockedThisSession = initializedEngine
        tts?.stop(); tts?.shutdown(); tts = null; ttsReady = false
        // Give the fresh engine its own chance at file playback.
        usingSpeakFallback = false
        readyFiles.clear(); synthesizing.clear(); awaitingIdx = -1
        initTts() // re-inits with the system default, then resumeSpeaking
    }

    /** Engine that failed this session; skipped until the service restarts. */
    private var engineBlockedThisSession: String? = null

    private fun speakableText(block: Block): String? = when (block) {
        // An ad break in a transcript: not read aloud, and never the paragraph
        // the highlight sits on while the episode jumps over it.
        is Block.Paragraph -> block.text.takeUnless { skipAds && block.adEndSec != null }
        is Block.Heading -> block.text
        is Block.Quote -> block.text
        is Block.ImageBlock -> null
        is Block.Caption -> null // reads as a non sequitur mid-article
    }

    /** Spoken preamble: title, author, publisher — announced before the article. */
    private fun articleIntro(): String {
        val parts = mutableListOf<String>()
        articleTitle.trim().takeIf { it.isNotBlank() }?.let { parts.add(it.trimEnd('.', ' ') + ".") }
        articleByline.trim().takeIf { it.isNotBlank() }?.let {
            parts.add(if (it.startsWith("by ", ignoreCase = true)) "$it." else "By $it.")
        }
        articleSite.trim().takeIf { it.isNotBlank() }?.let { parts.add("From $it.") }
        return parts.joinToString(" ")
    }

    /** Quotation marks carry nothing audible - a voice does not change inside a
     *  quotation - but some device engines ANNOUNCE them, so a paragraph that
     *  ends in a closing quote is read out as "...law enforcement. quote." It
     *  shows up most in quote-heavy reporting (New Yorker pieces especially).
     *  Stripped only on the way to the engine: the on-screen text keeps them.
     *
     *  Apostrophes (U+0027, U+2019) are deliberately NOT included - they carry
     *  contractions and possessives, and removing them mangles the words. */
    private val speechQuoteChars = setOf(
        '"', '\u00AB', '\u00BB', '\u201C', '\u201D', '\u201E', '\u201F', '\u2033', '\u2036'
    )

    private fun stripSpokenQuotes(text: String): String =
        text.filterNot { it in speechQuoteChars }.replace("  ", " ").trim()

    /** Titles before a name, spelled out so the engine doesn't treat the period
     *  as a sentence end (NYT writes "Mr. Obama said" constantly; Piper/espeak
     *  pauses there). Keep in sync with TITLE_WORDS in server/tts.js. */
    private val titleWords = mapOf(
        "Mr" to "Mister", "Mrs" to "Missus", "Ms" to "Miz", "Dr" to "Doctor", "Prof" to "Professor",
        "Rev" to "Reverend", "Gen" to "General", "Sen" to "Senator", "Rep" to "Representative",
        "Gov" to "Governor", "Lt" to "Lieutenant", "Sgt" to "Sergeant", "Col" to "Colonel", "Capt" to "Captain"
    )
    private val titleRegex = Regex("\\b(${titleWords.keys.joinToString("|")})\\.(?=\\s+(?:[A-Z]|and\\b|&))")
    private val middleInitialRegex = Regex("\\b([A-Z][a-z]+)\\s+([A-Z])\\.(\\s+['A-Z])")
    private val mxRegex = Regex("\\bMx\\.(?=\\s+[A-Z])")
    private val suffixRegex = Regex("\\b(Jr|Sr)\\.(?=\\s+[a-z0-9,])")

    /** Same as normalizeForTts in server/tts.js: drop the full-stop pause inside
     *  names ("John D. Rockefeller", "Mr. Obama", "King Jr. said") while leaving
     *  sentence ends and initialisms like "U.S." alone. */
    private fun normalizeForSpeech(text: String): String {
        var t = text
        repeat(3) { t = middleInitialRegex.replace(t, "$1 $2$3") }
        t = titleRegex.replace(t) { titleWords.getValue(it.groupValues[1]) }
        t = mxRegex.replace(t, "Mx")
        t = suffixRegex.replace(t, "$1")
        return t
    }

    /** Text to synthesize for [idx]; the first spoken block gets the intro prepended. */
    private fun synthTextFor(idx: Int): String? {
        val base = speakableText(blocks.getOrNull(idx) ?: return null) ?: return null
        val intro = articleIntro()
        val full = if (idx == speakableBlocks.firstOrNull() && intro.isNotBlank()) "$intro\n\n$base" else base
        return normalizeForSpeech(stripSpokenQuotes(full))
    }

    private fun nextSpeakable(from: Int): Int? {
        var i = from.coerceAtLeast(0)
        while (i < blocks.size) {
            if (speakableText(blocks[i]) != null) return i
            i++
        }
        return null
    }

    private fun prevSpeakable(from: Int): Int? {
        var i = from.coerceAtMost(blocks.size - 1)
        while (i >= 0) {
            if (speakableText(blocks[i]) != null) return i
            i--
        }
        return null
    }

    // ------------------------------------------------------------------ state

    private fun publishState() {
        stateFlow.value = TtsPlaybackState(
            articleId, currentIndex, isPlaying, isPlaying && !audioStarted, serverMode, sleepTimerEndsAt, autoAdvance,
            podcast = podcastFile != null,
            sleepMode = rateOverride > 0f
        )
    }

    private fun updatePlaybackState() {
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM or
            PlaybackStateCompat.ACTION_STOP
        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        // Estimated position drives the lock-screen progress bar; speed 1.0
        // lets the system advance it smoothly between paragraph updates.
        val builder = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(
                state, timelinePositionMs(),
                if (!isPlaying) 0f else if (podcastFile != null) trackSpeed else 1.0f
            )
        if (articleId != null) {
            builder.addCustomAction(CUSTOM_ARCHIVE_NEXT, "Archive & next", R.drawable.ic_archive_next)
            builder.addCustomAction(CUSTOM_RANDOM, "Play something random", R.drawable.ic_shuffle)
        }
        // The playing article heads the queue.
        if (articleId != null && sessionQueueIds.firstOrNull() == articleId) {
            builder.setActiveQueueItemId(0)
        }
        mediaSession?.setPlaybackState(builder.build())
        refreshSessionQueue()
    }

    private fun updateMetadata() {
        mediaSession?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, articleTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, articleSubtitle())
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, timelineDurationMs())
                .build()
        )
    }

    // ------------------------------------------------------------------ wake lock

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ReadLater::TtsWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // safety cap: 6 hours
            }
        }
        registerNoisyReceiver()
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
        releaseWifiLock()
        unregisterNoisyReceiver()
    }

    // ---- headset unplug -------------------------------------------------------
    //
    // Unplugging wired headphones (or dropping an A2DP link) reroutes audio to the
    // phone's speaker. The system broadcasts ACTION_AUDIO_BECOMING_NOISY just
    // before that happens; the expected behaviour — and what every media app does
    // — is to pause, so a private article isn't suddenly read aloud out loud.
    // Without this, playback simply continued through the speaker.
    //
    // The registration is scoped to playback via the wake-lock acquire/release
    // pair, and it MUST be a runtime receiver — a manifest-declared one is ignored
    // for this action.
    private var noisyReceiver: BroadcastReceiver? = null

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                    logDbg("audio becoming noisy (headset unplugged) → pause")
                    handlePause()
                    watchForHeadsetReturn()
                }
            }
        }
        registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyReceiver = receiver
    }

    private fun unregisterNoisyReceiver() {
        noisyReceiver?.let { runCatching { unregisterReceiver(it) } }
        noisyReceiver = null
    }

    // ---- brief headset dropouts ----------------------------------------------
    //
    // Bluetooth links blip: the headset vanishes for a second, NOISY fires, and
    // we pause — even though the earbuds are back almost at once. So after a
    // noisy pause, watch for a headset output to reappear and, if it does within
    // NOISY_RECONNECT_WINDOW_MS, carry on. A longer absence stays paused.
    private var reconnectCallback: android.media.AudioDeviceCallback? = null
    private val reconnectTimeout = Runnable {
        logDbg("headset not back within ${NOISY_RECONNECT_WINDOW_MS / 1000}s — staying paused")
        stopWatchingForHeadset()
    }

    private fun isHeadset(d: android.media.AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> true
        else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    private fun watchForHeadsetReturn() {
        stopWatchingForHeadset()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cb = object : android.media.AudioDeviceCallback() {
            // Registering replays every device already connected — including,
            // possibly, the headset that is mid-disconnect. Skip that first call.
            private var sawInitial = false
            override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
                if (!sawInitial) { sawInitial = true; return }
                val back = added.firstOrNull(::isHeadset) ?: return
                logDbg("headset back (type=${back.type}) → resume")
                stopWatchingForHeadset()
                if (!isPlaying && articleId != null) handleResume()
            }
        }
        am.registerAudioDeviceCallback(cb, mainHandler)
        reconnectCallback = cb
        mainHandler.postDelayed(reconnectTimeout, NOISY_RECONNECT_WINDOW_MS)
    }

    private fun stopWatchingForHeadset() {
        mainHandler.removeCallbacks(reconnectTimeout)
        reconnectCallback?.let {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            runCatching { am.unregisterAudioDeviceCallback(it) }
        }
        reconnectCallback = null
    }

    private val idleStopRunnable = Runnable {
        if (!isPlaying && articleId != null) {
            logDbg("paused ${PAUSED_IDLE_STOP_MS / 60_000} min → stopping")
            handleStop(forget = false)
        }
    }

    /** Anything that starts, resumes, or ends playback voids the paused-state timers. */
    private fun cancelPausedTimers() {
        mainHandler.removeCallbacks(idleStopRunnable)
        stopWatchingForHeadset()
    }

    /**
     * Hold WiFi up for a server-audio download so it can't stall with the screen
     * off. Scoped to the transfer ONLY — see releaseWifiLock.
     *
     * This used to be acquired alongside the wake lock and held for the entire
     * listening session, which was a serious battery drain: WIFI_MODE_FULL_HIGH_PERF
     * disables WiFi power-save, so the radio stayed at full power for hours while
     * we played a file that was already on disk. Playback is local; only the
     * download needs the network.
     */
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ReadLater::TtsWifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWifiLock() {
        if (wifiLock?.isHeld == true) wifiLock?.release()
        wifiLock = null
    }

    // ------------------------------------------------------------------ notification

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Read aloud", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Also claim the microphone, for the triple-tap voice commands:
            // from Android 14 a service may only listen in the background if it
            // took microphone access while the app was on screen. Started from
            // the background (a headset resuming a stopped service) that is
            // refused, so fall back to playback alone — triple-tap then does
            // what it did before voice commands.
            val wantMic = app.settings.voiceCommands &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (wantMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                    micForeground = true
                    return
                } catch (e: Exception) {
                    logDbg("foreground with microphone refused: ${e.javaClass.simpleName}")
                }
            }
            micForeground = false
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun servicePendingIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, TtsService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPause = if (isPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause, "Pause", servicePendingIntent(ACTION_PAUSE)
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play, "Play", servicePendingIntent(ACTION_RESUME)
            )
        }
        val pct = timelineDurationMs().let { if (it > 0) (timelinePositionMs() * 100 / it).toInt() else 0 }
        val progressText = when {
            isPlaying && !audioStarted -> "Preparing voice…"
            blocks.isNotEmpty() -> articleSubtitle().ifBlank { "$pct%" }.let { if (it == "$pct%") it else "$pct% · $it" }
            else -> articleSubtitle().ifBlank { "Reading aloud" }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(articleTitle.ifBlank { getString(com.readlater.app.R.string.app_name) })
            .setContentText(progressText)
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            // Pinned while paused too: a swipe (or the lock screen tidying up)
            // used to lose the player after every pause. Stop dismisses it, and
            // idleStopRunnable clears it after an hour paused.
            .setOngoing(true)
            .addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_previous, "Previous", servicePendingIntent(ACTION_PREV)
                )
            )
            .addAction(playPause)
            .addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_next, "Next", servicePendingIntent(ACTION_NEXT)
                )
            )
            .addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_menu_close_clear_cancel, "Stop", servicePendingIntent(ACTION_STOP)
                )
            )
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    // Show play/pause, next, and STOP in the collapsed view so
                    // the article can always be dismissed without expanding.
                    .setShowActionsInCompactView(1, 2, 3)
            )
            .build()
    }
}
