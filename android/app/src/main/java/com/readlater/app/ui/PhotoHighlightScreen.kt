package com.readlater.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.readlater.app.ReadLaterApp
import com.readlater.app.data.ApiClient
import com.readlater.app.data.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Sentinel for "a book not in the list yet" in the book picker. */
private const val NEW_BOOK = ""

/**
 * Add highlights from images of text: photograph a page (or choose a
 * screenshot), crop to the passage, and go straight on to the next one. Each
 * photo is read and filed in the background (Repository.queuePhotoHighlight):
 * the passage is what the reader marked, else the paragraphs wholly inside the crop.
 * The book defaults to the last one used.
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
    val settings = app.settings
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jobs by repo.photoJobs.collectAsState()

    // The camera writes into this file; FileProvider hands it the uri.
    val photoFile = remember {
        File(context.cacheDir, "photos").apply { mkdirs() }.let { File(it, "capture.jpg") }
    }
    val photoUri: Uri = remember {
        FileProvider.getUriForFile(context, "${context.packageName}.photos", photoFile)
    }

    // The book, prefilled from the last photo: shown at once from settings,
    // then matched against the list when it loads.
    var books by remember { mutableStateOf<List<ApiClient.HighlightBook>>(emptyList()) }
    var bookId by rememberSaveable { mutableStateOf(settings.lastPhotoBookId) }
    var title by rememberSaveable { mutableStateOf(settings.lastPhotoBookTitle) }
    var author by rememberSaveable { mutableStateOf(settings.lastPhotoBookAuthor) }
    var pickerOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }

    var loadBooks by remember { mutableStateOf(0) } // bump to reload
    LaunchedEffect(loadBooks) {
        repo.highlightBooks()
            .onSuccess { list ->
                books = list
                list.firstOrNull { it.id == bookId }?.let { title = it.title; author = it.byline.orEmpty() }
                    ?: run { bookId = NEW_BOOK }
            }
            .onFailure {
                val r = snackbar.showSnackbar(
                    "Couldn't load your books: ${it.message ?: "network error"}",
                    actionLabel = "Retry", withDismissAction = true
                )
                if (r == androidx.compose.material3.SnackbarResult.ActionPerformed) loadBooks++
            }
    }
    // A saved photo may have just made the book: pick it up by id.
    LaunchedEffect(jobs) {
        val made = jobs.firstOrNull { it.state == Repository.PhotoJob.State.SAVED && it.articleId != null }
        if (made != null && bookId == NEW_BOOK && made.bookTitle.equals(title.trim(), ignoreCase = true)) {
            bookId = made.articleId!!
            repo.highlightBooks().onSuccess { books = it }
        }
    }

    /** "page" or "cover": what the image being taken/cropped is for. */
    var shooting by remember { mutableStateOf("page") }
    var cropping by remember { mutableStateOf<Bitmap?>(null) }
    var fromGallery by remember { mutableStateOf(false) }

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
    fun shoot(kind: String) {
        shooting = kind; fromGallery = false
        runCatching { camera.launch(photoUri) }
            .onFailure { scope.launch { snackbar.showSnackbar("No camera app available") } }
    }
    fun pick(kind: String) {
        shooting = kind; fromGallery = true
        runCatching { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            .onFailure { scope.launch { snackbar.showSnackbar("No image picker available") } }
    }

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
                    if (kind == "page") {
                        val known = books.firstOrNull { it.id == bookId }
                        repo.queuePhotoHighlight(
                            jpeg, known?.id, known?.title ?: title.trim(),
                            (known?.byline ?: author.trim()).ifBlank { null }
                        )
                    } else {
                        busy = "Reading the cover…"
                        repo.readPhotoCover(jpeg)
                            .onSuccess { (t, a) ->
                                if (t.isBlank()) snackbar.showSnackbar("Couldn't make out a title — type it in")
                                else { bookId = NEW_BOOK; title = t; author = a }
                            }
                            .onFailure { snackbar.showSnackbar(it.message ?: "Couldn't read the cover") }
                        busy = null
                    }
                }
            }
        )
        return
    }

    val known = books.firstOrNull { it.id == bookId }
    val ready = busy == null && (known != null || title.isNotBlank())

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Highlights from photos") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ---- which book
            item(key = "book") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExposedDropdownMenuBox(expanded = pickerOpen, onExpandedChange = { pickerOpen = it }) {
                        OutlinedTextField(
                            value = known?.title ?: if (title.isNotBlank()) title else "New book…",
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            label = { Text("Book") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = pickerOpen) },
                            modifier = Modifier.fillMaxWidth().menuAnchor()
                        )
                        ExposedDropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("New book…") },
                                onClick = { bookId = NEW_BOOK; title = ""; author = ""; pickerOpen = false }
                            )
                            for (b in books) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(b.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            val sub = listOfNotNull(
                                                b.byline?.takeIf { it.isNotBlank() },
                                                "${b.highlights} highlight${if (b.highlights == 1) "" else "s"}"
                                            ).joinToString(" · ")
                                            Text(sub, style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    },
                                    onClick = {
                                        bookId = b.id; title = b.title; author = b.byline.orEmpty()
                                        pickerOpen = false
                                    }
                                )
                            }
                        }
                    }
                    if (known == null) {
                        OutlinedTextField(
                            value = title, onValueChange = { title = it; bookId = NEW_BOOK },
                            label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = author, onValueChange = { author = it },
                            label = { Text("Author") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(enabled = busy == null, onClick = { shoot("cover") }) {
                                Icon(Icons.Filled.CameraAlt, contentDescription = null)
                                Spacer(Modifier.size(8.dp)); Text("Cover photo")
                            }
                            OutlinedButton(enabled = busy == null, onClick = { pick("cover") }) {
                                Icon(Icons.Filled.PhotoLibrary, contentDescription = null)
                                Spacer(Modifier.size(8.dp)); Text("Cover image")
                            }
                        }
                    }
                    busy?.let { msg ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.size(10.dp))
                            Text(msg, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            // ---- add a passage
            item(key = "capture") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(enabled = ready, onClick = { shoot("page") }) {
                            Icon(Icons.Filled.CameraAlt, contentDescription = null)
                            Spacer(Modifier.size(8.dp)); Text("Take a photo")
                        }
                        OutlinedButton(enabled = ready, onClick = { pick("page") }) {
                            Icon(Icons.Filled.PhotoLibrary, contentDescription = null)
                            Spacer(Modifier.size(8.dp)); Text("Choose image")
                        }
                    }
                    Text(
                        if (ready) "Crop around the passage: the paragraphs wholly inside the crop (or any you've marked) are saved in the background, so you can go straight on to the next."
                        else "Choose or name the book first.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // ---- this session's photos
            items(jobs, key = { it.id }) { job ->
                PhotoJobCard(
                    job = job,
                    onOpen = { job.articleId?.let(onOpenArticle) },
                    onRetry = { repo.retryPhotoJob(job.id) },
                    onDismiss = { repo.dismissPhotoJob(job.id) },
                )
            }
        }
    }
}

