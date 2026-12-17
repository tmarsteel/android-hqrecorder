package io.github.tmarsteel.hqrecorder.library

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports parts of the hierarchy so they can be shared, e.g. to a PC running a DAW.
 *
 * A single track is shared as-is. Anything bigger is packed into a ZIP archive that contains the full folder structure
 * from the project down, e.g. `My Project/20261217T143005/Take 001/Vocals.wav`, so that sessions exported at
 * different times can be extracted into the same folder on the receiving end.
 */
object HierarchyExporter {
    private const val EXPORT_DIRECTORY = "exports"
    private const val ZIP_MIME_TYPE = "application/zip"
    private const val COPY_BUFFER_SIZE = 1024 * 1024
    private const val FREE_SPACE_MARGIN_BYTES = 16L * 1024 * 1024

    private fun fileProviderAuthority(context: Context) = "${context.packageName}.exports"

    /**
     * Creates an intent that shares [node] with other apps. For anything but a [TrackNode] this builds a ZIP
     * archive first, which can take a while.
     *
     * @param onProgress invoked with the number of bytes processed so far and the total number of bytes
     */
    suspend fun buildShareIntent(
        context: Context,
        node: RecordingNode,
        onProgress: (Long, Long) -> Unit,
    ): Intent {
        if (node is TrackNode) {
            return buildSendIntent(node.stored.uri, node.stored.mimeType, node.name)
        }

        val zipFile = writeZip(context, node, onProgress)
        val zipUri = FileProvider.getUriForFile(context, fileProviderAuthority(context), zipFile)
        return buildSendIntent(zipUri, ZIP_MIME_TYPE, zipFile.name)
    }

    private fun buildSendIntent(uri: Uri, mimeType: String, label: String): Intent {
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, label)
            clipData = ClipData.newRawUri(label, uri)
            // implicit grants for ACTION_SEND are deprecated since Android 17 and removed in Android 18
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private suspend fun writeZip(context: Context, node: RecordingNode, onProgress: (Long, Long) -> Unit): File = withContext(Dispatchers.IO) {
        val exportDirectory = File(context.cacheDir, EXPORT_DIRECTORY)
        // a previous export might still be read by the app it was shared with, but keeping all of them around
        // would quickly fill up the storage; so only the most recent one is kept.
        exportDirectory.deleteRecursively()
        exportDirectory.mkdirs()

        val tracks = node.allTracks
        val totalBytes = tracks.sumOf { it.stored.sizeInBytes }
        val storageManager = context.getSystemService(StorageManager::class.java)
        val allocatableBytes = storageManager.getAllocatableBytes(storageManager.getUuidForPath(exportDirectory))
        if (allocatableBytes < totalBytes + FREE_SPACE_MARGIN_BYTES) {
            throw InsufficientSpaceException(totalBytes)
        }

        val zipFile = File(exportDirectory, RecordingNames.sanitize(node.path.joinToString(" - ")).ifEmpty { "export" } + ".zip")
        try {
            ZipOutputStream(zipFile.outputStream().buffered(COPY_BUFFER_SIZE)).use { zipOut ->
                // audio barely compresses; storing is much faster and the archive opens instantly in any tool
                zipOut.setLevel(Deflater.NO_COMPRESSION)
                writeDirectoryEntries(zipOut, node)

                val buffer = ByteArray(COPY_BUFFER_SIZE)
                var bytesDone = 0L
                onProgress(bytesDone, totalBytes)
                for (track in tracks) {
                    val entry = ZipEntry(track.path.joinToString("/"))
                    entry.time = track.stored.dateAdded.toEpochMilli()
                    zipOut.putNextEntry(entry)
                    val audioIn = context.contentResolver.openInputStream(track.stored.uri)
                        ?: throw IOException("Could not open ${track.stored.uri}")
                    audioIn.use {
                        while (true) {
                            ensureActive()
                            val nRead = audioIn.read(buffer)
                            if (nRead < 0) {
                                break
                            }
                            zipOut.write(buffer, 0, nRead)
                            bytesDone += nRead
                            onProgress(bytesDone, totalBytes)
                        }
                    }
                    zipOut.closeEntry()
                }
            }
        }
        catch (e: Throwable) {
            zipFile.delete()
            throw e
        }

        zipFile
    }

    /**
     * Adds entries for [node] and all its ancestors and descendants that are not tracks, so that the structure
     * is complete even where a session or take is empty.
     */
    private fun writeDirectoryEntries(zipOut: ZipOutputStream, node: RecordingNode) {
        for (depth in 1 until node.path.size) {
            zipOut.putNextEntry(ZipEntry(node.path.take(depth).joinToString("/", postfix = "/")))
            zipOut.closeEntry()
        }

        fun writeRecursively(current: RecordingNode) {
            if (current is TrackNode) {
                return
            }
            zipOut.putNextEntry(ZipEntry(current.path.joinToString("/", postfix = "/")))
            zipOut.closeEntry()
            current.children.forEach(::writeRecursively)
        }
        writeRecursively(node)
    }

    class InsufficientSpaceException(val bytesRequired: Long) : IOException("Not enough space to export $bytesRequired bytes")
}
