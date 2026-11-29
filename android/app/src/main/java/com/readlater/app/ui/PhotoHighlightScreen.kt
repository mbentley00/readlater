package com.readlater.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.material.icons.filled.PhotoLibrary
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
    /** The photo being cropped, upright and scaled down; null when not cropping. */
    var cropping by remember { mutableStateOf<Bitmap?>(null) }

    fun send(kind: String, jpeg: ByteArray) {
        scope.launch {
            busy = if (kind == "page") "Reading the page…" else "Reading the cover…"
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

    /** Open an image (camera capture or picked) and go to the crop step. */
    fun openForCrop(open: () -> java.io.InputStream?) {
        scope.launch {
            val bmp = withContext(Dispatchers.Default) { runCatching { loadUpright(open) }.getOrNull() }
            if (bmp == null) snackbar.showSnackbar("Couldn't open that image") else cropping = bmp
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) openForCrop { photoFile.inputStream() }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) openForCrop { context.contentResolver.openInputStream(uri) }
    }
    /** Whether the image being cropped came from the gallery (so Retake re-picks). */
    var fromGallery by remember { mutableStateOf(false) }
    fun shoot(kind: String) {
        shooting = kind
        fromGallery = false
        runCatching { camera.launch(photoUri) }
            .onFailure { scope.launch { snackbar.showSnackbar("No camera app available") } }
    }
    fun pick(kind: String) {
        shooting = kind
        fromGallery = true
        runCatching {
            gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }.onFailure { scope.launch { snackbar.showSnackbar("No image picker available") } }
    }

    val book = books.firstOrNull { it.id == bookId }
    val canSave = busy == null && passage.isNotBlank() &&
        (book != null || newTitle.isNotBlank())

    cropping?.let { bmp ->
        BackHandler { cropping = null }
        CropPhoto(
            bitmap = bmp,
            title = if (shooting == "page") "Crop to the passage" else "Crop to the cover",
            retakeLabel = if (fromGallery) "Choose another" else "Retake",
            onRotate = { cropping = rotate90(bmp) },
            onRetake = { cropping = null; if (fromGallery) pick(shooting) else shoot(shooting) },
            onCancel = { cropping = null },
            onDone = { rect ->
                val kind = shooting
                cropping = null
                scope.launch {
                    val jpeg = withContext(Dispatchers.Default) { cropToJpeg(bmp, rect) }
                    send(kind, jpeg)
                }
            }
        )
        return
    }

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
                    IconButton(enabled = busy == null, onClick = { pick("page") }) {
                        Icon(Icons.Filled.PhotoLibrary, contentDescription = "Choose an image")
                    }
                    IconButton(enabled = busy == null, onClick = { shoot("page") }) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = "Take a photo")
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
                                "Photograph a page with the passage you want to keep, or choose " +
                                    "an image of text you already have — a screenshot, an e-reader " +
                                    "page, an article.",
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { shoot("page") }) {
                                    Icon(Icons.Filled.CameraAlt, contentDescription = null)
                                    Spacer(Modifier.size(8.dp))
                                    Text("Take a photo")
                                }
                                OutlinedButton(onClick = { pick("page") }) {
                                    Icon(Icons.Filled.PhotoLibrary, contentDescription = null)
                                    Spacer(Modifier.size(8.dp))
                                    Text("Choose image")
                                }
                            }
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
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(enabled = busy == null, onClick = { shoot("cover") }) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = null)
                        Spacer(Modifier.size(8.dp))
                        Text("Photograph cover")
                    }
                    OutlinedButton(enabled = busy == null, onClick = { pick("cover") }) {
                        Icon(Icons.Filled.PhotoLibrary, contentDescription = null)
                        Spacer(Modifier.size(8.dp))
                        Text("Cover image")
                    }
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
                OutlinedButton(enabled = busy == null, onClick = { if (fromGallery) pick("page") else shoot("page") }) {
                    Text(if (fromGallery) "Another image" else "Retake")
                }
            }
        }
    }
}

// ---- cropping -------------------------------------------------------------

/** A crop as fractions (0..1) of the bitmap's width and height. */
private data class CropRect(val l: Float, val t: Float, val r: Float, val b: Float)

private enum class Grab { TL, TR, BL, BR, L, T, R, B, MOVE }

