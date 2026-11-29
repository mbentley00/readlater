package com.readlater.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.readlater.app.ReadLaterApp
import com.readlater.app.data.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Sentinel for "a book not in the list yet" in the book picker. */
private const val NEW_BOOK = ""

/**
 * Add a highlight from a printed book: photograph the page, keep the passage
 * you want (tap paragraphs, then trim the text), and file it under a book —
 * one already in the library, or a new one named by hand or by photographing
 * its cover. The server reads the photos (see server/photo.js).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoHighlightScreen(
    onBack: () -> Unit,
    onOpenArticle: (String) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as ReadLaterApp
    val repo = app.repository
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    // The camera writes into this file; FileProvider hands it the uri.
    val photoFile = remember {
        File(context.cacheDir, "photos").apply { mkdirs() }.let { File(it, "capture.jpg") }
    }
    val photoUri: Uri = remember {
        FileProvider.getUriForFile(context, "${context.packageName}.photos", photoFile)
    }

    var busy by remember { mutableStateOf<String?>(null) } // what we're waiting on, for the spinner
    var page by remember { mutableStateOf<ApiClient.PhotoPage?>(null) }
    val chosen = remember { mutableStateListOf<Int>() }     // paragraph indexes picked, in page order
    var passage by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }
    var pageNo by rememberSaveable { mutableStateOf("") }

    var books by remember { mutableStateOf<List<ApiClient.HighlightBook>>(emptyList()) }
    var bookId by rememberSaveable { mutableStateOf(app.settings.lastPhotoBookId) }
    var newTitle by rememberSaveable { mutableStateOf("") }
    var newAuthor by rememberSaveable { mutableStateOf("") }
    var pickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        repo.highlightBooks().onSuccess { list ->
            books = list
            if (bookId.isNotEmpty() && list.none { it.id == bookId }) bookId = NEW_BOOK
        }
    }

    fun rebuildPassage(p: ApiClient.PhotoPage) {
        passage = chosen.sorted().joinToString("\n\n") { p.paragraphs[it] }
    }

    /** What to do with the next photo the camera returns. */
    var shooting by remember { mutableStateOf("page") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (!ok) return@rememberLauncherForActivityResult
        val kind = shooting
        scope.launch {
            busy = if (kind == "page") "Reading the page…" else "Reading the cover…"
            val jpeg = withContext(Dispatchers.Default) { runCatching { shrinkPhoto(photoFile) }.getOrNull() }
            if (jpeg == null) {
                busy = null
                snackbar.showSnackbar("Couldn't open the photo")
                return@launch
            }
            if (kind == "page") {
                repo.readPhotoPage(jpeg)
                    .onSuccess { p ->
                        page = p
                        pageNo = p.page
                        chosen.clear()
                        // Preselect what the reader marked by hand, if it is a
                        // whole paragraph; otherwise offer the marked text as is.
                        val markedIdx = p.paragraphs.indexOfFirst { it == p.marked }
                        if (markedIdx >= 0) chosen.add(markedIdx)
                        if (markedIdx >= 0 || p.marked.isBlank()) rebuildPassage(p) else passage = p.marked
                        if (p.paragraphs.isEmpty()) snackbar.showSnackbar("No text found on that photo")
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Couldn't read the page") }
            } else {
                repo.readPhotoCover(jpeg)
                    .onSuccess { (t, a) ->
                        if (t.isBlank()) snackbar.showSnackbar("Couldn't make out a title — type it in")
                        else { newTitle = t; newAuthor = a }
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Couldn't read the cover") }
            }
            busy = null
        }
    }
    fun shoot(kind: String) {
        shooting = kind
        runCatching { camera.launch(photoUri) }
            .onFailure { scope.launch { snackbar.showSnackbar("No camera app available") } }
    }

    // Straight to the camera on arrival: that's why the screen was opened.
    var launched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!launched) { launched = true; shoot("page") } }

    val book = books.firstOrNull { it.id == bookId }
    val canSave = busy == null && passage.isNotBlank() &&
        (book != null || newTitle.isNotBlank())

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Highlight from a photo") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(enabled = busy == null, onClick = { shoot("page") }) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = "Photograph a page")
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            busy?.let { msg ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(12.dp))
                    Text(msg, style = MaterialTheme.typography.bodyMedium)
                }
            }

            val p = page
            if (p == null) {
                if (busy == null) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "Photograph the page with the passage you want to keep.",
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { shoot("page") }) { Text("Photograph a page") }
                        }
                    }
                }
                return@Column
            }

            if (p.paragraphs.isNotEmpty()) {
                Text("Tap the paragraphs to keep", style = MaterialTheme.typography.titleSmall)
                p.paragraphs.forEachIndexed { i, para ->
                    val on = i in chosen
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (on) chosen.remove(i) else chosen.add(i)
                            rebuildPassage(p)
                        },
                        colors = if (on) CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ) else CardDefaults.cardColors()
                    ) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.Top) {
                            Checkbox(checked = on, onCheckedChange = null, modifier = Modifier.padding(4.dp))
                            Text(para, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }

            OutlinedTextField(
                value = passage,
                onValueChange = { passage = it },
                label = { Text("Highlight (trim to the part you want)") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3
            )
            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = pageNo,
                onValueChange = { pageNo = it },
                label = { Text("Page") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // ---- which book
            ExposedDropdownMenuBox(expanded = pickerOpen, onExpandedChange = { pickerOpen = it }) {
                OutlinedTextField(
                    value = book?.title ?: "New book…",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Book") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = pickerOpen) },
                    modifier = Modifier.fillMaxWidth().menuAnchor()
                )
                ExposedDropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("New book…") },
                        onClick = { bookId = NEW_BOOK; pickerOpen = false }
                    )
                    for (b in books) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(b.title)
                                    val sub = listOfNotNull(
                                        b.byline?.takeIf { it.isNotBlank() },
                                        "${b.highlights} highlight${if (b.highlights == 1) "" else "s"}"
                                    ).joinToString(" · ")
                                    Text(sub, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            onClick = { bookId = b.id; pickerOpen = false }
                        )
                    }
                }
            }
            if (book == null) {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = newAuthor,
                    onValueChange = { newAuthor = it },
                    label = { Text("Author") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(enabled = busy == null, onClick = { shoot("cover") }) {
                    Icon(Icons.Filled.CameraAlt, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text("Photograph the cover")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    enabled = canSave,
                    onClick = {
                        scope.launch {
                            busy = "Saving…"
                            val r = repo.addPhotoHighlight(
                                text = passage.trim(), note = note.trim().ifBlank { null },
                                page = pageNo.trim().ifBlank { null },
                                articleId = book?.id,
                                title = if (book == null) newTitle.trim() else null,
                                byline = if (book == null) newAuthor.trim().ifBlank { null } else null,
                            )
                            busy = null
                            r.onSuccess { articleId ->
                                val title = book?.title ?: newTitle.trim()
                                // Ready for the next page of the same book.
                                bookId = articleId
                                page = null; chosen.clear(); passage = ""; note = ""; pageNo = ""
                                repo.highlightBooks().onSuccess { books = it }
                                val res = snackbar.showSnackbar(
                                    "Saved to $title", actionLabel = "Open", withDismissAction = true
                                )
                                if (res == androidx.compose.material3.SnackbarResult.ActionPerformed) onOpenArticle(articleId)
                            }.onFailure { snackbar.showSnackbar(it.message ?: "Couldn't save the highlight") }
                        }
                    }
                ) { Text("Save highlight") }
                OutlinedButton(enabled = busy == null, onClick = { shoot("page") }) { Text("Retake") }
            }
        }
    }
}

/** The camera's full-size JPEG, upright and scaled to at most 2000px on its
 *  long side: plenty for reading print, and well under the server's 5 MB. */
private fun shrinkPhoto(file: File): ByteArray {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    require(longSide > 0) { "not an image" }
    var sample = 1
    while (longSide / (sample * 2) >= 2000) sample *= 2
    val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: error("not an image")
    val rotation = when (ExifInterface(file.path).getAttributeInt(
        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
    )) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    val scale = minOf(1f, 2000f / maxOf(raw.width, raw.height))
    val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
    val bmp = if (scale < 1f || rotation != 0f) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true) else raw
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
    if (bmp !== raw) bmp.recycle()
    raw.recycle()
    return out.toByteArray()
}
