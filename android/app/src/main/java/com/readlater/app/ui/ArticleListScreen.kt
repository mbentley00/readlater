package com.readlater.app.ui

import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileDownloadOff
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Surface
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import com.readlater.app.ReadLaterApp
import com.readlater.app.data.ArticleEntity
import com.readlater.app.data.Book
import com.readlater.app.data.RemoteView
import com.readlater.app.tts.TtsService
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.flowOf
import com.readlater.app.data.isPodcast
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

private fun sendTts(context: Context, action: String) {
    context.startService(Intent(context, TtsService::class.java).setAction(action))
}

enum class SortMode(val label: String) {
    NEWEST("Newest first"),
    OLDEST("Oldest first"),
    LONGEST("Longest first"),
    SHORTEST("Shortest first"),
    RANDOM("Random"),
}

/** ~225 words per minute; 0 when the word count is unknown. */
fun readingMinutes(wordCount: Int): Int =
    if (wordCount <= 0) 0 else max(1, (wordCount / 225.0).roundToInt())


/** Local evaluation of a server-defined saved view. `q` matches title/excerpt only. */
private fun matchesView(a: ArticleEntity, v: RemoteView, highlightCount: Int): Boolean {
    if (!v.includeArchived && a.archived) return false
    if (v.domain.isNotBlank()) {
        val host = runCatching { Uri.parse(a.url).host }.getOrNull()
            ?.lowercase()?.removePrefix("www.")
            ?: if (a.url.startsWith("email:")) "email" else if (a.url.startsWith("pdf:")) "" else ""
        val d = v.domain.lowercase().removePrefix("www.")
        if (host != d && !host.orEmpty().endsWith(".$d")) return false
    }
    if (v.minWords > 0 && a.wordCount < v.minWords) return false
    if (v.maxWords > 0 && a.wordCount > v.maxWords) return false
    if (v.minHighlights > 0 && highlightCount < v.minHighlights) return false
    if (v.highlighted && highlightCount == 0) return false
    if (v.q.isNotBlank()) {
        val hay = "${a.title} ${a.excerpt.orEmpty()}".lowercase()
        if (v.q.lowercase().split(Regex("\\s+")).any { it.isNotBlank() && it !in hay }) return false
    }
    return true
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArticleListScreen(
    onOpenArticle: (String) -> Unit,
    onOpenHighlights: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBook: (String) -> Unit = {},
    onPhotoHighlight: () -> Unit = {}
) {
    val context = LocalContext.current
    val app = context.applicationContext as ReadLaterApp
    val repo = app.repository
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Saveable so the current tab/view survives opening an article and coming
    // back (e.g. after archiving) — otherwise you'd be kicked to the inbox.
    var showArchived by rememberSaveable { mutableStateOf(false) }
    // The Problems tab: saves the server flagged as not having worked. They are
    // absent from Inbox and Archive, so this is the only place they show up.
    var showProblems by rememberSaveable { mutableStateOf(false) }
    // The Podcasts tab: unarchived episodes, kept out of the Inbox so an hour
    // of audio doesn't sit among the articles. A setting puts them back.
    // Hark, the podcast app, is this screen pinned to that tab: no Inbox,
    // Archive or views, just shows and their episodes.
    val podcastApp = com.readlater.app.BuildConfig.PODCAST_APP
    var showPodcasts by rememberSaveable { mutableStateOf(podcastApp) }
    val podcastsTab = remember { podcastApp || app.settings.podcastsTab }
    val onPodcasts = podcastsTab && (showPodcasts || podcastApp)
    // In Earmark, the Podcasts chip hands off to Hark when it's installed.
    val earshotLaunch = remember {
        if (podcastApp) null
        else context.packageManager.getLaunchIntentForPackage(com.readlater.app.BuildConfig.SIBLING_PACKAGE)
    }
    val autoDownloadHere = podcastsTab && earshotLaunch == null
    var selectedViewId by rememberSaveable { mutableStateOf<String?>(null) }
    var views by remember { mutableStateOf(repo.cachedViews()) }
    val selectedView = remember(views, selectedViewId) { views.firstOrNull { it.id == selectedViewId } }
    var searchActive by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // While searching, look across the whole library (incl. archived), not just
    // the current inbox/archive tab.
    val unsorted by remember(showArchived, showProblems, selectedView, searchActive) {
        when {
            selectedView != null || searchActive -> repo.allArticles()
            showProblems -> repo.problemArticles()
            // Inbox and Podcasts share these rows; `articles` splits them.
            else -> repo.articles(showArchived)
        }
    }.collectAsState(initial = emptyList())
    val hlCounts by repo.highlightCounts().collectAsState(initial = emptyList())
    val books by repo.books.collectAsState()
    var syncing by remember { mutableStateOf(false) }

    var sortMode by remember {
        mutableStateOf(runCatching { SortMode.valueOf(app.settings.listSort) }.getOrDefault(SortMode.NEWEST))
    }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var sleepOpen by remember { mutableStateOf(false) }
    // Stable shuffle: the seed survives recomposition AND the order is derived
    // per-article from (seed, id), so the list does not reorder when its
    // contents change. A new seed (re-tapping Random) gives a fresh order.
    var shuffleSeed by rememberSaveable { mutableStateOf(0L) }

    // Jump to the top only when the sort actually CHANGES — not when returning
    // to the list (that re-enters composition and would otherwise reset the
    // scroll position the user was at).
    val listState = rememberLazyListState()
    var lastSortKey by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(sortMode, shuffleSeed) {
        val key = "${sortMode.name}:$shuffleSeed"
        if (lastSortKey.isEmpty()) { lastSortKey = key } // first composition — leave position
        else if (key != lastSortKey) { lastSortKey = key; listState.scrollToItem(0) }
    }

    var showViewsDialog by remember { mutableStateOf(false) }

    // How many articles sit behind each chip. Computed once in the background
    // rather than from a live flow: the inbox holds a few hundred articles while
    // the library holds tens of thousands, so keeping the whole library loaded
    // just to size the chips would slow down the screen you look at most. The
    // trade-off is that a count can lag a change by a moment — recomputed after
    // each sync and whenever the views change, which is close enough for a label.
    var inboxCount by remember { mutableStateOf<Int?>(null) }
    var archiveCount by remember { mutableStateOf<Int?>(null) }
    var problemCount by remember { mutableStateOf<Int?>(null) }
    var podcastCount by remember { mutableStateOf<Int?>(null) }
    var viewCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(views, syncing, books) {
        if (syncing) return@LaunchedEffect // recount once it settles, not mid-write
        runCatching { repo.articlesForCounting() }.onSuccess { (everything, hl) ->
            val all = if (podcastApp) everything else everything.filter { !it.isPodcast() }
            // A book counts once in the Inbox and Archive, as it is listed there.
            val bookOf = books.flatMap { b -> b.chapters.map { it to b.id } }.toMap()
            fun rowsIn(list: List<ArticleEntity>) =
                list.count { it.id !in bookOf } + list.mapNotNull { bookOf[it.id] }.toSet().size
            inboxCount = rowsIn(all.filter { !it.archived && !it.problem && !(podcastsTab && it.isPodcast()) })
            podcastCount = everything.count { !it.archived && !it.problem && it.isPodcast() }
            archiveCount = rowsIn(all.filter { it.archived })
            problemCount = all.count { it.problem && !it.archived }
            viewCounts = views.associate { v ->
                v.id to all.count { matchesView(it, v, hl[it.id] ?: 0) }
            }
        }
    }
    /** Chip label with its count once known — "Inbox" until then, never "Inbox (…)". */
    fun chipLabel(name: String, n: Int?): String = if (n == null) name else "$name  $n"
    // Publishers present in the loaded library, most common first (quick-picks).
    val topDomains = remember(unsorted) {
        unsorted.mapNotNull {
            runCatching { Uri.parse(it.url).host }.getOrNull()?.removePrefix("www.")?.takeIf { d -> d.isNotBlank() }
        }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(15).map { it.key }
    }

    val articles = remember(unsorted, sortMode, selectedView, hlCounts, searchQuery, searchActive, shuffleSeed, showArchived, onPodcasts) {
        val counts = hlCounts.associate { it.articleId to it.n }
        val view = selectedView
        var filtered = when {
            view != null -> unsorted.filter { matchesView(it, view, counts[it.id] ?: 0) }
            searchActive || showArchived || showProblems || !podcastsTab -> unsorted
            else -> unsorted.filter { it.isPodcast() == onPodcasts }
        }
        // Episodes belong to Hark (or Earmark's own Podcasts tab): keep them out of
        // every article list here — Inbox, Archive, Problems, views and search.
        if (!podcastApp && !onPodcasts) filtered = filtered.filter { !it.isPodcast() }
        val q = searchQuery.trim()
        if (searchActive && q.length < 2) {
            filtered = emptyList() // waiting for a query
        } else if (q.length >= 2) {
            filtered = filtered.filter {
                it.title.contains(q, ignoreCase = true) ||
                    (it.excerpt?.contains(q, ignoreCase = true) == true) ||
                    (it.siteName?.contains(q, ignoreCase = true) == true) ||
                    it.url.contains(q, ignoreCase = true)
            }
        }
        // On the plain Archive tab, "newest/oldest" means most-/least-recently
        // archived, so it defaults to what you just archived. Elsewhere it's by
        // when the article was saved. Rows archived before archive dates were
        // kept fall back to when they were saved — not updatedAt, which every
        // position sync bumps and so shuffled old articles to the top.
        val archiveOrder = showArchived && !showProblems && view == null && !searchActive
        val timeKey: (ArticleEntity) -> Long =
            if (archiveOrder) { a -> a.archivedAt ?: a.savedAt } else { a -> a.savedAt }
        when (sortMode) {
            SortMode.NEWEST -> filtered.sortedByDescending(timeKey)
            SortMode.OLDEST -> filtered.sortedBy(timeKey)
            SortMode.LONGEST -> filtered.sortedByDescending { it.wordCount }
            SortMode.SHORTEST -> filtered.sortedBy { it.wordCount }
            SortMode.RANDOM -> filtered.sortedBy { randomOrderKey(shuffleSeed, it.id) }
        }
    }

    // On the plain Inbox and Archive tabs a book's chapters are one row (its
    // first chapter on this tab stands for it); searches and views list each.
    val collapseBooks = !searchActive && selectedView == null && !showProblems && !onPodcasts
    val rows = remember(articles, books, collapseBooks) {
        groupBooks(articles, if (collapseBooks) books else emptyList())
    }

    fun sync(showErrors: Boolean, full: Boolean = false) {
        if (syncing) return
        scope.launch {
            syncing = true
            val result = repo.syncNow(full)
            syncing = false
            if (showErrors) {
                result.onFailure {
                    snackbarHostState.showSnackbar("Sync failed: ${it.message ?: "unknown error"}")
                }
            }
        }
    }

    // ---- The Podcasts tab, Pocket Casts-style: New (all that's come in),
    // Processed, Downloaded — each narrowed to one show by its artwork.
    val podcastPane = onPodcasts && selectedView == null && !searchActive
    var podcasts by remember { mutableStateOf(repo.cachedPodcasts()) }
    var podcastListName by rememberSaveable { mutableStateOf(PodcastList.NEW.name) }
    val podcastList = runCatching { PodcastList.valueOf(podcastListName) }.getOrDefault(PodcastList.NEW)
    var showFilter by rememberSaveable { mutableStateOf<String?>(null) }
    // Every show as a grid of artwork, in place of the lists.
    var showGrid by rememberSaveable { mutableStateOf(false) }
    var storedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var downloading by remember { mutableStateOf<Set<String>>(emptySet()) }
    var processing by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Waiting episodes archived or processed here, hidden until the server's
    // list catches up (a refresh mid-request would otherwise bring them back).
    var hiddenWaiting by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(podcastPane, syncing) {
        if (!podcastsTab || syncing) return@LaunchedEffect
        runCatching { podcasts = repo.fetchPodcasts() }
    }
    val showOf: (ArticleEntity) -> String? = remember(podcasts) {
        val data = podcasts
        val byTitle = data?.shows.orEmpty().associate { it.title.lowercase() to it.id }
        val fn: (ArticleEntity) -> String? = { a ->
            data?.episodeShow?.get(a.id) ?: a.siteName?.lowercase()?.let { byTitle[it] }
        }
        fn
    }
    val waitingAll = remember(podcasts, hiddenWaiting) {
        podcasts?.waiting.orEmpty().filter { "${it.feedId}/${it.guid}" !in hiddenWaiting }
    }
    val waitingShown = remember(waitingAll, showFilter) {
        waitingAll.filter { showFilter == null || it.feedId == showFilter }
    }
    val processedShown = remember(articles, showFilter, showOf) {
        if (showFilter == null) articles else articles.filter { showOf(it) == showFilter }
    }
    val downloadedShown = remember(processedShown, storedKeys) {
        processedShown.filter { repo.isEpisodeStored(storedKeys, it) }
    }
    // The Processed tab leaves out what's already in Downloaded; the show
    // view (showItems) still lists every processed episode.
    val processedTabShown = remember(processedShown, downloadedShown) {
        val stored = downloadedShown.map { it.id }.toSet()
        processedShown.filter { it.id !in stored }
    }
    // New, across all shows: what's waiting and what is already processed (by
    // you or by itself), by when it came out. Archiving either clears it.
    // Episodes of shows not subscribed to came from a player, not a feed.
    val newItems = remember(waitingAll, articles, showOf) {
        (waitingAll.map { ShowItem.New(it) } +
            articles.filter { showOf(it) != null }
                .map { ShowItem.Processed(it, it.publishedAt ?: it.savedAt, null) })
            .sortedByDescending { it.date ?: Long.MIN_VALUE }
    }
    // Shows with something recent first: a new episode, else a processed one.
    val showsOrdered = remember(podcasts, articles, showOf) {
        val latest = mutableMapOf<String, Long>()
        podcasts?.waiting.orEmpty().forEach { w ->
            val t = w.publishedAt ?: 0L
            if (t > (latest[w.feedId] ?: -1L)) latest[w.feedId] = t
        }
        articles.forEach { a ->
            val s = showOf(a) ?: return@forEach
            if (a.savedAt > (latest[s] ?: -1L)) latest[s] = a.savedAt
        }
        podcasts?.shows.orEmpty().sortedWith(
            compareByDescending<com.readlater.app.data.PodcastShow> { latest[it.id] ?: -1L }
                .thenBy { it.title.lowercase() }
        )
    }
    val newCounts = remember(waitingAll) { waitingAll.groupingBy { it.feedId }.eachCount() }

    // ---- A show's back catalogue, read live from its feed (slow-ish, so
    // kept per show for as long as the screen is up).
    var backlogs by remember { mutableStateOf<Map<String, List<com.readlater.app.data.BacklogEpisode>>>(emptyMap()) }
    var backlogError by remember { mutableStateOf<String?>(null) }
    var backlogReload by remember { mutableStateOf(0) }

    // One show picked: New, Processed/Downloaded and Older in a single list,
    // newest first, told apart only by their status icon.
    val showItems = remember(showFilter, waitingShown, processedShown, backlogs) {
        val feedId = showFilter ?: return@remember emptyList<ShowItem>()
        val backlog = backlogs[feedId].orEmpty()
        val backlogByArticle = backlog.filter { it.articleId != null }.associateBy { it.articleId!! }
        val waitingGuids = waitingShown.map { it.guid }.toSet()
        val processedIds = processedShown.map { it.id }.toSet()
        val out = mutableListOf<ShowItem>()
        waitingShown.forEach { out += ShowItem.New(it) }
        processedShown.forEach { a ->
            val b = backlogByArticle[a.id]
            out += ShowItem.Processed(a, b?.publishedAt ?: a.publishedAt ?: a.savedAt, b?.durationS)
        }
        backlog.forEach { b ->
            when {
                b.guid in waitingGuids -> {}
                b.articleId != null && b.articleId in processedIds -> {}
                b.state == "available" -> out += ShowItem.Older(b, archived = false)
                // processed, then archived: still listed so the feed reads whole
                b.state == "processed" -> out += ShowItem.Older(b, archived = true)
                // "waiting" but hidden here (just archived or processed)
                else -> {}
            }
        }
        out.sortedByDescending { it.date ?: Long.MIN_VALUE }
    }

    // Open an article, first capturing the exact order currently on screen so that
    // queued ("play through") playback started from it follows THIS view rather
    // than the global inbox (see Repository.playQueue / nextAfterInView).
    fun openArticle(id: String) {
        val onScreen = when {
            !podcastPane -> rows.map { it.lead }
            showFilter != null -> showItems.mapNotNull { (it as? ShowItem.Processed)?.article }
            podcastList == PodcastList.NEW -> newItems.mapNotNull { (it as? ShowItem.Processed)?.article }
            podcastList == PodcastList.DOWNLOADED -> downloadedShown
            else -> processedTabShown
        }
        repo.playQueue = onScreen.map { it.id }
        onOpenArticle(id)
    }

    fun processWaiting(ep: com.readlater.app.data.WaitingEpisode) {
        val key = "${ep.feedId}/${ep.guid}"
        processing = processing + key
        scope.launch {
            val r = repo.processEpisode(ep)
            processing = processing - key
            r.onSuccess {
                hiddenWaiting = hiddenWaiting + key
                sync(showErrors = false)
                snackbarHostState.showSnackbar("Processing “${ep.title}” — it downloads to the phone when done")
            }.onFailure {
                snackbarHostState.showSnackbar("Couldn't process it: ${it.message ?: "unknown error"}")
            }
        }
    }

    fun archiveWaiting(ep: com.readlater.app.data.WaitingEpisode) {
        val key = "${ep.feedId}/${ep.guid}"
        hiddenWaiting = hiddenWaiting + key
        scope.launch {
            repo.archiveWaitingEpisode(ep).onFailure {
                hiddenWaiting = hiddenWaiting - key
                snackbarHostState.showSnackbar("Couldn't archive it (offline?)")
                return@launch
            }
            val undo = snackbarHostState.showSnackbar(
                "Archived “${ep.title}”", actionLabel = "Undo",
                duration = androidx.compose.material3.SnackbarDuration.Short,
            )
            if (undo == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                repo.archiveWaitingEpisode(ep, undo = true).onSuccess {
                    runCatching { podcasts = repo.fetchPodcasts() }
                    hiddenWaiting = hiddenWaiting - key
                }
            }
        }
    }

    // ---- The selected show's back catalogue (loaded above, with the lists).
    LaunchedEffect(podcastPane, showFilter, backlogReload) {
        val feedId = showFilter
        if (!podcastPane || feedId == null) return@LaunchedEffect
        if (backlogReload == 0 && feedId in backlogs) return@LaunchedEffect
        backlogError = null
        repo.feedBacklog(feedId)
            .onSuccess { backlogs = backlogs + (feedId to it) }
            .onFailure { backlogError = it.message ?: "unknown error" }
    }

    // The show-notes sheet: whichever episode was tapped, if any.
    var notesTarget by remember { mutableStateOf<NotesTarget?>(null) }
    notesTarget?.let { t ->
        EpisodeNotesSheet(
            target = t,
            load = { repo.episodeNotes(t.feedId, t.guid, t.articleId) },
            onDismiss = { notesTarget = null }
        )
    }

    fun processBacklog(feedId: String, ep: com.readlater.app.data.BacklogEpisode) {
        val key = "$feedId/${ep.guid}"
        processing = processing + key
        scope.launch {
            val r = repo.processBacklogEpisode(feedId, ep.guid)
            processing = processing - key
            r.onSuccess {
                backlogs = backlogs + (feedId to backlogs[feedId].orEmpty()
                    .map { if (it.guid == ep.guid) it.copy(state = "processed") else it })
                sync(showErrors = false)
                snackbarHostState.showSnackbar("Processing “${ep.title}” — it downloads to the phone when done")
            }.onFailure {
                snackbarHostState.showSnackbar("Couldn't process it: ${it.message ?: "unknown error"}")
            }
        }
    }

    fun downloadAudio(a: ArticleEntity, quiet: Boolean = false) {
        if (a.id in downloading) return
        downloading = downloading + a.id
        scope.launch {
            val r = repo.downloadEpisodeAudio(a)
            downloading = downloading - a.id
            storedKeys = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { repo.storedEpisodeKeys() }
            if (!quiet) r.onFailure { snackbarHostState.showSnackbar("Download failed: ${it.message ?: "unknown error"}") }
        }
    }

    // Episodes come down to the phone on their own: ones processed here as
    // soon as they sync (processing one is asking for it), and on Wi-Fi any
    // episode that finishes processing. Only in the app that shows podcasts
    // (Hark, or Earmark when Hark isn't installed), so they aren't stored twice.
    LaunchedEffect(articles, autoDownloadHere) {
        if (!autoDownloadHere) return@LaunchedEffect
        repo.episodesToAutoDownload(unmetered = !com.readlater.app.EpisodeDownloadJob.isMetered(context))
            .forEach { downloadAudio(it, quiet = true) }
    }

    // Saved views come from the server; offline we just don't show new ones.
    LaunchedEffect(Unit) {
        runCatching { views = repo.fetchViews() }
    }

    // Playback bar: visible whenever TTS is active, whichever article it's for.
    val ttsState by TtsService.stateFlow.collectAsState()
    val playingArticle by remember(ttsState.articleId) {
        ttsState.articleId?.let { repo.article(it) } ?: flowOf(null)
    }.collectAsState(initial = null)

    // Which episodes are on the phone: on entering the tab, and as playback
    // starts or stops (pressing play downloads an episode).
    LaunchedEffect(podcastPane, ttsState.articleId, ttsState.preparing, syncing) {
        if (!podcastPane) return@LaunchedEffect
        storedKeys = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { repo.storedEpisodeKeys() }
    }

    // Opportunistic sync on first open (silent — the app stays usable offline).
    // Not signed in yet? Borrow the other app's sign-in (Earmark ↔ Hark).
    LaunchedEffect(Unit) {
        val imported = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.readlater.app.AccountProvider.importFromSibling(context, app.settings)
        }
        if (imported) {
            runCatching { podcasts = repo.fetchPodcasts() }
            runCatching { views = repo.fetchViews() }
        }
        if (app.settings.serverUrl.isNotBlank()) {
            sync(showErrors = false)
        }
    }

    // Coming back to the app with the podcasts showing: sync, so episodes
    // that finished meanwhile appear (and download, on Wi-Fi — see above).
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, autoDownloadHere) {
        var started = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event != androidx.lifecycle.Lifecycle.Event.ON_START) return@LifecycleEventObserver
            // The first start is the open above, which syncs already.
            if (started && autoDownloadHere && app.settings.serverUrl.isNotBlank()) sync(showErrors = false)
            started = true
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (sleepOpen) SleepModeDialog(repo = repo, onDismiss = { sleepOpen = false })

    /** Sleep mode's quick swap from the playing bar. */
    var sleepSwapping by remember { mutableStateOf(false) }
    fun sleepSwap() {
        if (sleepSwapping) return
        sleepSwapping = true
        scope.launch {
            nextSleepPick(repo, SleepSource.of(app.settings.sleepSource), setOfNotNull(ttsState.articleId))
                .onSuccess { next ->
                    playSleepPick(context, repo, next, timerMinutes = null).onFailure {
                        snackbarHostState.showSnackbar("Couldn't load “${next.title}”: ${it.message ?: "offline?"}")
                    }
                }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "Couldn't find another article") }
            sleepSwapping = false
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    if (searchActive) {
                        IconButton(onClick = { searchActive = false; searchQuery = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close search")
                        }
                    }
                },
                title = {
                    if (searchActive) {
                        TextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = {
                                Text(
                                    if (podcastApp) "Search episodes" else "Search library",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Text(androidx.compose.ui.res.stringResource(com.readlater.app.R.string.app_name))
                    }
                },
                actions = {
                    if (!searchActive) {
                        IconButton(onClick = { searchActive = true }) {
                            Icon(Icons.Filled.Search, contentDescription = "Search")
                        }
                    }
                    Box {
                        IconButton(onClick = { sortMenuOpen = true }) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Sort")
                        }
                        DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                            SortMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(mode.label) },
                                    leadingIcon = {
                                        if (mode == sortMode) {
                                            Icon(Icons.Filled.Check, contentDescription = null)
                                        }
                                    },
                                    onClick = {
                                        // Re-tapping Random reshuffles.
                                        if (mode == SortMode.RANDOM) shuffleSeed = System.currentTimeMillis()
                                        sortMode = mode
                                        app.settings.listSort = mode.name
                                        sortMenuOpen = false
                                    }
                                )
                            }
                            if (!podcastApp) {
                                // The archive has no chip on the main screen;
                                // it is opened (and left) from here.
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text(chipLabel("Archive", archiveCount)) },
                                    leadingIcon = {
                                        Icon(
                                            if (showArchived) Icons.Filled.Check else Icons.Filled.Archive,
                                            contentDescription = null
                                        )
                                    },
                                    onClick = {
                                        showArchived = !showArchived
                                        showProblems = false; showPodcasts = false; selectedViewId = null
                                        sortMenuOpen = false
                                    }
                                )
                            }
                        }
                    }
                    if (!podcastApp && !searchActive) {
                        IconButton(onClick = { sleepOpen = true }) {
                            Icon(Icons.Filled.Bedtime, contentDescription = "Sleep mode")
                        }
                    }
                    if (!podcastApp && !searchActive) {
                        IconButton(onClick = onPhotoHighlight) {
                            Icon(Icons.Filled.CameraAlt, contentDescription = "Highlight from a photo")
                        }
                    }
                    if (!podcastApp) {
                        IconButton(onClick = onOpenHighlights) {
                            Icon(Icons.Filled.FormatQuote, contentDescription = "Highlights")
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                    if (syncing) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp
                            )
                        }
                    } else {
                        // Manual refresh does the full reconciliation (incl.
                        // deletions); the automatic on-open sync is a delta.
                        IconButton(onClick = { sync(showErrors = true, full = true) }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Sync")
                        }
                    }
                }
            )
        },
        bottomBar = {
            val playingId = ttsState.articleId
            if (playingId != null) {
                Surface(tonalElevation = 6.dp, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { openArticle(playingId) }
                            .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                    ) {
                        Icon(
                            Icons.Filled.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    ttsState.preparing -> "PREPARING AUDIO…"
                                    ttsState.isPlaying -> "NOW PLAYING"
                                    else -> "PAUSED"
                                } + if (ttsState.sleepMode) " · SLEEP MODE" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = playingArticle?.title ?: "Loading…",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (ttsState.preparing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp).padding(end = 4.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        if (ttsState.sleepMode) {
                            IconButton(onClick = { sleepSwap() }, enabled = !sleepSwapping) {
                                Icon(Icons.Filled.Shuffle, contentDescription = "Different article")
                            }
                        }
                        IconButton(onClick = {
                            sendTts(context, if (ttsState.isPlaying) TtsService.ACTION_PAUSE else TtsService.ACTION_RESUME)
                        }) {
                            Icon(
                                if (ttsState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = "Play or pause"
                            )
                        }
                        IconButton(onClick = { sendTts(context, TtsService.ACTION_STOP) }) {
                            Icon(Icons.Filled.Close, contentDescription = "Stop and dismiss")
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Update banner — checks the server's latest build on open.
            var latest by remember { mutableStateOf<Pair<String, Int>?>(null) }
            var updateDismissed by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { latest = app.apiClient.latestAppVersion() }
            val newer = latest?.second ?: 0
            if (newer > com.readlater.app.BuildConfig.VERSION_CODE && !updateDismissed) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            android.net.Uri.parse(app.settings.apkDownloadUrl())
                                        )
                                    )
                                }
                            }
                            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)
                    ) {
                        Icon(
                            Icons.Filled.SystemUpdate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "Update available — v${latest?.first} · tap to download",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { updateDismissed = true }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Dismiss",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
            if (!podcastApp) Row(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !showArchived && !showProblems && !onPodcasts && selectedView == null,
                    onClick = { showArchived = false; showProblems = false; showPodcasts = false; selectedViewId = null },
                    label = { Text(chipLabel("Inbox", inboxCount), maxLines = 1) }
                )
                // Hidden until there is something in it — an empty Problems tab
                // is a chip asking about a problem you don't have.
                if ((problemCount ?: 0) > 0 || showProblems) {
                    FilterChip(
                        selected = showProblems && selectedView == null,
                        onClick = { showProblems = true; showArchived = false; showPodcasts = false; selectedViewId = null },
                        label = { Text(chipLabel("Problems", problemCount), maxLines = 1) }
                    )
                }
                views.forEach { v ->
                    FilterChip(
                        selected = selectedView?.id == v.id,
                        onClick = {
                            showProblems = false
                            selectedViewId = if (selectedViewId == v.id) null else v.id
                        },
                        label = { Text(chipLabel(v.name, viewCounts[v.id]), maxLines = 1) }
                    )
                }
                FilterChip(
                    selected = false,
                    onClick = { showViewsDialog = true },
                    label = { Text("View") },
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = "New view", modifier = Modifier.size(18.dp)) }
                )
            }

            if (showViewsDialog) {
                ViewsDialog(
                    views = views,
                    topDomains = topDomains,
                    onDismiss = { showViewsDialog = false },
                    onCreate = { name, view ->
                        scope.launch {
                            runCatching { repo.createView(name, view) }
                                .onSuccess { created ->
                                    runCatching { views = repo.fetchViews() }
                                    selectedViewId = created.id
                                    showArchived = false
                                    showViewsDialog = false
                                }
                                .onFailure { scope.launch { snackbarHostState.showSnackbar("Couldn't create view (offline?)") } }
                        }
                    },
                    onDelete = { v ->
                        scope.launch {
                            runCatching { repo.deleteView(v.id) }
                            if (selectedViewId == v.id) selectedViewId = null
                            runCatching { views = repo.fetchViews() }
                        }
                    }
                )
            }

            if (podcastPane && showGrid) {
                androidx.activity.compose.BackHandler { showGrid = false }
                ShowGrid(showsOrdered, newCounts, showFilter) { showFilter = it; showGrid = false }
            } else if (podcastPane) {
                val shows = podcasts?.shows.orEmpty()
                val showById = remember(shows) { shows.associateBy { it.id } }
                // The lists across all shows use the show's artwork; only an
                // episode of no subscribed show falls back to its own.
                fun showArt(a: ArticleEntity): String? = showById[showOf(a)]?.imageUrl ?: a.imageUrl
                if (shows.isNotEmpty()) {
                    ShowStrip(showsOrdered, newCounts, showFilter, onOpenGrid = { showGrid = true }) { showFilter = it }
                }
                val selShow = showById[showFilter]
                // A picked show has one combined list, so the chips are for All only.
                if (selShow == null) Row(
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PodcastList.entries.forEach { l ->
                        val n = when (l) {
                            PodcastList.NEW -> newItems.size
                            PodcastList.PROCESSED -> processedTabShown.size
                            PodcastList.DOWNLOADED -> downloadedShown.size
                        }
                        FilterChip(
                            selected = podcastList == l,
                            onClick = { podcastListName = l.name },
                            label = { Text(chipLabel(l.label, n), maxLines = 1) }
                        )
                    }
                }
                if (selShow != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(selShow.title, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text(
                                if (selShow.autoProcess) "New episodes are processed automatically"
                                else "New episodes wait under New for you to pick",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = selShow.autoProcess,
                            onCheckedChange = { on ->
                                scope.launch {
                                    runCatching { app.apiClient.setFeedAutoProcess(selShow.id, on) }
                                        .onSuccess {
                                            podcasts = podcasts?.let { d ->
                                                d.copy(shows = d.shows.map { if (it.id == selShow.id) it.copy(autoProcess = on) else it })
                                            }
                                        }
                                        .onFailure { snackbarHostState.showSnackbar("Couldn't change that (offline?)") }
                                }
                            }
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(top = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )

                if (selShow != null) {
                    val feedId = selShow.id
                    val backlogLoaded = feedId in backlogs
                    if (showItems.isEmpty() && backlogLoaded) {
                        PodcastEmptyNote("No episodes", "The show's feed lists no episodes right now.")
                    } else LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                        itemsIndexed(showItems, key = { _, it -> it.key }) { i, item ->
                            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            when (item) {
                                is ShowItem.New -> {
                                    val ep = item.ep
                                    val busy = "${ep.feedId}/${ep.guid}" in processing
                                    ShowEpisodeRow(
                                        title = ep.title,
                                        imageUrl = ep.imageUrl ?: selShow.imageUrl,
                                        meta = episodeMeta(ep.publishedAt, ep.durationS),
                                        status = EpisodeStatus.NEW,
                                        onClick = {
                                            notesTarget = NotesTarget(
                                                feedId = ep.feedId, guid = ep.guid, articleId = null,
                                                title = ep.title, showTitle = selShow.title,
                                                imageUrl = ep.imageUrl ?: selShow.imageUrl,
                                                meta = episodeMeta(ep.publishedAt, ep.durationS),
                                                actionLabel = "Process",
                                                onAction = { notesTarget = null; processWaiting(ep) }
                                            )
                                        },
                                    ) {
                                        ProcessButton(busy) { processWaiting(ep) }
                                        ArchiveWaitingButton(enabled = !busy) { archiveWaiting(ep) }
                                    }
                                }
                                is ShowItem.Older -> {
                                    val ep = item.ep
                                    val busy = "$feedId/${ep.guid}" in processing
                                    val meta = episodeMeta(ep.publishedAt, ep.durationS)
                                    ShowEpisodeRow(
                                        title = ep.title,
                                        imageUrl = ep.imageUrl ?: selShow.imageUrl,
                                        meta = if (item.archived) listOf(meta, "Archived").filter { it.isNotBlank() }.joinToString(" · ") else meta,
                                        status = if (item.archived) EpisodeStatus.PROCESSED else EpisodeStatus.OLDER,
                                        dim = item.archived,
                                        onClick = {
                                            notesTarget = NotesTarget(
                                                feedId = feedId, guid = ep.guid, articleId = null,
                                                title = ep.title, showTitle = selShow.title,
                                                imageUrl = ep.imageUrl ?: selShow.imageUrl,
                                                meta = meta,
                                                actionLabel = if (item.archived) null else "Process",
                                                onAction = { notesTarget = null; processBacklog(feedId, ep) }
                                            )
                                        },
                                    ) {
                                        if (!item.archived) ProcessButton(busy) { processBacklog(feedId, ep) }
                                    }
                                }
                                is ShowItem.Processed -> {
                                    val article = item.article
                                    val stored = repo.isEpisodeStored(storedKeys, article)
                                    val transcribing = article.excerpt == "Transcribing…"
                                    ShowEpisodeRow(
                                        title = article.title.ifBlank { article.url },
                                        imageUrl = article.imageUrl ?: selShow.imageUrl,
                                        meta = listOf(
                                            episodeMeta(item.date, item.durationS),
                                            listenedLabel(article),
                                        ).filter { it.isNotBlank() }.joinToString(" · "),
                                        status = when {
                                            transcribing -> EpisodeStatus.TRANSCRIBING
                                            stored -> EpisodeStatus.DOWNLOADED
                                            else -> EpisodeStatus.PROCESSED
                                        },
                                        onClick = { openArticle(article.id) },
                                    ) {
                                        if (article.id in downloading) {
                                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                            }
                                        }
                                        ProcessedEpisodeMenu(
                                            stored = stored,
                                            canDownload = article.audioUrl != null && article.id !in downloading,
                                            onNotes = {
                                                notesTarget = NotesTarget(
                                                    feedId = feedId, guid = null, articleId = article.id,
                                                    title = article.title, showTitle = selShow.title,
                                                    imageUrl = article.imageUrl ?: selShow.imageUrl,
                                                    meta = "",
                                                    actionLabel = "Open transcript",
                                                    onAction = { notesTarget = null; openArticle(article.id) }
                                                )
                                            },
                                            onDownload = { downloadAudio(article) },
                                            onRemoveDownload = {
                                                repo.removeEpisodeAudio(article)
                                                storedKeys = repo.storedEpisodeKeys()
                                            },
                                            onArchive = { repo.toggleArchive(article) },
                                            onDelete = { repo.deleteArticle(article) },
                                        )
                                    }
                                }
                            }
                        }
                        // The back catalogue comes from the feed, so it can lag or fail.
                        if (!backlogLoaded) item(key = "backlog-status") {
                            if (backlogError != null) Column(
                                Modifier.fillMaxWidth().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("Couldn't read older episodes from the feed", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    backlogError.orEmpty(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                androidx.compose.material3.TextButton(onClick = { backlogReload++ }) { Text("Try again") }
                            } else Box(
                                Modifier.fillMaxWidth().padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) { CircularProgressIndicator(Modifier.size(28.dp)) }
                        }
                    }
                } else if (podcastList == PodcastList.NEW) {
                    if (newItems.isEmpty()) {
                        PodcastEmptyNote(
                            "Nothing new",
                            if (shows.isEmpty()) "Subscribe to a show's feed in Settings."
                            else "New episodes from your shows appear here, and stay until you archive them."
                        )
                    } else {
                        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                            itemsIndexed(newItems, key = { _, it -> it.key }) { i, item ->
                                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                if (item is ShowItem.Processed) {
                                    val article = item.article
                                    val show = showById[showOf(article)]
                                    val stored = repo.isEpisodeStored(storedKeys, article)
                                    ProcessedInNewRow(
                                        title = article.title.ifBlank { article.url },
                                        showTitle = show?.title ?: article.siteName.orEmpty(),
                                        imageUrl = showArt(article),
                                        meta = listOf(episodeMeta(item.date, null), listenedLabel(article))
                                            .filter { it.isNotBlank() }.joinToString(" · "),
                                        badge = EpisodeBadge(
                                            transcribing = article.excerpt == "Transcribing…",
                                            downloaded = stored,
                                            downloading = article.id in downloading
                                        ),
                                        onOpen = { openArticle(article.id) },
                                    ) {
                                        ProcessedEpisodeMenu(
                                            stored = stored,
                                            canDownload = article.audioUrl != null && article.id !in downloading,
                                            // Notes come from the feed, so only for an episode that did.
                                            onNotes = podcasts?.episodeShow?.get(article.id)?.let { feedId ->
                                                {
                                                    notesTarget = NotesTarget(
                                                        feedId = feedId, guid = null, articleId = article.id,
                                                        title = article.title, showTitle = show?.title,
                                                        imageUrl = article.imageUrl ?: show?.imageUrl,
                                                        meta = "",
                                                        actionLabel = "Open transcript",
                                                        onAction = { notesTarget = null; openArticle(article.id) }
                                                    )
                                                }
                                            },
                                            onDownload = { downloadAudio(article) },
                                            onRemoveDownload = {
                                                repo.removeEpisodeAudio(article)
                                                storedKeys = repo.storedEpisodeKeys()
                                            },
                                            onArchive = { repo.toggleArchive(article) },
                                            onDelete = { repo.deleteArticle(article) },
                                        )
                                    }
                                } else if (item is ShowItem.New) {
                                    val ep = item.ep
                                    WaitingEpisodeRow(
                                        ep = ep,
                                        show = showById[ep.feedId],
                                        busy = "${ep.feedId}/${ep.guid}" in processing,
                                        onProcess = { processWaiting(ep) },
                                        onArchive = { archiveWaiting(ep) },
                                        onOpen = {
                                            val show = showById[ep.feedId]
                                            notesTarget = NotesTarget(
                                                feedId = ep.feedId, guid = ep.guid, articleId = null,
                                                title = ep.title, showTitle = show?.title,
                                                imageUrl = ep.imageUrl ?: show?.imageUrl,
                                                meta = episodeMeta(ep.publishedAt, ep.durationS),
                                                actionLabel = "Process",
                                                onAction = { notesTarget = null; processWaiting(ep) }
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val list = if (podcastList == PodcastList.DOWNLOADED) downloadedShown else processedTabShown
                    if (list.isEmpty()) {
                        PodcastEmptyNote(
                            if (podcastList == PodcastList.DOWNLOADED) "Nothing downloaded" else "No processed episodes",
                            if (podcastList == PodcastList.DOWNLOADED)
                                "Download an episode from its ⋮ menu, or press play on Wi-Fi."
                            else "Process an episode from New, or share one here from your podcast player."
                        )
                    } else {
                        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                            itemsIndexed(list, key = { _, a -> a.id }) { i, article ->
                                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                val stored = repo.isEpisodeStored(storedKeys, article)
                                ArticleCard(
                                    article = article.copy(imageUrl = showArt(article)), // for display only
                                    onOpen = { openArticle(article.id) },
                                    onToggleArchive = { repo.toggleArchive(article) },
                                    onToggleFavorite = { repo.toggleFavorite(article) },
                                    onDelete = { repo.deleteArticle(article) },
                                    shareItems = { close -> ShareMenuItems(article, repo, scope, snackbarHostState, close) },
                                    episode = EpisodeBadge(
                                        transcribing = article.excerpt == "Transcribing…",
                                        downloaded = stored,
                                        downloading = article.id in downloading
                                    ),
                                    extraItems = { close ->
                                        val feedId = podcasts?.episodeShow?.get(article.id)
                                        if (feedId != null) {
                                            DropdownMenuItem(
                                                text = { Text("Show notes") },
                                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Notes, null) },
                                                onClick = {
                                                    close()
                                                    notesTarget = NotesTarget(
                                                        feedId = feedId, guid = null, articleId = article.id,
                                                        title = article.title, showTitle = showById[feedId]?.title,
                                                        imageUrl = article.imageUrl ?: showById[feedId]?.imageUrl,
                                                        meta = "",
                                                        actionLabel = "Open transcript",
                                                        onAction = { notesTarget = null; openArticle(article.id) }
                                                    )
                                                }
                                            )
                                        }
                                        if (stored) {
                                            DropdownMenuItem(
                                                text = { Text("Remove download") },
                                                leadingIcon = { Icon(Icons.Filled.FileDownloadOff, null) },
                                                onClick = {
                                                    close()
                                                    repo.removeEpisodeAudio(article)
                                                    storedKeys = repo.storedEpisodeKeys()
                                                }
                                            )
                                        } else if (article.audioUrl != null && article.id !in downloading) {
                                            DropdownMenuItem(
                                                text = { Text("Download episode") },
                                                leadingIcon = { Icon(Icons.Filled.Download, null) },
                                                onClick = { close(); downloadAudio(article) }
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            } else if (articles.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = when {
                                showArchived -> "No archived articles"
                                onPodcasts -> "No podcast episodes"
                                else -> "Your inbox is empty"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(
                            text = if (onPodcasts)
                                "Share an episode here from your podcast player, or subscribe " +
                                    "to a feed in Settings."
                            else "Save articles with the ReadLater Firefox extension, " +
                                "then tap refresh to sync them here.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                    itemsIndexed(rows, key = { _, r -> r.key }) { i, row ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        if (row is ListRow.BookRow) {
                            BookCard(
                                row = row,
                                onOpen = { onOpenBook(row.book.id) },
                                onOpenLead = { openArticle(row.lead.id) },
                                onArchiveAll = { repo.archiveBook(row.book, !row.lead.archived) }
                            )
                            return@itemsIndexed
                        }
                        val article = row.lead
                        ArticleCard(
                            article = article,
                            onOpen = { openArticle(article.id) },
                            onToggleArchive = { repo.toggleArchive(article) },
                            onToggleFavorite = { repo.toggleFavorite(article) },
                            onDelete = { repo.deleteArticle(article) },
                            shareItems = { close -> ShareMenuItems(article, repo, scope, snackbarHostState, close) },
                            archivedDate = showArchived && !showProblems && selectedView == null && !searchActive
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastEmptyNote(title: String, body: String) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.size(8.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** A list row: an article, or a book standing in for its chapters. */
private sealed interface ListRow {
    val key: String
    /** The article this row opens (a book's first chapter on this tab). */
    val lead: ArticleEntity

    data class ArticleRow(override val lead: ArticleEntity) : ListRow {
        override val key get() = lead.id
    }

    data class BookRow(val book: Book, override val lead: ArticleEntity, val onTab: Int) : ListRow {
        override val key get() = "book:" + book.id
    }
}

/** Fold each book's chapters in [articles] into one row, placed where its
 *  first-listed chapter falls and led by its earliest chapter in reading order. */
private fun groupBooks(articles: List<ArticleEntity>, books: List<Book>): List<ListRow> {
    if (books.isEmpty()) return articles.map { ListRow.ArticleRow(it) }
    val bookOf = HashMap<String, Book>()
    books.forEach { b -> b.chapters.forEach { bookOf[it] = b } }
    val members = articles.filter { it.id in bookOf }.groupBy { bookOf.getValue(it.id).id }
    val seen = HashSet<String>()
    val out = ArrayList<ListRow>(articles.size)
    for (a in articles) {
        val b = bookOf[a.id]
        if (b == null) { out += ListRow.ArticleRow(a); continue }
        if (!seen.add(b.id)) continue
        val mine = members[b.id].orEmpty()
        val lead = mine.minByOrNull { b.chapters.indexOf(it.id) } ?: a
        out += ListRow.BookRow(b, lead, mine.size)
    }
    return out
}

@Composable
private fun BookCard(row: ListRow.BookRow, onOpen: () -> Unit, onOpenLead: () -> Unit, onArchiveAll: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    val total = row.book.chapters.size
    val lead = row.lead
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "BOOK · $total CHAPTER${if (total == 1) "" else "S"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                letterSpacing = 0.6.sp,
                modifier = Modifier.weight(1f)
            )
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Filled.MoreVert, contentDescription = "More actions",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(if (lead.archived) "Unarchive book" else "Archive book") },
                        leadingIcon = {
                            Icon(
                                if (lead.archived) Icons.Filled.Undo else Icons.Filled.Archive,
                                null,
                                tint = archiveTint(lead.archived)
                            )
                        },
                        onClick = { menuOpen = false; onArchiveAll() }
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = row.book.title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(4.dp))
        val n = row.book.chapters.indexOf(lead.id) + 1
        Text(
            text = (if (lead.archived) "Chapter $n" else "Up next: chapter $n") + " · " + lead.title.ifBlank { lead.url },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable(onClick = onOpenLead)
        )
        if (row.onTab < total) {
            Text(
                text = "${row.onTab} of $total on this tab",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Uppercase source label like Readwise (domain / EMAIL / PDF). */
// Newsletters have no host to show (email:<id>, mailto:reader-forwarded-email/…),
// so the server works out which publication they came from and puts it in
// siteName. Prefer that over a bare "EMAIL", which says nothing.
private fun sourceLabel(article: ArticleEntity): String = when {
    article.url.startsWith("pdf:") -> "PDF"
    else -> runCatching { Uri.parse(article.url).host }.getOrNull()
        ?.removePrefix("www.")?.uppercase()
        ?: article.siteName?.uppercase()
        ?: if (article.url.startsWith("email:") || article.url.startsWith("mailto:")) "EMAIL" else ""
}

private val cardDateFmt = java.text.SimpleDateFormat("MMM d", java.util.Locale.US)
private val cardDateYearFmt = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.US)
private fun cardDate(ms: Long): String {
    if (ms <= 0) return ""
    val cal = java.util.Calendar.getInstance()
    val thisYear = cal.get(java.util.Calendar.YEAR)
    cal.timeInMillis = ms
    return (if (cal.get(java.util.Calendar.YEAR) == thisYear) cardDateFmt else cardDateYearFmt).format(java.util.Date(ms))
}

/** Byline · reading time / progress, Readwise-style footer. */
private fun cardFooter(article: ArticleEntity): String {
    val parts = mutableListOf<String>()
    article.byline?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
    if (article.readParagraph > 0 && article.paragraphCount > 0) {
        val frac = ((article.readParagraph + 1).toFloat() / article.paragraphCount).coerceIn(0.01f, 1f)
        val left = readingMinutes((article.wordCount * (1 - frac)).toInt())
        parts.add("${(frac * 100).roundToInt()}%" + if (left > 0 && frac < 1f) " · $left min left" else "")
    } else {
        val minutes = readingMinutes(article.wordCount)
        if (minutes > 0) parts.add("$minutes min")
    }
    return parts.joinToString(" · ")
}

@Composable
private fun ArticleCard(
    article: ArticleEntity,
    onOpen: () -> Unit,
    onToggleArchive: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit,
    shareItems: @Composable (closeMenu: () -> Unit) -> Unit,
    /** On the Podcasts tab: processed / downloaded, shown under the title. */
    episode: EpisodeBadge? = null,
    /** Menu entries of its own (an episode's download / remove). */
    extraItems: (@Composable (closeMenu: () -> Unit) -> Unit)? = null,
    /** On the Archive list, ordered by when things were archived: say so. */
    archivedDate: Boolean = false
) {
    var menuOpen by remember { mutableStateOf(false) }
    val unread = article.readParagraph == 0 && article.ttsParagraph == 0

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        // source (uppercase domain) + overflow menu
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = sourceLabel(article),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 0.6.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Filled.MoreVert, contentDescription = "More actions",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(if (article.archived) "Unarchive" else "Archive") },
                        leadingIcon = {
                            Icon(
                                if (article.archived) Icons.Filled.Undo else Icons.Filled.Archive,
                                null,
                                tint = archiveTint(article.archived)
                            )
                        },
                        onClick = { menuOpen = false; onToggleArchive() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (article.favorite) "Unfavorite" else "Favorite") },
                        leadingIcon = { Icon(if (article.favorite) Icons.Filled.Star else Icons.Filled.StarBorder, null) },
                        onClick = { menuOpen = false; onToggleFavorite() }
                    )
                    extraItems?.invoke { menuOpen = false }
                    shareItems { menuOpen = false }
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        leadingIcon = { Icon(Icons.Filled.Delete, null) },
                        onClick = { menuOpen = false; onDelete() }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(3.dp))

        Row(verticalAlignment = Alignment.Top) {
            Column(modifier = Modifier.weight(1f)) {
                // title (bold), with an unread dot and a favorite star
                Row(verticalAlignment = Alignment.Top) {
                    if (unread) {
                        Box(
                            modifier = Modifier
                                .padding(top = 8.dp, end = 8.dp)
                                .size(8.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                        )
                    }
                    Text(
                        text = article.title.ifBlank { article.url },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (article.favorite) {
                        Icon(
                            Icons.Filled.Star, contentDescription = "Favorite",
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(start = 6.dp, top = 3.dp).size(16.dp)
                        )
                    }
                }

                // Why this one is flagged as a bad save, wherever it turns up.
                if (article.problem) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "⚠ " + (article.problemDetail ?: "This didn't save properly"),
                        style = MaterialTheme.typography.labelMedium,
                        color = problemTint(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (episode != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    EpisodeBadgeRow(episode)
                }

                // date · excerpt
                val date = article.archivedAt?.takeIf { archivedDate }
                    ?.let { "Archived ${cardDate(it)}" }
                    ?: cardDate(article.savedAt)
                val excerpt = article.excerpt?.takeIf {
                    it.isNotBlank() && it != "Fetching…" && !(episode != null && it == "Transcribing…")
                }
                if (date.isNotBlank() || excerpt != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = listOfNotNull(date.ifBlank { null }, excerpt).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // thumbnail (og:image), Readwise-style
            article.imageUrl?.takeIf { it.isNotBlank() }?.let { img ->
                Spacer(modifier = Modifier.width(12.dp))
                coil.compose.AsyncImage(
                    model = img,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier
                        .size(84.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
            }
        }

        // byline · reading time / progress
        val footer = cardFooter(article)
        if (footer.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = footer,
                style = MaterialTheme.typography.labelMedium,
                color = if (article.readParagraph > 0) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Create a saved view (filter set) and manage existing ones. */
@Composable
private fun ViewsDialog(
    views: List<RemoteView>,
    topDomains: List<String>,
    onDismiss: () -> Unit,
    onCreate: (String, RemoteView) -> Unit,
    onDelete: (RemoteView) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var minWords by remember { mutableStateOf("") }
    var maxWords by remember { mutableStateOf("") }
    var highlighted by remember { mutableStateOf(false) }
    var includeArchived by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saved views") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (views.isNotEmpty()) {
                    Text("Your views", style = MaterialTheme.typography.labelLarge)
                    views.forEach { v ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(v.name, modifier = Modifier.weight(1f))
                            IconButton(onClick = { onDelete(v) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "Delete view")
                            }
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                }
                Text("New view", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = domain, onValueChange = { domain = it },
                    label = { Text("Publisher / domain") }, placeholder = { Text("e.g. slate.com") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                if (topDomains.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        topDomains.forEach { d ->
                            AssistChip(onClick = { domain = d }, label = { Text(d) })
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minWords, onValueChange = { s -> minWords = s.filter { it.isDigit() } },
                        label = { Text("Min words") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxWords, onValueChange = { s -> maxWords = s.filter { it.isDigit() } },
                        label = { Text("Max words") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    Switch(checked = highlighted, onCheckedChange = { highlighted = it })
                    Spacer(modifier = Modifier.width(8.dp)); Text("Only highlighted")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = includeArchived, onCheckedChange = { includeArchived = it })
                    Spacer(modifier = Modifier.width(8.dp)); Text("Include archived")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    onCreate(
                        name.trim(),
                        RemoteView(
                            id = "", name = name.trim(), q = "",
                            domain = domain.trim().removePrefix("www."),
                            highlighted = highlighted,
                            minWords = minWords.toIntOrNull() ?: 0,
                            maxWords = maxWords.toIntOrNull() ?: 0,
                            minHighlights = 0,
                            includeArchived = includeArchived
                        )
                    )
                }
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/**
 * Order key for [SortMode.RANDOM]. The position of an article is a hash of
 * (seed, id), so it does not move when anything else in the list changes.
 *
 * `shuffled(Random(seed))` derives the permutation from the list itself, so ANY
 * change to the list re-derived a completely different order — a sync, an
 * archive, or the TTS service writing a listening position, which happens
 * continuously while you listen. That is why Random still looked unstable after
 * the seed was made sticky, and why queued playback stopped after an article or
 * two: the queue is re-captured from the on-screen order, and the article now
 * playing had been thrown to the end of it. Mirrors the server's
 * shuffle(seed, id) SQL, so both clients shuffle the same way.
 */
private fun randomOrderKey(seed: Long, id: String): Long {
    var h = -3750763034362895579L xor seed // FNV-1a 64-bit offset basis, seeded
    for (ch in id) {
        h = h xor ch.code.toLong()
        h *= 1099511628211L // FNV-1a 64-bit prime
    }
    return h
}


/** An entry in one show's combined episode list. */
private sealed class ShowItem {
    abstract val key: String
    abstract val date: Long?

    class New(val ep: com.readlater.app.data.WaitingEpisode) : ShowItem() {
        override val key get() = "w:${ep.feedId}/${ep.guid}"
        override val date get() = ep.publishedAt ?: ep.seenAt
    }

    class Processed(val article: ArticleEntity, override val date: Long?, val durationS: Int?) : ShowItem() {
        override val key get() = "a:${article.id}"
    }

    /** From the feed's back catalogue: not processed, or processed and since archived. */
    class Older(val ep: com.readlater.app.data.BacklogEpisode, val archived: Boolean) : ShowItem() {
        override val key get() = "b:${ep.guid}"
        override val date get() = ep.publishedAt
    }
}

/** "40% listened" / "Finished" / "" (not started). */
private fun listenedLabel(article: ArticleEntity): String {
    val pos = maxOf(article.ttsParagraph, article.readParagraph)
    if (pos <= 0 || article.paragraphCount <= 0) return ""
    val frac = ((pos + 1).toFloat() / article.paragraphCount).coerceIn(0f, 1f)
    return if (frac >= 0.98f) "Finished" else "${(frac * 100).roundToInt()}% listened"
}

/** The ⋮ menu of a processed episode in a show's combined list. */
@Composable
private fun ProcessedEpisodeMenu(
    stored: Boolean,
    canDownload: Boolean,
    onNotes: (() -> Unit)?,
    onDownload: () -> Unit,
    onRemoveDownload: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "More actions",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (onNotes != null) DropdownMenuItem(
                text = { Text("Show notes") },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Notes, null) },
                onClick = { open = false; onNotes() }
            )
            if (stored) {
                DropdownMenuItem(
                    text = { Text("Remove download") },
                    leadingIcon = { Icon(Icons.Filled.FileDownloadOff, null) },
                    onClick = { open = false; onRemoveDownload() }
                )
            } else if (canDownload) {
                DropdownMenuItem(
                    text = { Text("Download episode") },
                    leadingIcon = { Icon(Icons.Filled.Download, null) },
                    onClick = { open = false; onDownload() }
                )
            }
            DropdownMenuItem(
                text = { Text("Archive") },
                leadingIcon = { Icon(Icons.Filled.Archive, null) },
                onClick = { open = false; onArchive() }
            )
            DropdownMenuItem(
                text = { Text("Delete") },
                leadingIcon = { Icon(Icons.Filled.Delete, null) },
                onClick = { open = false; onDelete() }
            )
        }
    }
}
