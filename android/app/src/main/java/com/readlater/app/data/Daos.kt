package com.readlater.app.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ArticleDao {

    // List flows deliberately DON'T load the (large) html column — the list and
    // view filters never use it, and loading every inbox body (tens of MB) is
    // what made selecting a view slow. The reader fetches html separately by id.
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles " +
            // Flagged saves are kept out of the INBOX only: once you have archived
            // one it is filed away like anything else, and hiding it there too
            // would leave it in no list at all.
            "WHERE archived = :archived AND (problem = 0 OR :archived = 1) ORDER BY savedAt DESC"
    )
    fun articlesByArchived(archived: Boolean): Flow<List<ArticleEntity>>

    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles ORDER BY savedAt DESC"
    )
    fun allArticlesFlow(): Flow<List<ArticleEntity>>

    /**
     * One-shot version of [allArticlesFlow], for counting how many articles each
     * saved view holds. A *flow* over the whole library would keep tens of
     * thousands of rows live behind the inbox — which only needs a few hundred —
     * so the counts are computed once in the background instead, and are allowed
     * to lag a little rather than slow the list down.
     */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles"
    )
    suspend fun allArticlesOnce(): List<ArticleEntity>

    /** One-shot inbox rows (no bodies), for the episode auto-download pass. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles " +
            "WHERE archived = 0 AND problem = 0"
    )
    suspend fun inboxOnce(): List<ArticleEntity>

    /** Saves that didn't really work (a 403, a consent wall, a page that never
     *  parsed) — flagged by the server, kept out of the lists above. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles " +
            "WHERE problem = 1 AND archived = 0 ORDER BY savedAt DESC"
    )
    fun problemArticles(): Flow<List<ArticleEntity>>

    /** Sleep mode's pick: a random archived article of at least [minWords]
     *  that a voice can read — not a podcast episode (it would play its own
     *  audio), not a flagged save, not a highlights-only stub. Metadata only;
     *  the body is fetched once the pick is confirmed. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles " +
            "WHERE archived = 1 AND problem = 0 AND audioUrl IS NULL AND url NOT LIKE 'audio:%' " +
            "AND wordCount >= :minWords " +
            "AND (source IS NULL OR source NOT IN ('kindle', 'browser-highlight')) " +
            "AND id NOT IN (:exclude) ORDER BY RANDOM() LIMIT 1"
    )
    suspend fun randomLongArchived(minWords: Int, exclude: List<String>): ArticleEntity?

    /** The same pick from the inbox. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles " +
            "WHERE archived = 0 AND problem = 0 AND audioUrl IS NULL AND url NOT LIKE 'audio:%' " +
            "AND wordCount >= :minWords " +
            "AND (source IS NULL OR source NOT IN ('kindle', 'browser-highlight')) " +
            "AND id NOT IN (:exclude) ORDER BY RANDOM() LIMIT 1"
    )
    suspend fun randomLongInbox(minWords: Int, exclude: List<String>): ArticleEntity?

    @Query("SELECT * FROM articles WHERE id = :id")
    fun articleFlow(id: String): Flow<ArticleEntity?>

    @Query("SELECT * FROM articles WHERE id = :id")
    suspend fun getById(id: String): ArticleEntity?

    /** Next inbox article after the given one, in newest-first (list) order.
     *  Without [podcasts], episodes are skipped (Earmark doesn't list them). */
    @Query(
        "SELECT * FROM articles WHERE archived = 0 AND html IS NOT NULL AND " +
            "(:podcasts OR (audioUrl IS NULL AND url NOT LIKE 'audio:%')) AND " +
            "(savedAt < :savedAt OR (savedAt = :savedAt AND id > :id)) " +
            "ORDER BY savedAt DESC, id ASC LIMIT 1"
    )
    suspend fun nextInboxAfter(savedAt: Long, id: String, podcasts: Boolean): ArticleEntity?

    @Query("SELECT * FROM articles")
    suspend fun getAll(): List<ArticleEntity>

    /** Just enough to decide whether a stored episode is still wanted. A whole
     *  ArticleEntity here would drag the article's html along with it. A file
     *  is named by its audio hash (`audio:` url) or, from a feed, the
     *  article's id — so either matches. */
    @Query("SELECT id, archived FROM articles WHERE url = :key OR id = :key LIMIT 1")
    suspend fun stateByUrl(key: String): ArticleState?

    @Query("SELECT * FROM articles WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<ArticleEntity>

    /** A book's chapters (any order — the caller sorts), without their bodies. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles WHERE id IN (:ids)"
    )
    fun byIdsFlow(ids: List<String>): Flow<List<ArticleEntity>>

    /** Listing rows (no bodies) for these ids, in any order. */
    @Query(
        "SELECT id, url, title, byline, siteName, excerpt, NULL AS html, savedAt, updatedAt, " +
            "archived, favorite, readParagraph, dirty, wordCount, paragraphCount, ttsParagraph, " +
            "imageUrl, publishedAt, problem, problemDetail, audioUrl FROM articles WHERE id IN (:ids)"
    )
    suspend fun listingsByIds(ids: List<String>): List<ArticleEntity>

    @Query("SELECT * FROM articles WHERE dirty = 1")
    suspend fun getDirty(): List<ArticleEntity>

    @Upsert
    suspend fun upsert(article: ArticleEntity)

    /** One transaction for the whole batch — vastly faster than row-by-row. */
    @Upsert
    suspend fun upsertAll(articles: List<ArticleEntity>)

    /**
     * Clear the dirty flag only if the row still holds exactly what we pushed.
     * Playback advances the listening position from another coroutine while a
     * PATCH is in flight; clearing unconditionally would drop that newer value
     * on the floor — it would never be pushed, and the next pull would
     * overwrite it with the older server copy.
     */
    @Query(
        "UPDATE articles SET dirty = 0 WHERE id = :id AND readParagraph = :readParagraph " +
            "AND ttsParagraph = :ttsParagraph AND archived = :archived AND favorite = :favorite"
    )
    suspend fun clearDirtyIfUnchanged(
        id: String,
        readParagraph: Int,
        ttsParagraph: Int,
        archived: Boolean,
        favorite: Boolean
    )

    @Query("UPDATE articles SET html = :html, paragraphCount = :paragraphCount WHERE id = :id")
    suspend fun setHtml(id: String, html: String?, paragraphCount: Int)

    @Query("UPDATE articles SET archived = :archived, archivedAt = :archivedAt, dirty = 1 WHERE id = :id")
    suspend fun setArchived(id: String, archived: Boolean, archivedAt: Long?)

    @Query("UPDATE articles SET favorite = :favorite, dirty = 1 WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)

    @Query("UPDATE articles SET readParagraph = :paragraph, dirty = 1 WHERE id = :id")
    suspend fun setReadParagraph(id: String, paragraph: Int)

    @Query("UPDATE articles SET ttsParagraph = :paragraph, dirty = 1 WHERE id = :id")
    suspend fun setTtsParagraph(id: String, paragraph: Int)

    @Query("DELETE FROM articles WHERE id = :id")
    suspend fun deleteById(id: String)
}

data class HighlightCount(val articleId: String, val n: Int)

@Dao
interface HighlightDao {

    @Query("SELECT * FROM highlights WHERE articleId = :articleId ORDER BY createdAt ASC")
    fun byArticle(articleId: String): Flow<List<HighlightEntity>>

    @Query("SELECT * FROM highlights WHERE articleId = :articleId")
    suspend fun byArticleOnce(articleId: String): List<HighlightEntity>

    @Query("SELECT articleId, COUNT(*) AS n FROM highlights GROUP BY articleId")
    fun countsByArticle(): Flow<List<HighlightCount>>

    /** One-shot counts, for the background view-count pass (see allArticlesOnce). */
    @Query("SELECT articleId, COUNT(*) AS n FROM highlights GROUP BY articleId")
    suspend fun countsByArticleOnce(): List<HighlightCount>

    @Query(
        "SELECT h.clientId, h.serverId, h.articleId, h.text, h.note, h.paragraphIndex, " +
            "h.createdAt, h.synced, a.title AS articleTitle " +
            "FROM highlights h JOIN articles a ON a.id = h.articleId " +
            "ORDER BY h.createdAt DESC"
    )
    fun allWithArticle(): Flow<List<HighlightWithArticle>>

    @Query("SELECT * FROM highlights WHERE synced = 0")
    suspend fun getUnsynced(): List<HighlightEntity>

    @Upsert
    suspend fun upsert(highlight: HighlightEntity)

    @Query("UPDATE highlights SET serverId = :serverId, synced = 1 WHERE clientId = :clientId")
    suspend fun markSynced(clientId: String, serverId: String)

    @Query("DELETE FROM highlights WHERE clientId = :clientId")
    suspend fun deleteByClientId(clientId: String)

    @Query("DELETE FROM highlights WHERE articleId = :articleId")
    suspend fun deleteByArticle(articleId: String)
}
