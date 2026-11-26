package com.readlater.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.readlater.app.ReadLaterApp
import com.readlater.app.data.Book
import com.readlater.app.data.Repository
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** One book: its chapters in reading order, to open, reorder or take out. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookScreen(bookId: String, onBack: () -> Unit, onOpenArticle: (String) -> Unit) {
    val context = LocalContext.current
    val repo = (context.applicationContext as ReadLaterApp).repository
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val books by repo.books.collectAsState()
    val book = books.firstOrNull { it.id == bookId }
    val chapterIds = book?.chapters.orEmpty()
    val rows by remember(chapterIds) {
        if (chapterIds.isEmpty()) flowOf(emptyList()) else repo.chapterArticles(chapterIds)
    }.collectAsState(initial = emptyList())
    val byId = rows.associateBy { it.id }
    val chapters = chapterIds.mapNotNull { byId[it] }

    var menuOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    fun report(r: Result<*>) {
        r.onFailure { scope.launch { snackbar.showSnackbar("Didn't save: ${it.message ?: "network error"}") } }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                title = { Text(book?.title ?: "Book", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    if (book != null) {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            val allArchived = chapters.isNotEmpty() && chapters.all { it.archived }
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                onClick = { menuOpen = false; renaming = true }
                            )
                            if (chapters.isNotEmpty()) DropdownMenuItem(
                                text = { Text(if (allArchived) "Unarchive all chapters" else "Archive all chapters") },
                                leadingIcon = { Icon(if (allArchived) Icons.Filled.Undo else Icons.Filled.Archive, null) },
                                onClick = { menuOpen = false; repo.archiveBook(book, !allArchived) }
                            )
                            DropdownMenuItem(
                                text = { Text("Delete book") },
                                leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                onClick = { menuOpen = false; confirmDelete = true }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        if (book == null) {
            Text(
                "This book is gone.",
                modifier = Modifier.padding(padding).padding(24.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@Scaffold
        }
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                val archived = chapters.count { it.archived }
                Text(
                    text = "${chapters.size} chapter${if (chapters.size == 1) "" else "s"}" +
                        (if (archived > 0) " · $archived archived" else ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            itemsIndexed(chapters, key = { _, a -> a.id }) { i, a ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            // Playing through from here follows the book.
                            repo.playQueue = chapterIds
                            onOpenArticle(a.id)
                        }
                        .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                ) {
                    Text(
                        "${i + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            a.title.ifBlank { a.url },
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontWeight = if (a.archived) FontWeight.Normal else FontWeight.SemiBold
                            ),
                            color = if (a.archived) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = listOfNotNull(
                            readingMinutes(a.wordCount).takeIf { it > 0 }?.let { "$it min" },
                            "archived".takeIf { a.archived },
                            "in progress".takeIf { !a.archived && (a.readParagraph > 0 || a.ttsParagraph > 0) }
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(meta, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(enabled = i > 0, onClick = { scope.launch { report(repo.moveChapter(book.id, a.id, -1)) } }) {
                        Icon(Icons.Filled.KeyboardArrowUp, "Move up")
                    }
                    IconButton(enabled = i < chapters.lastIndex, onClick = { scope.launch { report(repo.moveChapter(book.id, a.id, 1)) } }) {
                        Icon(Icons.Filled.KeyboardArrowDown, "Move down")
                    }
                    IconButton(onClick = { scope.launch { report(repo.removeFromBook(book.id, a.id)) } }) {
                        Icon(Icons.Filled.Close, "Take out of the book")
                    }
                }
            }
            item {
                Text(
                    "To add a chapter, open the article and choose Add to book from its menu.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
    }

    if (renaming && book != null) {
        var title by remember { mutableStateOf(book.title) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename book") },
            text = { OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true) },
            confirmButton = {
                TextButton(enabled = title.isNotBlank(), onClick = {
                    renaming = false
                    scope.launch { report(repo.renameBook(book.id, title.trim())) }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } }
        )
    }
    if (confirmDelete && book != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this book?") },
            text = { Text("Its chapters stay in your library as ordinary articles.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        val r = repo.deleteBook(book.id)
                        report(r)
                        if (r.isSuccess) onBack()
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

/**
 * Put [articleId] in a book: an existing one (it becomes the last chapter) or
 * a new one. When it is already in a book, also offers to take it out.
 */
@Composable
fun AddToBookDialog(repo: Repository, articleId: String, onDone: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val books by repo.books.collectAsState()
    val current = books.firstOrNull { articleId in it.chapters }
    // The book changed most recently is usually the one being filled in.
    val ordered = remember(books) { books.sortedByDescending { it.updatedAt } }
    var picked by remember { mutableStateOf(current?.id ?: ordered.firstOrNull()?.id ?: "") }
    var newTitle by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun finish(r: Result<Book>, message: String) {
        busy = false
        r.onSuccess { onDone(message) }.onFailure { error = it.message ?: "network error" }
    }

    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(if (current != null) "Book" else "Add to book") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                ordered.forEach { b ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { picked = b.id }
                    ) {
                        RadioButton(selected = picked == b.id, onClick = { picked = b.id })
                        Text(
                            "${b.title}  ·  ${b.chapters.size}",
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { picked = "" }
                ) {
                    RadioButton(selected = picked == "", onClick = { picked = "" })
                    Text("New book…")
                }
                if (picked == "") {
                    OutlinedTextField(
                        value = newTitle,
                        onValueChange = { newTitle = it },
                        singleLine = true,
                        placeholder = { Text("Title of the new book") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (current != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch { finish(repo.removeFromBook(current.id, articleId), "Taken out of ${current.title}") }
                    }) { Text("Take out of ${current.title}") }
                }
                error?.let {
                    Text("Didn't save: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (picked != "" || newTitle.isNotBlank()), onClick = {
                if (picked == current?.id) { onDone(null); return@TextButton }
                busy = true
                scope.launch {
                    if (picked == "") {
                        val t = newTitle.trim()
                        finish(repo.createBook(t, articleId), "Added to $t")
                    } else {
                        val title = ordered.firstOrNull { it.id == picked }?.title.orEmpty()
                        finish(repo.addToBook(picked, articleId), "Added to $title")
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } }
    )
}
