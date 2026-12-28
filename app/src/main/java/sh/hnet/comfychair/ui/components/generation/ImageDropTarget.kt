package sh.hnet.comfychair.ui.components.generation

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.view.DragEvent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.hnet.comfychair.R

/** Pure decisions for dragged images, kept apart from Android types so they can be unit tested. */
object DraggedImages {
    const val MAX_BYTES: Long = 30L * 1024 * 1024

    /** A drag is offered a target when it may carry images, or text we can explain on drop. */
    fun accepts(mimeTypes: Collection<String>): Boolean = mimeTypes.any { mime ->
        mime.startsWith("image/") || mime == "text/uri-list" || mime == "text/plain"
    }

    /** The non-comment lines of a text/uri-list payload, in order. */
    fun parseUriList(text: String?): List<String> = text.orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()

    /** Only local content/file URIs can be read; web links (shops, social apps) cannot. */
    fun isReadableUri(uri: String): Boolean =
        uri.startsWith("content://") || uri.startsWith("file://")

    /** [uris] deduplicated, first occurrence wins. */
    fun dedupe(uris: List<String>): List<String> = uris.distinct()

    /**
     * How many of [count] dragged images fit: [replaceSlot] takes the first, then up to
     * [appendCapacity] more are appended. Returns (used, overflow).
     */
    fun allocate(count: Int, replaceSlot: Boolean, appendCapacity: Int): Pair<Int, Int> {
        val capacity = (if (replaceSlot) 1 else 0) + appendCapacity.coerceAtLeast(0)
        val used = count.coerceIn(0, capacity)
        return used to (count - used)
    }
}

/**
 * Copies dragged images into the cache while the drag permission lasts, then hands file URIs to the
 * same pipeline the file picker feeds. One batch at a time; a second drop while copying is refused.
 * Shared by every target of a screen so nested targets cannot deliver the same drop twice.
 */
class ImageDropHandler(private val context: Context) {
    private var busy = false
    private var lastDropKey: String? = null
    private var lastDropAt = 0L

    /**
     * Handles one drop. [onImages] receives cache-file URIs on the main thread, in drag order;
     * unreadable, oversized and overflow images are counted and toasted here.
     */
    fun onDrop(
        event: DragEvent,
        scope: kotlinx.coroutines.CoroutineScope,
        capacity: Int,
        onImages: (List<Uri>) -> Unit
    ) {
        val clip = event.clipData
        val key = clip?.let { "${it.itemCount}:${(0 until it.itemCount).joinToString { i -> it.getItemAt(i).uri?.toString() ?: it.getItemAt(i).text?.toString() ?: "" }}" }
        val now = System.currentTimeMillis()
        if (key != null && key == lastDropKey && now - lastDropAt < 800) return
        lastDropKey = key
        lastDropAt = now
        if (busy) {
            toast(R.string.drop_busy)
            return
        }
        val activity = context.findActivity()
        val permission = activity?.let { runCatching { it.requestDragAndDropPermissions(event) }.getOrNull() }
        val uris = extractUris(clip)
        if (uris.isEmpty()) {
            permission?.release()
            toast(R.string.drop_not_image)
            return
        }
        val (used, overflow) = DraggedImages.allocate(uris.size, replaceSlot = false, appendCapacity = capacity)
        if (used == 0) {
            permission?.release()
            toastPlural(R.plurals.drop_overflow, overflow)
            return
        }
        val taken = uris.take(used)
        busy = true
        scope.launch {
            val copied = mutableListOf<Uri>()
            var failed = 0
            try {
                withContext(Dispatchers.IO) {
                    for (uri in taken) {
                        copyToCache(uri)?.let { copied.add(it) } ?: failed++
                    }
                }
            } finally {
                permission?.release()
                busy = false
            }
            if (copied.isEmpty()) {
                toastPlural(R.plurals.drop_unreadable, failed.coerceAtLeast(1))
            } else {
                if (failed > 0) toastPlural(R.plurals.drop_unreadable, failed)
                if (overflow > 0) toastPlural(R.plurals.drop_overflow, overflow)
                onImages(copied)
            }
        }
    }

    private fun extractUris(clip: ClipData?): List<Uri> {
        if (clip == null) return emptyList()
        val found = mutableListOf<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            item.uri?.toString()?.let { found.add(it) }
            // uri-list payloads arrive as text; plain text may hold one too
            DraggedImages.parseUriList(item.text?.toString()).forEach { found.add(it) }
        }
        return DraggedImages.dedupe(found)
            .filter { DraggedImages.isReadableUri(it) }
            .map { Uri.parse(it) }
            .filter { uri ->
                val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                type == null || type.startsWith("image/")
            }
    }

    private fun copyToCache(uri: Uri): Uri? = runCatching {
        val resolver = context.contentResolver
        val declared = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (declared > DraggedImages.MAX_BYTES) return null
        val dir = File(context.cacheDir, "dropped").apply { mkdirs() }
        val file = File(dir, "drop-${UUID.randomUUID()}.img")
        resolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > DraggedImages.MAX_BYTES) {
                        file.delete()
                        return null
                    }
                    output.write(buffer, 0, read)
                }
            }
        } ?: return null
        Uri.fromFile(file)
    }.getOrNull()

    private fun toast(resId: Int) {
        Toast.makeText(context, context.getString(resId), Toast.LENGTH_LONG).show()
    }

    private fun toastPlural(resId: Int, count: Int) {
        val text = context.resources.getQuantityString(resId, count, count)
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

@Composable
fun rememberImageDropHandler(): ImageDropHandler {
    val context = LocalContext.current
    // The activity context: requestDragAndDropPermissions needs the activity
    return remember(context) { ImageDropHandler(context) }
}

/**
 * A drop target for images dragged from another app (split screen / small window): [content] with a
 * highlight and hint while a drag hovers. [capacity] is how many images the caller can take now;
 * [onImages] gets at most that many cache-file URIs. App-internal drags are not accepted.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ImageDropBox(
    handler: ImageDropHandler,
    capacity: Int,
    modifier: Modifier = Modifier,
    hint: String = stringResource(R.string.drop_hint),
    showHint: Boolean = true,
    onImages: (List<Uri>) -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    var hovering by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val target = remember(handler, capacity, onImages) {
        object : DragAndDropTarget {
            override fun onStarted(event: DragAndDropEvent) { hovering = false }
            override fun onEntered(event: DragAndDropEvent) { hovering = true }
            override fun onExited(event: DragAndDropEvent) { hovering = false }
            override fun onEnded(event: DragAndDropEvent) { hovering = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                hovering = false
                handler.onDrop(event.toAndroidDragEvent(), scope, capacity, onImages)
                return true
            }
        }
    }
    Box(
        modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { event ->
                event.toAndroidDragEvent().localState == null &&
                    DraggedImages.accepts(event.mimeTypes())
            },
            target = target
        )
    ) {
        content()
        if (hovering) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
                    .border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (showHint) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(hint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                }
            }
        }
    }
}
