package io.github.tmarsteel.hqrecorder.library

import android.content.Context
import android.util.Log
import io.github.tmarsteel.hqrecorder.recording.WavInputStream
import io.github.tmarsteel.hqrecorder.recording.repairWavFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * The audio of all takes lives in the media directory of the app (`Android/media/<package>` on the shared storage),
 * laid out as `<project>/<session>/<take>/<track>.wav`. That way the hierarchy is visible in file managers and when
 * the device is connected to a PC, too.
 *
 * Takes are recorded into a [PendingTake] first, which lives in a hidden folder on the same volume. Saving and
 * discarding a take as well as deleting recordings just move folders around, so they are quick regardless of how much
 * audio is involved.
 */
class RecordingStorage private constructor(
    private val root: File,
    private val library: RecordingLibrary,
) {
    /**
     * Contains one folder per [PendingTake]: `<id>/<project>/<session>/<track>.wav`. The path has all the
     * information necessary to save the take even if the app crashed while recording.
     */
    private val pendingRoot = File(root, ".pending")

    /** Contents are to be deleted, see [emptyTrash] */
    private val trashRoot = File(root, ".trash")

    /** Ids of the [PendingTake]s this process is still dealing with; all others were left behind by a crash. */
    private val livePendingTakes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Guards all modifications to the hierarchy so that take numbers stay unique. Must only be held for quick
     * operations because takes are saved on the main thread.
     */
    private val writeLock = Any()

    /**
     * Creates the folder for a new take that will belong to [target].
     */
    fun createPendingTake(target: RecordingTarget, trackLabels: List<String>): PendingTake {
        // keeps the takes out of music players
        File(root, ".nomedia").createNewFile()

        val id = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
        livePendingTakes.add(id)
        val trackDirectory = File(pendingRoot, "$id/${target.project}/${target.session}")
        if (!trackDirectory.mkdirs()) {
            livePendingTakes.remove(id)
            throw IOException("Failed to create $trackDirectory")
        }
        return PendingTake(id, trackDirectory, target, RecordingNames.trackFileNames(trackLabels).map { File(trackDirectory, it) })
    }

    /**
     * A take that is being recorded, or that was recorded and neither saved nor discarded yet.
     */
    inner class PendingTake internal constructor(
        private val id: String,
        private val trackDirectory: File,
        private val target: RecordingTarget,
        /** Where to write the audio to, in the order of the track labels. These files don't exist initially. */
        val trackFiles: List<File>,
    ) {
        /**
         * Makes this take part of the hierarchy, as the next take of its session. All [trackFiles] must be closed.
         * @return the name of the take
         */
        fun save(): String {
            synchronized(writeLock) {
                check(id in livePendingTakes) { "Already saved, discarded or abandoned" }
                val takeName = moveIntoHierarchy(trackDirectory, target)
                deleteEmptyDirectories(File(pendingRoot, id))
                livePendingTakes.remove(id)
                return takeName
            }
        }

        /**
         * The audio is moved to the trash; use [emptyTrash] to free the space.
         */
        fun discard() {
            synchronized(writeLock) {
                check(id in livePendingTakes) { "Already saved, discarded or abandoned" }
                moveToTrash(File(pendingRoot, id))
                livePendingTakes.remove(id)
            }
        }

        /**
         * To be used when [save] failed: leaves it to [tidyUp] to save the take later.
         */
        fun abandon() {
            livePendingTakes.remove(id)
        }
    }

    private fun moveIntoHierarchy(trackDirectory: File, target: RecordingTarget): String {
        val sessionDirectory = File(root, "${target.project}/${target.session}")
        val highestNumberOnDisk = sessionDirectory.list().orEmpty()
            .mapNotNull(RecordingNames::parseTakeNumber)
            .maxOrNull()
            ?: 0
        // take numbers are never reused, so that a new take can't overwrite an older, exported one when
        // exports are extracted into the same folder
        val number = max(highestNumberOnDisk, library.highestTakeNumber(target.project, target.session)) + 1
        val takeName = RecordingNames.takeName(number)

        Files.createDirectories(sessionDirectory.toPath())
        Files.move(trackDirectory.toPath(), File(sessionDirectory, takeName).toPath(), StandardCopyOption.ATOMIC_MOVE)
        library.registerTakeNumber(target.project, target.session, number)
        Log.i(LOG_TAG, "Saved $takeName of $target")
        return takeName
    }

    private fun moveToTrash(directory: File) {
        if (!directory.exists()) {
            return
        }
        Files.createDirectories(trashRoot.toPath())
        Files.move(directory.toPath(), File(trashRoot, UUID.randomUUID().toString()).toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Saves takes that were left behind when the app crashed or was killed, and empties the trash. Blocking; must
     * not be called from the main thread.
     */
    fun tidyUp() {
        synchronized(writeLock) {
            pendingRoot.subdirectories()
                .filter { it.name !in livePendingTakes }
                .sortedBy { it.name } // starts with a timestamp
                .forEach { pendingDirectory ->
                    try {
                        saveAbandonedTake(pendingDirectory)
                    }
                    catch (e: Exception) {
                        // stays where it is and is retried next time
                        Log.e(LOG_TAG, "Failed to save the abandoned take $pendingDirectory", e)
                    }
                }
        }
        emptyTrash()
    }

    private fun saveAbandonedTake(pendingDirectory: File) {
        for (trackDirectory in pendingDirectory.subdirectories().flatMap { it.subdirectories() }) {
            val (withAudio, withoutAudio) = trackDirectory.listFiles().orEmpty().partition(::repairWavFile)
            withoutAudio.forEach { it.delete() }
            if (withAudio.isEmpty()) {
                continue
            }

            val target = RecordingTarget(trackDirectory.parentFile!!.name, trackDirectory.name)
            library.registerExistingSession(
                target.project,
                target.session,
                Instant.ofEpochMilli(withAudio.minOf { it.lastModified() }),
            )
            moveIntoHierarchy(trackDirectory, target)
        }
        deleteEmptyDirectories(pendingDirectory)
    }

    /**
     * Permanently deletes everything that was discarded or deleted. Can take a while; should not be called from the
     * main thread.
     */
    fun emptyTrash() {
        trashRoot.listFiles().orEmpty().forEach {
            if (!it.deleteRecursively()) {
                // is retried next time
                Log.w(LOG_TAG, "Failed to delete $it")
            }
        }
    }

    /**
     * Permanently deletes all recordings in [node] (a project, session or take) from the device and removes deleted
     * projects and sessions from the [RecordingLibrary]. Blocking; must not be called from the main thread.
     */
    fun delete(node: RecordingNode) {
        require(node !is TrackNode) { "Deleting single tracks is not supported" }

        synchronized(writeLock) {
            moveToTrash(File(root, node.path.joinToString("/")))
            when (node) {
                is ProjectNode -> library.deleteProject(node.name)
                is SessionNode -> library.deleteSession(node.project, node.name)
                is TakeNode, is TrackNode -> { /* the library doesn't know about takes */ }
            }
        }
        Log.i(LOG_TAG, "Deleted ${node.path}")
        emptyTrash()
    }

    /**
     * @return the tracks of all saved takes. Blocking; must not be called from the main thread.
     */
    fun loadTracks(): List<StoredTrack> {
        return root.subdirectories().flatMap { project ->
            project.subdirectories().flatMap { session ->
                session.subdirectories().flatMap { take ->
                    take.listFiles().orEmpty()
                        .filter { it.isFile && !it.isHidden && it.name.endsWith(RecordingNames.TRACK_FILE_EXTENSION, ignoreCase = true) }
                        .map { StoredTrack.fromFile(it, project.name, session.name, take.name) }
                }
            }
        }
    }

    private fun File.subdirectories(): List<File> = listFiles().orEmpty().filter { it.isDirectory && !it.isHidden }

    private fun deleteEmptyDirectories(directory: File) {
        // File.delete doesn't delete directories that still contain something
        directory.walkBottomUp().filter { it.isDirectory }.forEach { it.delete() }
    }

    data class StoredTrack(
        val file: File,
        val project: String,
        val session: String,
        val take: String,
        val recordedAt: Instant,
        val sizeInBytes: Long,
        /** `null` if the file is damaged */
        val audio: AudioProperties?,
    ) {
        companion object {
            fun fromFile(file: File, project: String, session: String, take: String): StoredTrack {
                val audio = try {
                    AudioProperties.ofWavFile(file)
                }
                catch (e: IOException) {
                    Log.w(LOG_TAG, "Can't read the format of $file", e)
                    null
                }
                return StoredTrack(file, project, session, take, Instant.ofEpochMilli(file.lastModified()), file.length(), audio)
            }
        }
    }

    data class AudioProperties(
        val sampleRate: Int,
        val bitsPerSample: Int,
        val durationMillis: Long,
    ) {
        companion object {
            fun ofWavFile(file: File): AudioProperties = file.inputStream().buffered(128).use { fileIn ->
                val wavIn = WavInputStream(fileIn)
                val sampleRate = wavIn.sampleRate.toInt()
                val bytesPerSecond = sampleRate.toLong() * wavIn.frameSizeInBytes
                AudioProperties(
                    sampleRate,
                    wavIn.sampleSizeInBytes * 8,
                    // the header is so small that it doesn't matter
                    if (bytesPerSecond > 0) file.length() * 1000 / bytesPerSecond else 0,
                )
            }
        }
    }

    companion object {
        private const val LOG_TAG = "RecordingStorage"

        const val TRACK_MIME_TYPE = "audio/x-wav"

        @Volatile
        private var instance: RecordingStorage? = null

        /**
         * @throws IOException if the shared storage is not available
         */
        fun get(context: Context): RecordingStorage {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: create(context).also { instance = it }
            }
        }

        /**
         * @return an instance that doesn't know about the [PendingTake]s of any other instance, as if the app had
         * just been started
         */
        internal fun create(context: Context): RecordingStorage {
            return RecordingStorage(rootDirectory(context), RecordingLibrary.get(context))
        }

        internal fun rootDirectory(context: Context): File {
            // deprecated in favor of the MediaStore, which is not wanted here. In contrast to getExternalFilesDir(),
            // file managers can access this directory.
            @Suppress("DEPRECATION")
            return context.externalMediaDirs.firstOrNull()
                ?: throw IOException("The shared storage is not available")
        }
    }
}
