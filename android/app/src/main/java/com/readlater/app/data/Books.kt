package com.readlater.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Articles you grouped as the chapters of one book, in reading order. Lives on
 * the server (GET /api/books); the phone keeps the last copy so lists group
 * chapters offline too. An article is in at most one book.
 */
data class Book(
    val id: String,
    val title: String,
    /** Article ids, in reading order. */
    val chapters: List<String>,
    val updatedAt: Long = 0L
) {
    /** The chapter after [articleId], or null when it is the last (or not in this book). */
    fun chapterAfter(articleId: String): String? {
        val i = chapters.indexOf(articleId)
        return if (i in 0 until chapters.lastIndex) chapters[i + 1] else null
    }

    fun chapterBefore(articleId: String): String? {
        val i = chapters.indexOf(articleId)
        return if (i > 0) chapters[i - 1] else null
    }
}

internal object BookJson {
    /** A book as the server sends it: chapters are ids (GET /api/books) or
     *  objects with an id (a single book, GET/PATCH /api/books/{id}). */
    fun parse(o: JSONObject): Book {
        val arr = o.optJSONArray("chapters") ?: JSONArray()
        val ids = (0 until arr.length()).mapNotNull { i ->
            when (val v = arr.get(i)) {
                is String -> v
                is JSONObject -> v.optString("id").takeIf { it.isNotEmpty() }
                else -> null
            }
        }
        return Book(o.getString("id"), o.optString("title"), ids, o.optLong("updatedAt"))
    }

    fun parseList(body: String): List<Book> {
        val arr = JSONObject(body).optJSONArray("books") ?: return emptyList()
        return (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
    }

    fun encode(books: List<Book>): String = JSONObject().put("books", JSONArray().apply {
        books.forEach { b ->
            put(JSONObject().put("id", b.id).put("title", b.title).put("updatedAt", b.updatedAt)
                .put("chapters", JSONArray(b.chapters)))
        }
    }).toString()

    fun decode(s: String): List<Book> =
        if (s.isBlank()) emptyList() else runCatching { parseList(s) }.getOrDefault(emptyList())
}
