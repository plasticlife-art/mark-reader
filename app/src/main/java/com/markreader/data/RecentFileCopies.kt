package com.markreader.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The app's own copies of recent files it has no lasting access to.
 *
 * Another app usually lends a file only until the reader closes. The copy is what the recent list
 * opens after that. Kept out of backups, because the documents are not this app's to upload.
 *
 * All of it is blocking file work: call it off the main thread.
 */
class RecentFileCopies(context: Context) {
    private val directory = File(context.noBackupFilesDir, "recent-files")

    /** True if [bytes] are now the copy of [uri]. False when they cannot be stored. */
    fun write(uri: String, bytes: ByteArray): Boolean {
        directory.mkdirs()
        val file = AtomicFile(fileFor(uri))
        val stream = try {
            file.startWrite()
        } catch (_: IOException) {
            return false
        }
        return try {
            stream.write(bytes)
            file.finishWrite(stream)
            true
        } catch (_: IOException) {
            // Out of space, most likely. The copy that was there before stays.
            file.failWrite(stream)
            false
        }
    }

    fun read(uri: String): ByteArray? = try {
        AtomicFile(fileFor(uri)).readFully()
    } catch (_: IOException) {
        null
    }

    fun delete(uri: String) = AtomicFile(fileFor(uri)).delete()

    private fun fileFor(uri: String) = File(directory, sha256(uri.toByteArray()))
}

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
