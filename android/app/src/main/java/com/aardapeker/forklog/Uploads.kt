package com.aardapeker.forklog

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** Files dropped on the PC app, written to Download/Forklog/ through MediaStore. Half-written files are deleted. */
class Uploads(private val resolver: ContentResolver) {
    private class Upload(val uri: Uri, val out: OutputStream, val size: Long) {
        var written = 0L
    }

    private val open = ConcurrentHashMap<Int, Upload>()

    fun begin(id: Int, rawName: String, size: Long) {
        if (size < 0 || size > MAX_SIZE) throw ForklogError("too_big", "Files up to 8 GB")
        if (open.size >= 4) throw ForklogError("bad_request", "Too many uploads at once")
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (size + RESERVE > free) throw ForklogError("no_space", "Not enough space on the phone")
        val name = Media.safeName(rawName)
        val ext = name.substringAfterLast('.', "").lowercase()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Forklog/")
            put(MediaStore.MediaColumns.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw ForklogError("io", "Couldn't create the file")
        val out = resolver.openOutputStream(uri) ?: run { resolver.delete(uri, null, null); throw ForklogError("io", "Couldn't open the file") }
        open[id] = Upload(uri, out.buffered(256 * 1024), size)
    }

    /** False when the id isn't an upload (the chunk is ignored). */
    fun write(id: Int, data: ByteArray): Boolean {
        val up = open[id] ?: return false
        if (up.written + data.size > up.size) { abort(id); throw ForklogError("bad_request", "More data than announced") }
        try { up.out.write(data) } catch (e: Exception) { abort(id); throw ForklogError("io", "Write failed") }
        up.written += data.size
        return true
    }

    /** The final name (MediaStore adds " (1)" on a clash). */
    fun finish(id: Int): String {
        val up = open.remove(id) ?: throw ForklogError("not_found", "No such upload")
        try { up.out.close() } catch (e: Exception) { resolver.delete(up.uri, null, null); throw ForklogError("io", "Write failed") }
        if (up.written != up.size) { resolver.delete(up.uri, null, null); throw ForklogError("io", "Upload incomplete") }
        resolver.update(up.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return resolver.query(up.uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
    }

    fun abort(id: Int) {
        val up = open.remove(id) ?: return
        try { up.out.close() } catch (_: Exception) {}
        try { resolver.delete(up.uri, null, null) } catch (_: Exception) {}
    }

    fun abortAll() = open.keys.toList().forEach(::abort)

    companion object {
        const val MAX_SIZE = 8L * 1024 * 1024 * 1024
        const val RESERVE = 200L * 1024 * 1024 // keep the phone usable
    }
}
