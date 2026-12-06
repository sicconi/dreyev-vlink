package com.dreyev.vlink.data

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * Copies log files into the phone's public Downloads/dreyev-vlink folder, where any file
 * manager, the Files app and chat apps' attach dialogs can find them.
 */
object Downloads {
    const val FOLDER = "dreyev-vlink"

    /** Path the user sees, e.g. "Downloads/dreyev-vlink/vlink-watch-20261128-0423.csv". */
    fun displayPath(name: String) = "Downloads/$FOLDER/$name"

    /** Copy [file]; returns the display path, or null if the copy failed. */
    fun save(context: Context, file: File, mime: String = "text/csv"): String? = saveUri(context, file, mime)?.let { displayPath(file.name) }

    /**
     * Copy [file] into Downloads/dreyev-vlink[/sub]; returns a content Uri other apps can open
     * (Android 10+; on older phones a file Uri that only this app can use), or null on failure.
     */
    fun saveUri(context: Context, file: File, mime: String = "text/csv", sub: String? = null): android.net.Uri? = try {
        val folder = FOLDER + (sub?.let { "/$it" } ?: "")
        if (Build.VERSION.SDK_INT >= 29) {
            val rel = Environment.DIRECTORY_DOWNLOADS + "/" + folder + "/"
            // Same name already saved by this app (e.g. today's app log): overwrite it instead of
            // piling up "name (1).txt" copies.
            val existing = context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(file.name, rel), null,
            )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)) else null }
            val uri = existing ?: context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                },
            ) ?: error("MediaStore refused the file")
            context.contentResolver.openOutputStream(uri, "wt")!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            uri
        } else {
            if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                error("storage permission not granted")
            }
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder).apply { mkdirs() }
            android.net.Uri.fromFile(file.copyTo(File(dir, file.name), overwrite = true))
        }
    } catch (e: Exception) {
        Log.w("VLink", "could not save ${file.name} to Downloads", e)
        null
    }
}
