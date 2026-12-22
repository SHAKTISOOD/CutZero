package com.cutzero.app.data

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.system.Os
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Names cache files after a source's address, size and date, so a changed file never shows old frames. */
object MediaKey {
    private val known = ConcurrentHashMap<String, String>()

    /** Opens the file briefly, so call this off the main thread. */
    fun of(context: Context, uri: String): String = known.getOrPut(uri) {
        val source = Uri.parse(uri)
        val stamp = try {
            context.contentResolver.openFileDescriptor(source, "r")!!.use {
                val stat = Os.fstat(it.fileDescriptor)
                "${stat.st_size}|${if (source.scheme == "file") stat.st_mtime else dateTaken(context, source)}"
            }
        } catch (_: Exception) {
            ""
        }
        MessageDigest.getInstance("SHA-1").digest("$uri|$stamp".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Photo Picker files report a new modification time after every restart, but this stays the same. */
    private fun dateTaken(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    } catch (_: Exception) {
        0L
    }
}