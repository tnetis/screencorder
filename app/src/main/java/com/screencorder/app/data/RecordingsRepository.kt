package com.screencorder.app.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stores finished recordings in `Movies/ScreenRecorder` through MediaStore.
 *
 * The entry is created with `IS_PENDING = 1` while recording (invisible to
 * other apps and players) and published (`IS_PENDING = 0`) only when the
 * file is complete, so a crash mid-recording never leaves a corrupt video
 * in the gallery. No storage permission is needed on Android 10+.
 */
class RecordingsRepository(context: Context) {

    private val appContext = context.applicationContext

    class PendingRecording(
        val uri: Uri,
        val fileDescriptor: ParcelFileDescriptor,
    )

    fun createPendingRecording(): PendingRecording {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SCR_${timestamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = appContext.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            values,
        ) ?: throw IllegalStateException("Could not create MediaStore entry")
        val pfd = appContext.contentResolver.openFileDescriptor(uri, "w")
            ?: throw IllegalStateException("Could not open MediaStore file")
        return PendingRecording(uri, pfd)
    }

    /** Publishes a finished recording so gallery players can see it. */
    fun markFinished(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        appContext.contentResolver.update(uri, values, null, null)
    }

    /** Removes a failed/abandoned recording entry and its (partial) file. */
    fun deleteRecording(uri: Uri) {
        try {
            appContext.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
            // Best effort: a leftover pending entry is invisible to the user.
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    companion object {
        const val RELATIVE_PATH = "Movies/ScreenRecorder"
    }
}
