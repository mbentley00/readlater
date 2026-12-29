package com.readlater.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Simple SharedPreferences wrapper for app configuration.
 */
class Settings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("readlater_settings", Context.MODE_PRIVATE)

    /** Where this app's newest build downloads from: Earmark's /app.apk, or a
     *  named APK such as Hark's /apk/podcasts. */
    fun apkDownloadUrl(): String {
        val base = serverUrl.ifBlank { "https://readlater-mbent.fly.dev" }
        val name = com.readlater.app.BuildConfig.APK_NAME
        return if (name.isEmpty()) "$base/app.apk" else "$base/apk/$name"
    }

    /** Base URL of the companion server, stored without a trailing slash. */
    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()
        }

    /** Bearer token sent with every API request. */
    var token: String
        get() = prefs.getString(KEY_TOKEN, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_TOKEN, value.trim()).apply()
        }

    /** Device (on-device engine) speech rate (0.5x .. 2.0x). */
    var ttsSpeechRate: Float
        get() = prefs.getFloat(KEY_TTS_RATE, 1.0f)
        set(value) {
            prefs.edit().putFloat(KEY_TTS_RATE, value.coerceIn(0.5f, 2.0f)).apply()
        }

    /** Server (Kokoro) voice speech rate, tracked separately from the device
     *  voice since the two engines sound best at different speeds. */
    var serverSpeechRate: Float
        get() = prefs.getFloat(KEY_SERVER_RATE, 1.0f)
        set(value) {
            prefs.edit().putFloat(KEY_SERVER_RATE, value.coerceIn(0.5f, 2.0f)).apply()
        }

    /** Playback speed for episodes shared into the app and played as audio.
     *  Separate from the voices: a recorded speaker is already at a natural
     *  pace, so this defaults to 2x. */
    var podcastSpeed: Float
        get() = prefs.getFloat(KEY_PODCAST_SPEED, 2.0f)
        set(value) {
            prefs.edit().putFloat(KEY_PODCAST_SPEED, value.coerceIn(0.5f, 3.0f)).apply()
        }

    /** Jump over the ad breaks the server marked in an episode's transcript,
     *  and leave them out when a voice reads the transcript instead. */
    var skipPodcastAds: Boolean
        get() = prefs.getBoolean(KEY_SKIP_PODCAST_ADS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SKIP_PODCAST_ADS, value).apply()
        }

    /** List podcast episodes under their own Podcasts tab instead of in the
     *  Inbox. Archive, search and saved views still show everything. */
    var podcastsTab: Boolean
        get() = prefs.getBoolean(KEY_PODCASTS_TAB, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PODCASTS_TAB, value).apply()
        }

    /** Headset triple-tap listens for a spoken command ("highlight", "next
     *  article", "go back", "go forward") instead of archiving and skipping. */
    var voiceCommands: Boolean
        get() = prefs.getBoolean(KEY_VOICE_COMMANDS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VOICE_COMMANDS, value).apply()
        }

    /** The microphone permission has been asked for once at launch. */
    var askedMicPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_MIC, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ASKED_MIC, value).apply()
        }

    /** Article list sort order (name of a SortMode enum value). */
    var listSort: String
        get() = prefs.getString(KEY_LIST_SORT, "NEWEST").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LIST_SORT, value).apply()
        }

    /** TTS engine package; "" = auto (prefer the sherpa neural engine when installed). */
    var ttsEngine: String
        get() = prefs.getString(KEY_TTS_ENGINE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_TTS_ENGINE, value).apply()
        }

    /** Use server-synthesized (Kokoro) audio when available, instead of the
     *  on-device engine. Falls back to on-device when audio isn't ready. */
    var useServerVoice: Boolean
        get() = prefs.getBoolean(KEY_SERVER_VOICE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SERVER_VOICE, value).apply()
        }

    /** When server voice is on but audio isn't ready, wait for the server to
     *  finish generating instead of falling back to the device voice. */
    var waitForServerVoice: Boolean
        get() = prefs.getBoolean(KEY_WAIT_SERVER_VOICE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAIT_SERVER_VOICE, value).apply()
        }

    /** TTS voice name within the engine; "" = auto (highest quality). */
    var ttsVoice: String
        get() = prefs.getString(KEY_TTS_VOICE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_TTS_VOICE, value).apply()
        }

    /** Cached saved-view definitions (JSON) so the chips render instantly on
     *  open while a fresh copy is fetched from the server in the background. */
    var cachedViewsJson: String
        get() = prefs.getString(KEY_CACHED_VIEWS, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CACHED_VIEWS, value).apply() }

    /** Last GET /api/podcasts reply (JSON): the Podcasts tab's shows and
     *  waiting episodes, shown at once (and offline) while it refreshes. */
    /** Episodes processed from the Podcasts tab whose audio is still to come
     *  down to the phone: downloaded as soon as each one syncs. */
    var autoDownloadIds: Set<String>
        get() = prefs.getStringSet(KEY_AUTO_DOWNLOAD, emptySet()).orEmpty().toSet()
        set(value) { prefs.edit().putStringSet(KEY_AUTO_DOWNLOAD, value).apply() }

    /** Finished episodes the Wi-Fi auto-download has already dealt with
     *  (downloaded, or on the phone some other way), so audio you delete
     *  doesn't come back. Unset (null) until the first pass, which takes
     *  everything already finished as dealt with rather than downloading
     *  the whole back list at once. */
    var autoDownloadSeen: Set<String>?
        get() = if (prefs.contains(KEY_AUTO_DOWNLOAD_SEEN))
            prefs.getStringSet(KEY_AUTO_DOWNLOAD_SEEN, emptySet()).orEmpty().toSet() else null
        set(value) { prefs.edit().putStringSet(KEY_AUTO_DOWNLOAD_SEEN, value ?: emptySet()).apply() }

    var cachedPodcastsJson: String
        get() = prefs.getString(KEY_CACHED_PODCASTS, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CACHED_PODCASTS, value).apply() }

    /** Last GET /api/books reply, re-encoded (see BookJson): lists group a
     *  book's chapters from this, offline too. */
    var cachedBooksJson: String
        get() = prefs.getString(KEY_CACHED_BOOKS, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CACHED_BOOKS, value).apply() }

    /** updatedAt watermark of the last successful sync (for delta pulls). */
    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC, value).apply()
        }

    /** The book the last photographed highlight went into ("" = none), so a
     *  run of photos from one book doesn't need it picked every time. */
    var lastPhotoBookId: String
        get() = prefs.getString(KEY_LAST_PHOTO_BOOK, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_PHOTO_BOOK, value).apply()
        }

    /** That book's title and author, so the photo screen can show it at once,
     *  before the book list loads (and for a book not made yet). */
    var lastPhotoBookTitle: String
        get() = prefs.getString(KEY_LAST_PHOTO_TITLE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_PHOTO_TITLE, value).apply()
        }
    var lastPhotoBookAuthor: String
        get() = prefs.getString(KEY_LAST_PHOTO_AUTHOR, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_PHOTO_AUTHOR, value).apply()
        }

    /** Article open when the app was last killed; "" = none. Used to resume on cold start. */
    var lastArticleId: String
        get() = prefs.getString(KEY_LAST_ARTICLE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_ARTICLE, value).apply()
        }

    /**
     * Article the player had loaded when it last went away; "" = none. Lets a
     * headset / lock-screen Play pick it back up after Android has closed the
     * paused player. Cleared by a deliberate Stop or the article finishing.
     */
    var resumeArticleId: String
        get() = prefs.getString(KEY_RESUME_ARTICLE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_RESUME_ARTICLE, value).apply()
        }

    /** A full sync has run since the app began taking archive dates from the server. */
    var archiveDatesPulled: Boolean
        get() = prefs.getBoolean("archive_dates_pulled", false)
        set(value) {
            prefs.edit().putBoolean("archive_dates_pulled", value).apply()
        }

    /** Where sleep mode picks from: mix | archive | inbox | historylink | cambridge. */
    var sleepSource: String
        get() = prefs.getString("sleep_source", "mix").orEmpty().ifBlank { "mix" }
        set(value) {
            prefs.edit().putString("sleep_source", value).apply()
        }

    /** When an episode of each show was last played on this phone (show key →
     *  ms), for the car's "Recent shows" list. See Repository.showsByRecentListen. */
    var showListenedAt: Map<String, Long>
        get() = runCatching {
            val o = org.json.JSONObject(prefs.getString("show_listened_at", "").orEmpty().ifBlank { "{}" })
            o.keys().asSequence().associateWith { o.optLong(it) }
        }.getOrDefault(emptyMap())
        set(value) {
            val o = org.json.JSONObject()
            value.forEach { (k, v) -> o.put(k, v) }
            prefs.edit().putString("show_listened_at", o.toString()).apply()
        }

    /** Archive an article when it has been listened to the end, however the
     *  listen was started. Changed only by the reader's playlist button. */
    var archiveOnFinish: Boolean
        get() = prefs.getBoolean(KEY_ARCHIVE_ON_FINISH, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ARCHIVE_ON_FINISH, value).apply()
        }

    private companion object {
        const val KEY_RESUME_ARTICLE = "resume_article_id"
        const val KEY_ARCHIVE_ON_FINISH = "archive_on_finish"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_TOKEN = "token"
        const val KEY_TTS_RATE = "tts_speech_rate"
        const val KEY_SERVER_RATE = "server_speech_rate"
        const val KEY_PODCAST_SPEED = "podcast_speed"
        const val KEY_SKIP_PODCAST_ADS = "skip_podcast_ads"
        const val KEY_PODCASTS_TAB = "podcasts_tab"
        const val KEY_VOICE_COMMANDS = "voice_commands"
        const val KEY_ASKED_MIC = "asked_mic_permission"
        const val KEY_CACHED_VIEWS = "cached_views_json"
        const val KEY_CACHED_PODCASTS = "cached_podcasts_json"
        const val KEY_CACHED_BOOKS = "cached_books_json"
        const val KEY_AUTO_DOWNLOAD = "auto_download_ids"
        const val KEY_AUTO_DOWNLOAD_SEEN = "auto_download_seen"
        const val KEY_LIST_SORT = "list_sort"
        const val KEY_LAST_ARTICLE = "last_article_id"
        const val KEY_LAST_PHOTO_BOOK = "last_photo_book_id"
        const val KEY_LAST_PHOTO_TITLE = "last_photo_book_title"
        const val KEY_LAST_PHOTO_AUTHOR = "last_photo_book_author"
        const val KEY_TTS_ENGINE = "tts_engine"
        const val KEY_TTS_VOICE = "tts_voice"
        const val KEY_SERVER_VOICE = "server_voice"
        const val KEY_WAIT_SERVER_VOICE = "wait_server_voice"
        const val KEY_LAST_SYNC = "last_sync_at"
    }
}
