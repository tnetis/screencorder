package com.screencorder.app.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One finished recording as listed from MediaStore. */
data class RecordingItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
)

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
        val pfd = try {
            appContext.contentResolver.openFileDescriptor(uri, "w")
        } catch (_: Exception) {
            null
        } ?: run {
            deleteRecording(uri)
            throw IllegalStateException("Could not open MediaStore file")
        }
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

    /** Lists finished recordings newest-first. Runs off the main thread. */
    suspend fun listRecordings(): List<RecordingItem> = withContext(Dispatchers.IO) {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} IN (?, ?)"
        val selectionArgs = arrayOf(RELATIVE_PATH, "$RELATIVE_PATH/")
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        val items = mutableListOf<RecordingItem>()
        try {
            appContext.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    items += RecordingItem(
                        id = id,
                        uri = ContentUris.withAppendedId(collection, id),
                        displayName = cursor.getString(nameIndex) ?: "SCR_$id.mp4",
                        durationMs = cursor.getLong(durationIndex).coerceAtLeast(0L),
                        sizeBytes = cursor.getLong(sizeIndex).coerceAtLeast(0L),
                        dateAddedSeconds = cursor.getLong(dateIndex).coerceAtLeast(0L),
                    )
                }
            }
        } catch (_: Exception) {
            // Corrupted MediaStore row etc.: return whatever was collected.
        }
        items
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    companion object {
        const val RELATIVE_PATH = "Movies/ScreenRecorder"
    }
}