/**
 * Full-screen crop: the photo fitted to the screen with a box over it. Drag a
 * corner or edge to resize, drag inside to move. Only the boxed part is sent,
 * so the server reads just the passage (or just the cover).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CropPhoto(
    bitmap: Bitmap,
    title: String,
    retakeLabel: String,
    onRotate: () -> Unit,
    onRetake: () -> Unit,
    onCancel: () -> Unit,
    onDone: (CropRect) -> Unit,
) {
    var rect by remember(bitmap) { mutableStateOf(CropRect(0.04f, 0.04f, 0.96f, 0.96f)) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val density = LocalDensity.current
    val touch = with(density) { 28.dp.toPx() }
    val minFrac = 0.08f

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Cancel")
                    }
                },
                actions = {
                    IconButton(onClick = onRotate) {
                        Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = "Rotate")
                    }
                }
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
            ) {
                OutlinedButton(onClick = onRetake) { Text(retakeLabel) }
                OutlinedButton(onClick = { rect = CropRect(0f, 0f, 1f, 1f) }) { Text("Whole photo") }
                Button(onClick = { onDone(rect) }) { Text("Use photo") }
            }
        }
    ) { padding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(padding).padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            // The photo's size on screen, fitted inside the available space.
            val scale = minOf(constraints.maxWidth.toFloat() / bitmap.width, constraints.maxHeight.toFloat() / bitmap.height)
            val w = bitmap.width * scale
            val h = bitmap.height * scale
            Box(
                Modifier
                    .size(with(density) { w.toDp() }, with(density) { h.toDp() })
                    .pointerInput(bitmap, w, h) {
                        var grab: Grab? = null
                        detectDragGestures(
                            onDragStart = { p ->
                                val r = rect
                                val x0 = r.l * w; val x1 = r.r * w; val y0 = r.t * h; val y1 = r.b * h
                                val nearL = kotlin.math.abs(p.x - x0) < touch
                                val nearR = kotlin.math.abs(p.x - x1) < touch
                                val nearT = kotlin.math.abs(p.y - y0) < touch
                                val nearB = kotlin.math.abs(p.y - y1) < touch
                                val inX = p.x in (x0 - touch)..(x1 + touch)
                                val inY = p.y in (y0 - touch)..(y1 + touch)
                                grab = when {
                                    nearL && nearT -> Grab.TL
                                    nearR && nearT -> Grab.TR
                                    nearL && nearB -> Grab.BL
                                    nearR && nearB -> Grab.BR
                                    nearL && inY -> Grab.L
                                    nearR && inY -> Grab.R
                                    nearT && inX -> Grab.T
                                    nearB && inX -> Grab.B
                                    p.x in x0..x1 && p.y in y0..y1 -> Grab.MOVE
                                    else -> null
                                }
                            },
                            onDragEnd = { grab = null },
                            onDragCancel = { grab = null },
                            onDrag = { change, d ->
                                val g = grab ?: return@detectDragGestures
                                change.consume()
                                val dx = d.x / w
                                val dy = d.y / h
                                var l = rect.l; var t = rect.t; var r = rect.r; var b = rect.b
                                if (g == Grab.MOVE) {
                                    val mx = dx.coerceIn(-l, 1f - r)
                                    val my = dy.coerceIn(-t, 1f - b)
                                    l += mx; r += mx; t += my; b += my
                                } else {
                                    if (g == Grab.TL || g == Grab.BL || g == Grab.L) l = (l + dx).coerceIn(0f, r - minFrac)
                                    if (g == Grab.TR || g == Grab.BR || g == Grab.R) r = (r + dx).coerceIn(l + minFrac, 1f)
                                    if (g == Grab.TL || g == Grab.TR || g == Grab.T) t = (t + dy).coerceIn(0f, b - minFrac)
                                    if (g == Grab.BL || g == Grab.BR || g == Grab.B) b = (b + dy).coerceIn(t + minFrac, 1f)
                                }
                                rect = CropRect(l, t, r, b)
                            }
                        )
                    }
            ) {
                Image(
                    bitmap = image,
                    contentDescription = "Photo to crop",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize()
                )
                val accent = MaterialTheme.colorScheme.primary
                Canvas(Modifier.fillMaxSize()) {
                    val x0 = rect.l * size.width; val x1 = rect.r * size.width
                    val y0 = rect.t * size.height; val y1 = rect.b * size.height
                    val shade = Color.Black.copy(alpha = 0.55f)
                    // dim everything outside the box
                    drawRect(shade, Offset(0f, 0f), Size(size.width, y0))
                    drawRect(shade, Offset(0f, y1), Size(size.width, size.height - y1))
                    drawRect(shade, Offset(0f, y0), Size(x0, y1 - y0))
                    drawRect(shade, Offset(x1, y0), Size(size.width - x1, y1 - y0))
                    drawRect(Color.White, Offset(x0, y0), Size(x1 - x0, y1 - y0), style = Stroke(2.dp.toPx()))
                    // corner handles
                    val hl = 18.dp.toPx()
                    val sw = 4.dp.toPx()
                    for ((cx, sx) in listOf(x0 to 1f, x1 to -1f)) {
                        for ((cy, sy) in listOf(y0 to 1f, y1 to -1f)) {
                            drawLine(accent, Offset(cx, cy), Offset(cx + sx * hl, cy), sw)
                            drawLine(accent, Offset(cx, cy), Offset(cx, cy + sy * hl), sw)
                        }
                    }
                }
            }
        }
    }
}

/** An image (camera photo or picked file), upright per its EXIF orientation and
 *  at most 2000px on its long side: plenty for reading text, well under the
 *  server's 5 MB. [open] is called once per pass over the bytes. */
private fun loadUpright(open: () -> java.io.InputStream?): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    require(longSide > 0) { "not an image" }
    var sample = 1
    while (longSide / (sample * 2) >= 2000) sample *= 2
    val raw = open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: error("not an image")
    val orientation = runCatching {
        open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
    val rotation = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    val scale = minOf(1f, 2000f / maxOf(raw.width, raw.height))
    if (scale >= 1f && rotation == 0f) return raw
    val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
}

private fun rotate90(bmp: Bitmap): Bitmap =
    Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(90f) }, true)

/** The [rect] part of [bmp] as a JPEG. */
private fun cropToJpeg(bmp: Bitmap, rect: CropRect): ByteArray {
    val x = (rect.l * bmp.width).toInt().coerceIn(0, bmp.width - 1)
    val y = (rect.t * bmp.height).toInt().coerceIn(0, bmp.height - 1)
    val w = ((rect.r - rect.l) * bmp.width).toInt().coerceIn(1, bmp.width - x)
    val h = ((rect.b - rect.t) * bmp.height).toInt().coerceIn(1, bmp.height - y)
    val part = if (x == 0 && y == 0 && w == bmp.width && h == bmp.height) bmp else Bitmap.createBitmap(bmp, x, y, w, h)
    val out = ByteArrayOutputStream()
    part.compress(Bitmap.CompressFormat.JPEG, 88, out)
    return out.toByteArray()
}