@Composable
private fun PhotoJobCard(
    job: Repository.PhotoJob,
    onOpen: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val saved = job.state == Repository.PhotoJob.State.SAVED
    Card(modifier = Modifier.fillMaxWidth().clickable(enabled = saved, onClick = onOpen)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                when (job.state) {
                    Repository.PhotoJob.State.READING ->
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Repository.PhotoJob.State.SAVED ->
                        Icon(Icons.Filled.CheckCircle, contentDescription = "Saved", tint = MaterialTheme.colorScheme.primary)
                    Repository.PhotoJob.State.FAILED ->
                        Icon(Icons.Filled.ErrorOutline, contentDescription = "Failed", tint = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(job.bookTitle, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when (job.state) {
                        Repository.PhotoJob.State.READING -> "Reading…"
                        Repository.PhotoJob.State.SAVED -> "“${job.text}”"
                        Repository.PhotoJob.State.FAILED -> job.error ?: "Couldn't read the photo"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 4, overflow = TextOverflow.Ellipsis
                )
            }
            if (job.state == Repository.PhotoJob.State.FAILED) {
                IconButton(onClick = onRetry) { Icon(Icons.Filled.Refresh, contentDescription = "Retry") }
            }
            if (job.state != Repository.PhotoJob.State.READING) {
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Dismiss") }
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
 *  at most 1568px on its long side: plenty for reading text, well under the
 *  server's 5 MB. [open] is called once per pass over the bytes. */
private fun loadUpright(open: () -> java.io.InputStream?): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    require(longSide > 0) { "not an image" }
    var sample = 1
    while (longSide / (sample * 2) >= 1568) sample *= 2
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
    val scale = minOf(1f, 1568f / maxOf(raw.width, raw.height))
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

