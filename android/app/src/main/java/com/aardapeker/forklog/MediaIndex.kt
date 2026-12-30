package com.aardapeker.forklog

import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import java.io.ByteArrayOutputStream

/** A failed request, sent to the PC as {"t":"error","code"}. */
class ForklogError(val code: String, message: String = code) : Exception(message)

/** Recent files from MediaStore, newest first. The PC only ever gets ids, never paths. */
class MediaIndex(private val resolver: ContentResolver) {
    data class Entry(
        val id: Long, val name: String, val size: Long, val mime: String, val type: String,
        val dateMs: Long, val source: Media.Source, val width: Int, val height: Int,
    ) {
        val uri: Uri get() = ContentUris.withAppendedId(FILES, id)
    }

    class Page(val items: List<Entry>, val next: String?)

    private val projection = arrayOf(
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT,
    )

    private fun query(type: String?, extra: String? = null, extraArgs: List<String> = emptyList(), cols: Array<String> = projection): Cursor? {
        val (typeClause, typeArgs) = Media.typeSql(type)
        val where = listOfNotNull("_size > 0", Media.rootSql, typeClause, extra).joinToString(" AND ")
        return resolver.query(FILES, cols, where, (typeArgs + extraArgs).toTypedArray(), "date_modified DESC, _id DESC")
    }

    private fun Cursor.entry(): Entry? {
        val mime = getString(3) ?: return null
        val type = Media.typeOf(mime) ?: return null
        val source = Media.sourceOf(getString(5)) ?: return null
        return Entry(getLong(0), getString(1) ?: "file", getLong(2), mime, type, getLong(4) * 1000, source, getInt(6), getInt(7))
    }

    /** One page. `after` is the `next` of the previous page ("<date seconds>:<id>"). */
    fun list(source: String?, type: String?, after: String?, limit: Int): Page {
        val cursorArgs = after?.split(':')?.takeIf { it.size == 2 && it.all { p -> p.toLongOrNull() != null } }
        val extra = cursorArgs?.let { "(date_modified < ? OR (date_modified = ? AND _id < ?))" }
        val args = cursorArgs?.let { listOf(it[0], it[0], it[1]) } ?: emptyList()
        val items = ArrayList<Entry>(limit)
        var more = false
        query(type, extra, args)?.use { c ->
            while (c.moveToNext()) {
                val e = c.entry() ?: continue
                if (source != null && e.source.key != source) continue
                if (items.size == limit) { more = true; break }
                items += e
            }
        }
        val last = items.lastOrNull()
        return Page(items, if (more && last != null) "${last.dateMs / 1000}:${last.id}" else null)
    }

    private var sourcesCache: Pair<Long, List<Pair<Media.Source, Int>>>? = null

    /** Every app folder with files, biggest first; cached for a minute. */
    @Synchronized
    fun sources(): List<Pair<Media.Source, Int>> {
        sourcesCache?.let { (at, list) -> if (System.currentTimeMillis() - at < 60_000) return list }
        val counts = LinkedHashMap<Media.Source, Int>()
        query(null, cols = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.RELATIVE_PATH))?.use { c ->
            while (c.moveToNext()) {
                if (Media.typeOf(c.getString(0)) == null) continue
                val s = Media.sourceOf(c.getString(1)) ?: continue
                counts[s] = (counts[s] ?: 0) + 1
            }
        }
        return counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
            .also { sourcesCache = System.currentTimeMillis() to it }
    }

    /** The file behind an id, only if it is still exposed (same rules as the list). */
    fun find(id: String): Entry? {
        val n = id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return query(null, "_id = ?", listOf(n.toString()))?.use { c -> if (c.moveToFirst()) c.entry() else null }
    }

    /** A JPEG at most `px` on its long side, or null when there's no picture for this file. */
    fun thumbnail(e: Entry, px: Int): ByteArray? {
        val bitmap = when (e.type) {
            "image" -> system(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, e, px) ?: decodeImage(e, px)
            "video" -> system(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, e, px) ?: videoFrame(e, px)
            "doc" -> if (e.mime == "application/pdf") pdfPage(e, px) else null
            else -> null
        } ?: return null
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it); bitmap.recycle() }.toByteArray()
    }

    private fun system(collection: Uri, e: Entry, px: Int): Bitmap? = try {
        resolver.loadThumbnail(ContentUris.withAppendedId(collection, e.id), Size(px, px), null)
    } catch (_: Exception) { null } // files in .nomedia folders aren't in the media collections

    private fun decodeImage(e: Entry, px: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(e.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2
        resolver.openInputStream(e.uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?.let { fit(it, px) }
    } catch (_: Exception) { null }

    private fun videoFrame(e: Entry, px: Int): Bitmap? = try {
        resolver.openFileDescriptor(e.uri, "r")?.use { fd ->
            MediaMetadataRetriever().run {
                try { setDataSource(fd.fileDescriptor); getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, px, px) } finally { release() }
            }
        }
    } catch (_: Exception) { null }

    private fun pdfPage(e: Entry, px: Int): Bitmap? = try {
        resolver.openFileDescriptor(e.uri, "r")?.use { fd ->
            PdfRenderer(fd).use { pdf ->
                pdf.openPage(0).use { page ->
                    val scale = px.toFloat() / maxOf(page.width, page.height)
                    Bitmap.createBitmap(maxOf(1, (page.width * scale).toInt()), maxOf(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888).also {
                        it.eraseColor(Color.WHITE)
                        page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        }
    } catch (_: Exception) { null }

    private fun fit(b: Bitmap, px: Int): Bitmap {
        val long = maxOf(b.width, b.height)
        if (long <= px) return b
        val s = px.toFloat() / long
        return Bitmap.createScaledBitmap(b, maxOf(1, (b.width * s).toInt()), maxOf(1, (b.height * s).toInt()), true).also { if (it !== b) b.recycle() }
    }

    companion object {
        val FILES: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    }
}
