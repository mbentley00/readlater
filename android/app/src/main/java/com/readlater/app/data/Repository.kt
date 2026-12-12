package com.readlater.app.data

import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Offline-first repository. The Room database is the source of truth for the UI;
 * the server is reconciled via [syncNow] plus opportunistic background pushes.
 * The app must remain fully usable offline — network failures are swallowed for
 * opportunistic pushes and surfaced as a [Result] failure only from explicit sync.
 */
class Repository(
    private val db: AppDatabase,
    private val api: ApiClient,
    private val settings: Settings,
    private val podcasts: PodcastFiles
) {

    private val articleDao = db.articleDao()
    private val highlightDao = db.highlightDao()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        /** Consecutive failed body fetches that make [nextAfterInView] give up
         *  rather than keep trying every remaining article in the view. */
        const val MAX_BODY_FETCH_FAILURES = 3
    }

    fun articles(archived: Boolean): Flow<List<ArticleEntity>> =
        articleDao.articlesByArchived(archived)

    // ---------------------------------------------------------------- books

    private val _books = MutableStateFlow(BookJson.decode(settings.cachedBooksJson))

    /** Every book (chapters grouped in reading order), as of the last sync or edit. */
    val books: StateFlow<List<Book>> = _books

    private fun storeBooks(list: List<Book>) {
        _books.value = list
        settings.cachedBooksJson = BookJson.encode(list)
    }

    /** Put [book] in the list in place of its old copy (and out of any other
     *  book's chapters — an article is in one book at most). */
    private fun storeBook(book: Book) {
        val others = _books.value.filter { it.id != book.id }
            .map { b -> b.copy(chapters = b.chapters.filter { it !in book.chapters }) }
        storeBooks((others + book).sortedBy { it.title.lowercase() })
    }

    fun bookOf(articleId: String): Book? = _books.value.firstOrNull { articleId in it.chapters }

    fun book(id: String): Book? = _books.value.firstOrNull { it.id == id }

    /** A book's chapters as articles (no bodies), in any order. */
    fun chapterArticles(ids: List<String>): Flow<List<ArticleEntity>> = articleDao.byIdsFlow(ids)

    suspend fun refreshBooks(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { storeBooks(api.listBooks()) }
    }

    suspend fun createBook(title: String, articleId: String): Result<Book> = withContext(Dispatchers.IO) {
        runCatching { api.createBook(title, listOf(articleId)).also { storeBook(it) } }
    }

    suspend fun addToBook(bookId: String, articleId: String): Result<Book> = withContext(Dispatchers.IO) {
        runCatching { api.addBookChapter(bookId, articleId).also { storeBook(it) } }
    }

    suspend fun removeFromBook(bookId: String, articleId: String): Result<Book> = withContext(Dispatchers.IO) {
        runCatching { api.removeBookChapter(bookId, articleId).also { storeBook(it) } }
    }

    /** Move a chapter one place earlier ([delta] -1) or later (+1). */
    suspend fun moveChapter(bookId: String, articleId: String, delta: Int): Result<Book> = withContext(Dispatchers.IO) {
        runCatching {
            val cur = book(bookId) ?: error("That book is gone")
            val order = cur.chapters.toMutableList()
            val i = order.indexOf(articleId)
            val j = i + delta
            require(i >= 0 && j in order.indices) { "Can't move that chapter there" }
            order[i] = order[j]; order[j] = articleId
            api.patchBook(bookId, chapters = order).also { storeBook(it) }
        }
    }

    suspend fun renameBook(bookId: String, title: String): Result<Book> = withContext(Dispatchers.IO) {
        runCatching { api.patchBook(bookId, title = title).also { storeBook(it) } }
    }

    suspend fun deleteBook(bookId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            api.deleteBook(bookId)
            storeBooks(_books.value.filter { it.id != bookId })
        }
    }

    /** Archive (or unarchive) every chapter, offline-first like a single archive. */
    fun archiveBook(book: Book, archived: Boolean) {
        bgScope.launch {
            val now = System.currentTimeMillis()
            for (id in book.chapters) {
                val a = articleDao.getById(id) ?: continue
                if (a.archived == archived) continue
                articleDao.setArchived(id, archived, if (archived) now else null)
                pushMetadata(id)
            }
        }
    }

    fun allArticles(): Flow<List<ArticleEntity>> = articleDao.allArticlesFlow()

    /** Saves the server flagged as not having worked — their own list, and not
     *  in [articles]. Opening one in Firefox is what repairs it. */
    fun problemArticles(): Flow<List<ArticleEntity>> = articleDao.problemArticles()

    /** Whole library + per-article highlight counts, fetched once off the main
     *  thread. Used to size the view chips without putting the entire library
     *  behind the inbox list. */
    suspend fun articlesForCounting(): Pair<List<ArticleEntity>, Map<String, Int>> =
        withContext(Dispatchers.IO) {
            val all = articleDao.allArticlesOnce()
            val counts = highlightDao.countsByArticleOnce().associate { it.articleId to it.n }
            all to counts
        }

    fun highlightCounts(): Flow<List<HighlightCount>> = highlightDao.countsByArticle()

    suspend fun fetchViews(): List<RemoteView> = api.listViews().also {
        settings.cachedViewsJson = viewsToJson(it)
    }

    /** Locally cached views — shown instantly while [fetchViews] refreshes. */
    fun cachedViews(): List<RemoteView> = jsonToViews(settings.cachedViewsJson)

    suspend fun createView(name: String, view: RemoteView): RemoteView = api.createView(name, view)

    suspend fun deleteView(id: String) = api.deleteView(id)

    /**
     * Never import paragraphs containing [phrase] again. Server-side and
     * forward-looking only: articles already saved keep their text, because
     * highlights and reading positions are anchored to paragraph indices.
     * Resolves to the number of already-saved articles containing the phrase.
     */
    suspend fun addSkipRule(phrase: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching { api.addSkipRule(phrase) }
    }

    private fun viewsToJson(views: List<RemoteView>): String {
        val arr = org.json.JSONArray()
        views.forEach { v ->
            arr.put(org.json.JSONObject().apply {
                put("id", v.id); put("name", v.name); put("q", v.q); put("domain", v.domain)
                put("highlighted", v.highlighted); put("minWords", v.minWords)
                put("maxWords", v.maxWords); put("minHighlights", v.minHighlights)
                put("includeArchived", v.includeArchived)
            })
        }
        return arr.toString()
    }

    private fun jsonToViews(s: String): List<RemoteView> {
        if (s.isBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(s)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RemoteView(
                    id = o.getString("id"), name = o.optString("name"), q = o.optString("q"),
                    domain = o.optString("domain"), highlighted = o.optBoolean("highlighted"),
                    minWords = o.optInt("minWords"), maxWords = o.optInt("maxWords"),
                    minHighlights = o.optInt("minHighlights"), includeArchived = o.optBoolean("includeArchived")
                )
            }
        }.getOrDefault(emptyList())
    }

    // ---------------------------------------------------------------- podcasts

    /** The Podcasts tab's last known shows and waiting episodes, or null. */
    fun cachedPodcasts(): PodcastsData? =
        settings.cachedPodcastsJson.takeIf { it.isNotBlank() }
            ?.let { runCatching { api.parsePodcasts(it) }.getOrNull() }

    /** A show and the episodes of it that can be played now, for the car. */
    class ShowEpisodes(val key: String, val title: String, val episodes: List<ArticleEntity>)

    /** What an episode's show goes by: its feed's id, or, for one that came
     *  from no subscribed feed, its site name. Null when neither is known. */
    private fun showKeyOf(a: ArticleEntity, data: PodcastsData?, feedByTitle: Map<String, String>): String? =
        data?.episodeShow?.get(a.id)
            ?: a.siteName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { feedByTitle[it] ?: "site:$it" }

    private fun feedByTitle(data: PodcastsData?): Map<String, String> =
        data?.shows.orEmpty().associate { it.title.trim().lowercase() to it.id }

    /** Remember that an episode of [a]'s show was just played. */
    fun noteShowListened(a: ArticleEntity) {
        if (!a.isPodcast()) return
        bgScope.launch {
            val data = cachedPodcasts()
            val key = showKeyOf(a, data, feedByTitle(data)) ?: return@launch
            settings.showListenedAt = settings.showListenedAt + (key to System.currentTimeMillis())
        }
    }

    /**
     * Shows with something to play, the one listened to most recently first.
     * "Listened" is a play on this phone ([noteShowListened]); before any of
     * those, the last change to an episode you had started or archived (which
     * also covers listening done on another device). Shows never listened to
     * follow, newest episode first. Each show's episodes are newest first.
     */
    suspend fun showsByRecentListen(): List<ShowEpisodes> = withContext(Dispatchers.IO) {
        val data = cachedPodcasts()
        val byTitle = feedByTitle(data)
        val titles = data?.shows.orEmpty().associate { it.id to it.title }
        val played = settings.showListenedAt
        val listened = mutableMapOf<String, Long>()
        val inbox = mutableMapOf<String, MutableList<ArticleEntity>>()
        for (a in articleDao.allArticlesOnce()) {
            if (!a.isPodcast() || a.problem) continue
            val key = showKeyOf(a, data, byTitle) ?: continue
            if ((a.archived || a.ttsParagraph > 0) && a.updatedAt > (listened[key] ?: 0L)) listened[key] = a.updatedAt
            if (!a.archived) inbox.getOrPut(key) { mutableListOf() }.add(a)
        }
        inbox.map { (key, eps) ->
            val sorted = eps.sortedByDescending { it.savedAt }
            ShowEpisodes(key, titles[key] ?: sorted.first().siteName?.trim().orEmpty().ifEmpty { "Podcast" }, sorted)
        }.sortedWith(
            compareByDescending<ShowEpisodes> { maxOf(played[it.key] ?: 0L, listened[it.key] ?: 0L) }
                .thenByDescending { it.episodes.first().savedAt }
        )
    }

    suspend fun fetchPodcasts(): PodcastsData = withContext(Dispatchers.IO) {
        val body = api.podcastsJson()
        api.parsePodcasts(body).also { settings.cachedPodcastsJson = body }
    }

    /**
     * Process a waiting episode: the server downloads and transcribes it. The
     * article it makes comes down with the next sync (the caller runs one),
     * then shows among the processed episodes ("Transcribing…" until done).
     */
    suspend fun processEpisode(ep: WaitingEpisode): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { api.episodeAction(ep.feedId, ep.guid, "take")?.let(::queueAutoDownload); Unit }
    }

    /** Download this episode's audio once it has synced (see [autoDownloadIds]). */
    private fun queueAutoDownload(articleId: String) {
        synchronized(settings) { settings.autoDownloadIds = settings.autoDownloadIds + articleId }
    }

    /** The episode's server stub until its transcript replaces it. */
    private fun ArticleEntity.transcribing() = excerpt == "Transcribing…"

    /**
     * Episodes whose audio should come down to the phone now:
     *  - ones processed from the Podcasts tab (any network: you asked), and
     *  - on [unmetered] networks, any episode that has finished processing
     *    since the last pass (new auto-processed or shared ones included).
     * Episodes already on the phone are marked done along the way, and an
     * episode is done for good once its audio has been here, so deleting it
     * doesn't bring it back.
     */
    suspend fun episodesToAutoDownload(unmetered: Boolean): List<ArticleEntity> = withContext(Dispatchers.IO) {
        val episodes = articleDao.inboxOnce().filter { it.isPodcast() }
        val stored = podcasts.storedKeys()
        synchronized(settings) {
            val ids = episodes.map { it.id }.toSet()
            val finished = episodes.filter { !it.transcribing() }
            // First pass: what's already finished counts as dealt with.
            var seen = settings.autoDownloadSeen ?: finished.map { it.id }.toSet()
            var queued = settings.autoDownloadIds
            val onPhone = episodes.filter { isEpisodeStored(stored, it) }.map { it.id }.toSet()
            seen = (seen + onPhone).intersect(ids) // archived ones drop out
            queued = queued - onPhone
            settings.autoDownloadSeen = seen
            settings.autoDownloadIds = queued
            episodes.filter {
                it.id !in onPhone && (it.id in queued || (unmetered && !it.transcribing() && it.id !in seen))
            }
        }
    }

    private fun markAutoDownloaded(articleId: String) {
        synchronized(settings) {
            settings.autoDownloadIds = settings.autoDownloadIds - articleId
            settings.autoDownloadSeen = settings.autoDownloadSeen.orEmpty() + articleId
        }
    }

    /** Episodes being downloaded in this process, so the list screen and the
     *  background job never fetch the same one twice at once. */
    private val downloadingNow = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** A show's back catalogue: every episode its feed lists, marked by state. */
    suspend fun feedBacklog(feedId: String): Result<List<BacklogEpisode>> = withContext(Dispatchers.IO) {
        runCatching { api.feedBacklog(feedId) }
    }

    private val notesCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** An episode's show notes (simple HTML, "" for none), kept for the session. */
    suspend fun episodeNotes(feedId: String, guid: String?, articleId: String?): Result<String> =
        withContext(Dispatchers.IO) {
            val key = "$feedId/${articleId ?: guid}"
            notesCache[key]?.let { return@withContext Result.success(it) }
            runCatching { api.episodeNotes(feedId, guid, articleId).also { notesCache[key] = it } }
        }

    /** Process an older episode picked from the back catalogue. Like
     *  [processEpisode], the article comes down with the next sync, and its
     *  audio right after. */
    suspend fun processBacklogEpisode(feedId: String, guid: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { api.episodeAction(feedId, guid, "take", backlog = true)?.let(::queueAutoDownload); Unit }
    }

    /** Archive a waiting episode (it leaves the New list), or undo that. */
    suspend fun archiveWaitingEpisode(ep: WaitingEpisode, undo: Boolean = false): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching { api.episodeAction(ep.feedId, ep.guid, if (undo) "restore" else "dismiss"); Unit }
        }

    /** Names of the episodes stored on this phone (see [PodcastFiles.storedKeys]). */
    fun storedEpisodeKeys(): Set<String> = podcasts.storedKeys()

    fun isEpisodeStored(keys: Set<String>, a: ArticleEntity): Boolean = podcasts.isStored(keys, a.id, a.url)

    /**
     * Download a processed episode's audio to the phone now, on request: the
     * server's copy (what the transcript was made from), else the host's.
     * Unlike pressing play, this goes ahead on mobile data — you asked.
     */
    suspend fun downloadEpisodeAudio(a: ArticleEntity): Result<Unit> = withContext(Dispatchers.IO) {
        if (!downloadingNow.add(a.id)) return@withContext Result.success(Unit) // already under way
        try {
            downloadEpisodeAudioNow(a).onSuccess { markAutoDownloaded(a.id) }
        } finally {
            downloadingNow.remove(a.id)
        }
    }

    private suspend fun downloadEpisodeAudioNow(a: ArticleEntity): Result<Unit> =
        runCatching {
            val spool = podcasts.spoolFile()
            try {
                val ok = api.downloadServerEpisode(a.id, spool) ||
                    (a.audioUrl?.takeIf { it.isNotBlank() }?.let { api.downloadEpisode(it, spool) } ?: false)
                if (!ok) throw java.io.IOException("the episode could not be downloaded")
                val ext = (a.audioUrl ?: "").substringBefore('?').substringAfterLast('.', "mp3")
                    .takeIf { it.length in 2..5 } ?: "mp3"
                podcasts.keep(spool, a.id, ext)
                Unit
            } finally {
                if (spool.exists()) spool.delete()
            }
        }

    /** Free the space: drop the episode's audio from the phone (it stays processed). */
    fun removeEpisodeAudio(a: ArticleEntity) = podcasts.delete(a.id, a.url)

    fun article(id: String): Flow<ArticleEntity?> = articleDao.articleFlow(id)

    // ---- What to play when nothing is lined up: the inbox.

    /** Listened to the end (or skipped past) since the app started. Play that
     *  runs on into the inbox leaves these out, since a plain listen doesn't
     *  archive what it finishes and would otherwise come round to it again. */
    private val heard = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun markHeard(articleId: String) { heard += articleId }

    /** The [playQueue] made here from the inbox rather than from a view, if
     *  any: what has been archived since it was made is passed over. */
    @Volatile
    private var inboxQueue: List<String>? = null

    private fun playInboxQueue(ids: List<String>) {
        inboxQueue = ids
        playQueue = ids
    }

    /** Inbox rows this app could play next, newest first: not [currentId] (or
     *  its book), only the first unheard chapter of any other book, and no
     *  episode whose transcript isn't there. [again] lets heard ones back in. */
    private suspend fun playableInbox(currentId: String?, again: Boolean = false): List<ArticleEntity> {
        val rows = articleDao.inboxOnce().filter {
            it.isPodcast() == com.readlater.app.BuildConfig.PODCAST_APP && it.id != currentId &&
                !it.transcribing() && it.excerpt != "Transcription failed"
        }
        val unheard = rows.map { it.id }.filter { again || it !in heard }.toSet()
        val currentBook = currentId?.let { bookOf(it) }?.id
        return rows.filter { a ->
            val book = bookOf(a.id)
            a.id in unheard && (book == null ||
                (book.id != currentBook && book.chapters.first { it in unheard } == a.id))
        }.sortedWith(compareByDescending<ArticleEntity> { it.savedAt }.thenBy { it.id })
    }

    /** Episodes already on the phone come first: the others may be unplayable
     *  where you are (audio isn't fetched on mobile data). No-op for articles. */
    private fun storedFirst(rows: List<ArticleEntity>): List<ArticleEntity> {
        if (!com.readlater.app.BuildConfig.PODCAST_APP) return rows
        val keys = storedEpisodeKeys()
        return rows.sortedByDescending { isEpisodeStored(keys, it) } // stable: order is kept within each
    }

    /** What plays after [current] once nothing else is lined up: the inbox from
     *  there down, then round again from the newest. */
    suspend fun inboxAfter(current: ArticleEntity): List<String> = withContext(Dispatchers.IO) {
        val (after, before) = playableInbox(current.id).partition {
            it.savedAt < current.savedAt || (it.savedAt == current.savedAt && it.id > current.id)
        }
        storedFirst(after + before).map { it.id }
    }

    /** Line the inbox up in random order and return the first to play, or null
     *  when there is nothing else in it. */
    suspend fun shuffleInbox(currentId: String?): ArticleEntity? = withContext(Dispatchers.IO) {
        val rows = playableInbox(currentId).ifEmpty { playableInbox(currentId, again = true) }
        val ids = storedFirst(rows.shuffled()).map { it.id }
        val first = firstPlayable(ids, skipArchived = true, cachedWhenOffline = true) ?: return@withContext null
        playInboxQueue(ids.drop(ids.indexOf(first.id)))
        first
    }

    /**
     * The first of [ids] whose text is here or can be fetched. Archived articles
     * never get a body eagerly (see syncNow step 5), and neither do inbox rows
     * that predate the last full sync, so one is fetched the way the reader does
     * on open rather than ending the queue there. Only a *network* failure gets
     * past the fetch, so a short run of them means we're offline: then give up,
     * rather than walk thousands of ids, or with [cachedWhenOffline] (a short
     * list) go on to one whose text is already here.
     */
    private suspend fun firstPlayable(
        ids: List<String>,
        skipArchived: Boolean,
        cachedWhenOffline: Boolean,
    ): ArticleEntity? {
        var failedFetches = 0
        for (id in ids) {
            val a = articleDao.getById(id) ?: continue
            if (skipArchived && a.archived) continue
            if (!a.html.isNullOrBlank()) return a
            if (failedFetches >= MAX_BODY_FETCH_FAILURES) continue
            if (fetchArticleBody(id).isSuccess) {
                articleDao.getById(id)?.takeIf { !it.html.isNullOrBlank() }?.let { return it }
            } else if (++failedFetches >= MAX_BODY_FETCH_FAILURES && !cachedWhenOffline) {
                return null
            }
        }
        return null
    }

    /**
     * Ordered article ids of the view the user last opened an article from — the
     * inbox/archive tab, a saved view, search results, in the current sort order.
     * Queued ("play through") playback walks THIS order so it follows the view you
     * were on rather than the global inbox. Set by the list screen when it opens an
     * article; read by both the service (to advance) and the reader (to show what's
     * next up).
     */
    @Volatile
    var playQueue: List<String> = emptyList()

    /** The id [nextAfterInView] will most likely play after [currentId], for the
     *  reader's "next up" line: the next chapter, else the next in the captured
     *  view, else — at the end of the view, or when [currentId] isn't in one
     *  (opened from a notification, or the app was restarted and the view was
     *  lost) — the next from the inbox, just as the service falls back. Null
     *  only when the inbox has nothing else either. */
    suspend fun nextIdInView(currentId: String): String? = withContext(Dispatchers.IO) {
        bookOf(currentId)?.chapterAfter(currentId)?.let { return@withContext it }
        val q = playQueue
        val i = queueIndexOf(q, currentId)
        if (i >= 0) q.getOrNull(i + 1)?.let { return@withContext it }
        val current = articleDao.listingsByIds(listOf(currentId)).firstOrNull() ?: return@withContext null
        inboxAfter(current).firstOrNull()
    }

    /** Where [id] sits in [q]. A chapter that isn't itself in the queue stands in
     *  the place of its book (lists show a book as one of its chapters). */
    fun queueIndexOf(q: List<String>, id: String): Int {
        val i = q.indexOf(id)
        if (i >= 0) return i
        val book = bookOf(id) ?: return -1
        return q.indexOfFirst { it in book.chapters }
    }

    /** The next chapter of [articleId]'s book, with its body, or null when
     *  it is the last chapter (or in no book, or the body can't be had). */
    suspend fun nextChapter(articleId: String): ArticleEntity? = withContext(Dispatchers.IO) {
        val nextId = bookOf(articleId)?.chapterAfter(articleId) ?: return@withContext null
        val a = articleDao.getById(nextId) ?: return@withContext null
        if (!a.html.isNullOrBlank()) return@withContext a
        if (fetchArticleBody(nextId).isSuccess) articleDao.getById(nextId)?.takeIf { !it.html.isNullOrBlank() } else null
    }

    /**
     * The next article to play after [current]. Prefers the captured view order
     * ([playQueue]) so playback stays within the view you were on; carries on
     * into the inbox at the end of that, or when [current] isn't part of a
     * captured view (e.g. opened from a deep link or notification). Null only
     * when the inbox has nothing else to play.
     */
    suspend fun nextAfterInView(current: ArticleEntity): ArticleEntity? =
        withContext(Dispatchers.IO) {
            // Within a book, the next chapter comes first, whatever the view.
            nextChapter(current.id)?.let { return@withContext it }
            val q = playQueue
            val i = queueIndexOf(q, current.id)
            if (i >= 0) {
                firstPlayable(q.drop(i + 1), skipArchived = q === inboxQueue, cachedWhenOffline = false)
                    ?.let { return@withContext it }
            }
            // Nothing (more) lined up. The inbox becomes the queue, so what
            // follows carries on down it and "Up next" shows it.
            val rest = inboxAfter(current)
            firstPlayable(rest, skipArchived = true, cachedWhenOffline = true)?.also { playInboxQueue(rest) }
        }

    /**
     * Sleep mode: a random long article from the archive, skipping [exclude]
     * (the ones already offered this time). Steps down the length bar rather
     * than coming back empty when the long ones run out.
     */
    suspend fun randomSleepArticle(exclude: Collection<String>, inbox: Boolean = false): ArticleEntity? =
        withContext(Dispatchers.IO) {
            val ex = exclude.toList()
            val find: suspend (Int, List<String>) -> ArticleEntity? = if (inbox) {
                { w, e -> articleDao.randomLongInbox(w, e) }
            } else {
                { w, e -> articleDao.randomLongArchived(w, e) }
            }
            for (minWords in intArrayOf(5000, 3000, 1500)) {
                find(minWords, ex)?.let { return@withContext it }
            }
            // Everything long has been offered: start the round again.
            if (ex.isNotEmpty()) find(3000, emptyList()) else null
        }

    /** A sleep-mode pick from a site outside the library (not saved yet). */
    suspend fun sleepCandidate(source: String, exclude: Collection<String>): Result<ApiClient.SleepCandidate> =
        runCatching { api.sleepCandidate(source, exclude) }

    /** Save a sleep candidate (into the archive) and store it here, body and all. */
    suspend fun saveSleepCandidate(url: String): Result<ArticleEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val r = api.sleepSave(url)
            val e = ArticleEntity(
                id = r.id, url = r.url, title = r.title, byline = r.byline, siteName = r.siteName,
                excerpt = r.excerpt, html = r.html, savedAt = r.savedAt, updatedAt = r.updatedAt,
                archived = r.archived, favorite = r.favorite, readParagraph = r.readParagraph,
                ttsParagraph = r.ttsParagraph, dirty = false, wordCount = r.wordCount,
                paragraphCount = paragraphCountOf(r.html), imageUrl = r.imageUrl, publishedAt = r.publishedAt,
                source = r.source, archivedAt = if (r.archived) r.archivedAt ?: System.currentTimeMillis() else null
            )
            articleDao.upsertAll(listOf(e))
            e
        }
    }

    /** Make sure [id]'s body is on the phone (archived ones usually aren't)
     *  and return the article with it. */
    suspend fun articleWithBody(id: String): Result<ArticleEntity> = withContext(Dispatchers.IO) {
        articleDao.getById(id)?.takeIf { !it.html.isNullOrBlank() }?.let { return@withContext Result.success(it) }
        fetchArticleBody(id).mapCatching {
            articleDao.getById(id)?.takeIf { a -> !a.html.isNullOrBlank() }
                ?: error("the article has no text")
        }
    }

    fun highlightsFor(articleId: String): Flow<List<HighlightEntity>> =
        highlightDao.byArticle(articleId)

    fun allHighlights(): Flow<List<HighlightWithArticle>> = highlightDao.allWithArticle()

    /**
     * Two-way sync:
     * 1. push dirty article metadata (PATCH) and clear dirty flags;
     * 2. push unsynced highlights (POST, idempotent via clientId);
     * 3. pull article metadata — a DELTA (updatedAt > last sync) by default,
     *    the full list when [full] is set — batching the upserts and skipping
     *    unchanged rows so a 20k-article library syncs in moments;
     * 4. on full syncs only, delete local articles gone from the server;
     * 5. fetch bodies for inbox articles whose html is missing or stale.
     */
    suspend fun syncNow(fullAsked: Boolean = false): Result<Unit> =
        // One at a time: the background episode job syncs too (EpisodeDownloadJob).
        syncLock.withLock { syncNowUnlocked(fullAsked) }

    private val syncLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun syncNowUnlocked(fullAsked: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        // One full pull after the update that started reading the server's
        // archive dates, so rows that haven't changed since get theirs too.
        val full = fullAsked || !settings.archiveDatesPulled
        runCatching {
            val syncStartedAt = System.currentTimeMillis()

            // 1. Push local metadata changes. Clear each dirty flag only if the
            //    row still matches what we sent — see clearDirtyIfUnchanged.
            for (a in articleDao.getDirty()) {
                api.patchArticle(
                    a.id,
                    archived = a.archived,
                    favorite = a.favorite,
                    readParagraph = a.readParagraph,
                    ttsParagraph = a.ttsParagraph
                )
                articleDao.clearDirtyIfUnchanged(
                    a.id, a.readParagraph, a.ttsParagraph, a.archived, a.favorite
                )
            }

            // 2. Push unsynced highlights.
            for (h in highlightDao.getUnsynced()) {
                val remote = api.postHighlight(h)
                highlightDao.markSynced(h.clientId, remote.id)
            }

            // 3. Pull article metadata (delta unless a full sync was asked for,
            //    with a safety overlap so clock skew can't drop updates).
            val since = if (full) 0L else (settings.lastSyncAt - 10 * 60 * 1000L).coerceAtLeast(0L)
            // Hark (the podcast app) keeps only episodes: the article
            // library stays out of its database and off its storage.
            val remoteArticles = api.listArticles(since).let { all ->
                if (com.readlater.app.BuildConfig.PODCAST_APP) all.filter { isPodcastEpisode(it.url, it.audioUrl) }
                else all
            }
            // A delta sync only touches the articles it returned, so load just
            // those local rows (getAll pulls all ~24k every time — including the
            // cached inbox bodies — which is needlessly slow). Full syncs need
            // the complete set for deletion detection below.
            val localById = if (full) {
                articleDao.getAll().associateBy { it.id }
            } else {
                articleDao.getByIds(remoteArticles.map { it.id }).associateBy { it.id }
            }
            val needsBody = mutableListOf<String>()

            // The merge runs in one transaction so a local write cannot slip in
            // between reading the dirty set and applying the pull. Both orderings
            // are then safe: a write that lands first is seen as pending below, and
            // one that lands after simply overwrites the row and re-marks it dirty.
            db.withTransaction {
                // Anything still dirty here changed locally *after* step 1 pushed —
                // typically the listening position, which TTS advances every
                // paragraph while this sync is doing network I/O. The server copy we
                // just pulled is older than these, so local wins and the row stays
                // dirty for the next push. Without this, a sync during playback
                // silently rewinds it to wherever it was when the sync started.
                val pendingById = articleDao.getDirty().associateBy { it.id }
                val changed = mutableListOf<ArticleEntity>()

                for (r in remoteArticles) {
                    val local = localById[r.id]
                    val pending = pendingById[r.id]
                    val merged = ArticleEntity(
                        id = r.id,
                        url = r.url,
                        title = r.title,
                        byline = r.byline,
                        siteName = r.siteName,
                        excerpt = r.excerpt,
                        // Preserve the cached body; step 5 refreshes it when stale.
                        html = local?.html,
                        savedAt = r.savedAt,
                        updatedAt = r.updatedAt,
                        // Unpushed local edits outrank the server's older copy.
                        archived = pending?.archived ?: r.archived,
                        favorite = pending?.favorite ?: r.favorite,
                        readParagraph = pending?.readParagraph ?: r.readParagraph,
                        ttsParagraph = pending?.ttsParagraph ?: r.ttsParagraph,
                        dirty = pending != null,
                        wordCount = r.wordCount,
                        paragraphCount = local?.paragraphCount ?: 0,
                        imageUrl = r.imageUrl,
                        publishedAt = r.publishedAt,
                        source = r.source,
                        // The server's archive date, or the one recorded here when
                        // archived on this phone (whichever is later); none once
                        // it's back in the inbox.
                        archivedAt = if (pending?.archived ?: r.archived) {
                            listOfNotNull(r.archivedAt, local?.archivedAt).maxOrNull()
                        } else null,
                        problem = r.problem,
                        problemDetail = r.problemDetail,
                        audioUrl = r.audioUrl
                    )
                    if (local == null || local.copy(html = null, paragraphCount = 0) !=
                        merged.copy(html = null, paragraphCount = 0)
                    ) {
                        changed.add(merged)
                    }
                    // Only inbox articles get their bodies eagerly; archived ones
                    // load on demand in the reader (keeps a large imported library
                    // from downloading hundreds of MB to the phone).
                    if (!merged.archived && (local?.html == null || r.updatedAt > local.updatedAt)) {
                        needsBody.add(r.id)
                    }
                }
                if (changed.isNotEmpty()) articleDao.upsertAll(changed)
            }

            // 4. Deletions can only be detected against the complete list.
            if (full) {
                val remoteIds = remoteArticles.map { it.id }.toSet()
                for (local in localById.values) {
                    if (local.id !in remoteIds) {
                        articleDao.deleteById(local.id)
                        highlightDao.deleteByArticle(local.id)
                    }
                }
            }

            // 5. Fetch missing/stale bodies.
            for (id in needsBody) {
                val fullArticle = api.getArticle(id)
                articleDao.setHtml(id, fullArticle.html, paragraphCountOf(fullArticle.html))
            }

            settings.lastSyncAt = syncStartedAt
            if (full) settings.archiveDatesPulled = true

            // Books are a small list, fetched whole. Best effort: a server
            // without them (or a hiccup) must not fail the sync.
            if (!com.readlater.app.BuildConfig.PODCAST_APP) runCatching { storeBooks(api.listBooks()) }

            // 6. Let go of stored episodes that were archived elsewhere.
            podcasts.sweep { articleDao.stateByUrl(it) }
        }
    }

    /** Fetch a single article body on demand (used by the reader's retry button). */
    suspend fun fetchArticleBody(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val full = api.getArticle(id)
            articleDao.setHtml(id, full.html, paragraphCountOf(full.html))
        }
    }

    private fun paragraphCountOf(html: String?): Int =
        html?.let { HtmlParser.parse(it).size } ?: 0

    /**
     * Ask the server to re-extract a mis-parsed article ([hint] = "too-short" |
     * "too-long" | "other"). On success the server has reset the read/listen
     * positions (the parse changed), and we replace the local copy with the
     * returned article. Returns the result so the UI can report success/reason.
     */
    suspend fun reparseArticle(id: String, hint: String): ApiClient.ReparseResult = withContext(Dispatchers.IO) {
        val result = api.reparse(id, hint)
        val r = result.article
        if (result.ok && r != null) {
            // Reparse rebuilds the row from the server; carry the local-only
            // archivedAt forward so a reparsed archived article keeps its order.
            val archivedAt = articleDao.getById(r.id)?.archivedAt
            articleDao.upsertAll(listOf(ArticleEntity(
                id = r.id, url = r.url, title = r.title, byline = r.byline, siteName = r.siteName,
                excerpt = r.excerpt, html = r.html, savedAt = r.savedAt, updatedAt = r.updatedAt,
                archived = r.archived, favorite = r.favorite, readParagraph = r.readParagraph,
                ttsParagraph = r.ttsParagraph, dirty = false, wordCount = r.wordCount,
                paragraphCount = paragraphCountOf(r.html), imageUrl = r.imageUrl, publishedAt = r.publishedAt,
                source = r.source, archivedAt = archivedAt
            )))
        }
        result
    }

    /** Raw captured/fetched original source for "view original". */
    suspend fun articleSource(id: String): ApiClient.ArticleSource = api.articleSource(id)

    /** Public Earmark link to the parsed article; makes it public if it wasn't. */
    suspend fun shareLink(id: String): String = api.shareLink(id)

    fun toggleArchive(article: ArticleEntity) {
        bgScope.launch {
            val nowArchived = !article.archived
            // Stamp when it was archived so the Archive tab can order by it;
            // clear it on unarchive.
            articleDao.setArchived(article.id, nowArchived, if (nowArchived) System.currentTimeMillis() else null)
            // An archived episode is done with; its audio is tens of MB.
            if (nowArchived) podcasts.delete(article.id, article.url)
            pushMetadata(article.id)
        }
    }

    fun toggleFavorite(article: ArticleEntity) {
        bgScope.launch {
            articleDao.setFavorite(article.id, !article.favorite)
            pushMetadata(article.id)
        }
    }

    fun saveReadPosition(articleId: String, paragraphIndex: Int) {
        bgScope.launch {
            articleDao.setReadParagraph(articleId, paragraphIndex)
            pushMetadata(articleId)
        }
    }

    /**
     * Save the read position locally only — no immediate network call. The dirty
     * flag defers the push to the next sync (or the next pushing save). Meant for
     * high-frequency callers: scroll tracking and per-paragraph TTS advances.
     */
    fun saveReadPositionLocal(articleId: String, paragraphIndex: Int) {
        bgScope.launch {
            articleDao.setReadParagraph(articleId, paragraphIndex)
        }
    }

    /** Listening position — tracked separately from the manual scroll position. */
    fun saveTtsPosition(articleId: String, paragraphIndex: Int) {
        bgScope.launch {
            articleDao.setTtsParagraph(articleId, paragraphIndex)
            pushMetadata(articleId)
        }
    }

    fun saveTtsPositionLocal(articleId: String, paragraphIndex: Int) {
        bgScope.launch {
            articleDao.setTtsParagraph(articleId, paragraphIndex)
        }
    }

    fun addHighlight(articleId: String, text: String, note: String?, paragraphIndex: Int) {
        bgScope.launch {
            val highlight = HighlightEntity(
                clientId = UUID.randomUUID().toString(),
                serverId = null,
                articleId = articleId,
                text = text,
                note = note,
                paragraphIndex = paragraphIndex,
                createdAt = System.currentTimeMillis(),
                synced = false
            )
            highlightDao.upsert(highlight)
            try {
                val remote = api.postHighlight(highlight)
                highlightDao.markSynced(highlight.clientId, remote.id)
            } catch (_: Exception) {
                // Offline — will be pushed by the next syncNow().
            }
        }
    }

    /**
     * Bring [articleId]'s highlights down from the server (the reader calls
     * this on open): ones made on the web or another device appear here, and
     * ones deleted there go. Needs the article's body, to find the paragraph
     * of a highlight that came without one.
     */
    suspend fun pullHighlights(articleId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val html = articleDao.getById(articleId)?.html ?: return@runCatching
            // Read before the request: only a highlight the server had already
            // taken by then can be judged deleted by its absence from the reply.
            val before = highlightDao.byArticleOnce(articleId)
            val remote = api.getHighlights(articleId)
            val remoteIds = remote.map { it.id }.toSet()
            for (h in before) {
                if (h.synced && h.serverId != null && h.serverId !in remoteIds) {
                    highlightDao.deleteByClientId(h.clientId)
                }
            }
            val byServerId = before.filter { it.serverId != null }.associateBy { it.serverId }
            val byClientId = before.associateBy { it.clientId }
            val missing = remote.filter { r ->
                val local = byServerId[r.id] ?: r.clientId?.let { byClientId[it] }
                when {
                    local == null -> true
                    !local.synced -> { highlightDao.markSynced(local.clientId, r.id); false }
                    local.note != r.note -> { highlightDao.upsert(local.copy(note = r.note)); false }
                    else -> false
                }
            }
            if (missing.isEmpty()) return@runCatching
            val blocks = HtmlParser.parse(html)
            // One deleted here while the request was out stays deleted.
            val now = highlightDao.byArticleOnce(articleId).map { it.clientId }.toSet()
            val gone = before.map { it.clientId }.toSet() - now
            for (r in missing) {
                val clientId = r.clientId ?: "srv-${r.id}"
                if (clientId in gone) continue
                val (index, text) = HighlightPlacer.place(blocks, r.text, r.paragraphIndex.takeIf { r.anchored })
                highlightDao.upsert(
                    HighlightEntity(
                        clientId = clientId, serverId = r.id, articleId = articleId, text = text,
                        note = r.note, paragraphIndex = index, createdAt = r.createdAt, synced = true
                    )
                )
            }
        }
    }

    // ---- photo highlights: a passage photographed in a printed book

    /** A photo on its way to becoming a highlight. [text] is set once saved;
     *  [error] when it failed (then [jpeg] is kept so it can be retried). */
    data class PhotoJob(
        val id: Long,
        val bookTitle: String,
        val state: State,
        val text: String? = null,
        val error: String? = null,
        val articleId: String? = null,
        internal val jpeg: ByteArray? = null,
        internal val bookId: String? = null,
        internal val byline: String? = null,
    ) {
        enum class State { READING, SAVED, FAILED }
    }

    private val _photoJobs = MutableStateFlow<List<PhotoJob>>(emptyList())
    /** This session's photos, newest first. Survives leaving the screen; the
     *  work runs on the app scope, so it carries on in the background. */
    val photoJobs: kotlinx.coroutines.flow.StateFlow<List<PhotoJob>> = _photoJobs

    private fun updateJob(id: Long, f: (PhotoJob) -> PhotoJob) {
        _photoJobs.value = _photoJobs.value.map { if (it.id == id) f(it) else it }
    }

    /** Queue a cropped photo: read and filed under the book in the background.
     *  The book is [bookId], or the one titled [title] (made on first use). */
    fun queuePhotoHighlight(jpeg: ByteArray, bookId: String?, title: String, byline: String?) {
        settings.lastPhotoBookTitle = title
        settings.lastPhotoBookAuthor = byline.orEmpty()
        if (bookId != null) settings.lastPhotoBookId = bookId
        val job = PhotoJob(
            id = System.nanoTime(), bookTitle = title, state = PhotoJob.State.READING,
            jpeg = jpeg, bookId = bookId, byline = byline,
        )
        _photoJobs.value = listOf(job) + _photoJobs.value
        runPhotoJob(job)
    }

    fun retryPhotoJob(id: Long) {
        val job = _photoJobs.value.firstOrNull { it.id == id && it.state == PhotoJob.State.FAILED } ?: return
        // A new book made by an earlier photo in this run is reused by title on the server.
        updateJob(id) { it.copy(state = PhotoJob.State.READING, error = null) }
        runPhotoJob(job)
    }

    fun dismissPhotoJob(id: Long) {
        _photoJobs.value = _photoJobs.value.filterNot { it.id == id }
    }

    private fun runPhotoJob(job: PhotoJob) {
        bgScope.launch {
            try {
                val (remote, clientId, bookTitle) = api.photoHighlight(
                    job.jpeg ?: return@launch, job.bookId,
                    if (job.bookId == null) job.bookTitle else null, job.byline,
                )
                // The book exists now: later photos go to it by id.
                settings.lastPhotoBookId = remote.articleId
                updateJob(job.id) {
                    it.copy(state = PhotoJob.State.SAVED, text = remote.text, articleId = remote.articleId,
                        bookTitle = bookTitle.ifBlank { it.bookTitle }, jpeg = null)
                }
                runCatching { syncNow() } // brings the book's article (new, or grown) down
                highlightDao.upsert(
                    HighlightEntity(
                        clientId = clientId.ifBlank { UUID.randomUUID().toString() },
                        serverId = remote.id,
                        articleId = remote.articleId,
                        text = remote.text,
                        note = remote.note,
                        paragraphIndex = remote.paragraphIndex,
                        createdAt = remote.createdAt,
                        synced = true
                    )
                )
            } catch (e: Exception) {
                updateJob(job.id) {
                    it.copy(state = PhotoJob.State.FAILED, error = e.message ?: "Couldn't read the photo")
                }
            }
        }
    }

    suspend fun readPhotoCover(jpeg: ByteArray): Result<Pair<String, String>> =
        withContext(Dispatchers.IO) { runCatching { api.readPhotoCover(jpeg) } }

    suspend fun highlightBooks(): Result<List<ApiClient.HighlightBook>> =
        withContext(Dispatchers.IO) { runCatching { api.highlightBooks() } }

    fun deleteHighlight(clientId: String, serverId: String?) {
        bgScope.launch {
            highlightDao.deleteByClientId(clientId)
            if (serverId != null) {
                try {
                    api.deleteHighlight(serverId)
                } catch (_: Exception) {
                    // Best effort; server copy will linger until deleted online.
                }
            }
        }
    }

    fun deleteArticle(article: ArticleEntity) {
        bgScope.launch {
            articleDao.deleteById(article.id)
            highlightDao.deleteByArticle(article.id)
            podcasts.delete(article.id, article.url)
            try {
                api.deleteArticle(article.id)
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    /** Push the article's full mutable metadata; keep it dirty if the network fails. */
    private suspend fun pushMetadata(articleId: String) {
        val a = articleDao.getById(articleId) ?: return
        try {
            api.patchArticle(
                a.id,
                archived = a.archived,
                favorite = a.favorite,
                readParagraph = a.readParagraph,
                ttsParagraph = a.ttsParagraph
            )
            // Only if nothing moved while the PATCH was in flight; otherwise the
            // row stays dirty so the newer value still gets pushed.
            articleDao.clearDirtyIfUnchanged(
                a.id, a.readParagraph, a.ttsParagraph, a.archived, a.favorite
            )
        } catch (_: Exception) {
            // Offline — stays dirty and is pushed on the next syncNow().
        }
    }
}
