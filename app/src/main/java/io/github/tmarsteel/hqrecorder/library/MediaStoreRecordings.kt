package io.github.tmarsteel.hqrecorder.library

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * The audio of all takes lives in the shared MediaStore, laid out as
 * `Recordings/HQRecorder/<project>/<session>/<take>/<track>.wav`. That way the hierarchy is visible
 * in file managers and when the device is connected to a PC, too.
 */
object MediaStoreRecordings {
    private const val LOG_TAG = "MediaStoreRecordings"

    /** [Environment.DIRECTORY_RECORDINGS] is not a compile-time constant, but its value is fixed */
    const val ROOT_RELATIVE_PATH = "Recordings/HQRecorder/"

    private val COLLECTION: Uri get() = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

    private const val COLUMN_SAMPLE_RATE = "samplerate"
    private const val COLUMN_BITS_PER_SAMPLE = "bits_per_sample"
    private val PROJECTION = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DURATION,
        MediaStore.MediaColumns.MIME_TYPE,
        COLUMN_SAMPLE_RATE,
        COLUMN_BITS_PER_SAMPLE,
    )

    /** How the app named files before the project/session/take hierarchy existed: `20240131_235959_<label>.wav` */
    private val LEGACY_FILE_NAME = Regex("^(\\d{8}_\\d{6})_(.*)\\.wav$", RegexOption.IGNORE_CASE)
    private val LEGACY_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss", Locale.ROOT)

    /**
     * Guards all modifications to the hierarchy in the MediaStore so that take numbers stay unique.
     */
    private val writeLock = Any()

    fun queryOwnedTracks(context: Context, cancellationSignal: CancellationSignal? = null): List<StoredTrack> {
        val cursor = context.contentResolver.query(
            COLLECTION,
            PROJECTION,
            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.IS_TRASHED} = 0",
            arrayOf(context.packageName),
            "${MediaStore.MediaColumns._ID} ASC",
            cancellationSignal,
        ) ?: throw IOException("Failed to query the MediaStore")

        return cursor.use {
            val tracks = ArrayList<StoredTrack>(cursor.count)
            while (cursor.moveToNext()) {
                tracks.add(StoredTrack.fromCursor(cursor))
            }
            tracks
        }
    }

    /**
     * Copies the given track files into the MediaStore as a new take of the session [target].
     *
     * @param takeName the name of the take; if `null`, the next free take number in the session is used
     * @param onTrackStored invoked after each track file was successfully copied
     * @return the name of the take
     */
    fun storeTake(
        context: Context,
        target: RecordingTarget,
        takeName: String?,
        trackFiles: List<Pair<File, String>>,
        onTrackStored: (File) -> Unit,
    ): String {
        synchronized(writeLock) {
            val library = RecordingLibrary.get(context)
            val actualTakeName = takeName ?: run {
                // take numbers are never reused, so that a new take can't overwrite an older, exported one when
                // exports are extracted into the same folder
                val nextNumber = maxOf(
                    RecordingNames.parseTakeNumber(nextTakeName(queryOwnedTracks(context), target))!!,
                    library.highestTakeNumber(target.project, target.session) + 1,
                )
                library.registerTakeNumber(target.project, target.session, nextNumber)
                RecordingNames.takeName(nextNumber)
            }
            val relativePath = relativePathOf(target.project, target.session, actualTakeName)
            val fileNames = RecordingNames.trackFileNames(trackFiles.map { (_, trackLabel) -> trackLabel })
            for ((file, fileName) in trackFiles.map { it.first }.zip(fileNames)) {
                try {
                    insertTrack(context, relativePath, fileName, file)
                    onTrackStored(file)
                }
                catch (e: Exception) {
                    // the temporary file is kept, so the data isn't lost entirely
                    Log.e(LOG_TAG, "Failed to store ${file.absolutePath} in $relativePath", e)
                }
            }
            return actualTakeName
        }
    }

    private fun nextTakeName(existingTracks: List<StoredTrack>, target: RecordingTarget): String {
        val highestTakeNumber = existingTracks
            .mapNotNull { it.location }
            .filter { it.project.equals(target.project, ignoreCase = true) && it.session.equals(target.session, ignoreCase = true) }
            .mapNotNull { RecordingNames.parseTakeNumber(it.take) }
            .maxOrNull()
            ?: 0

        return RecordingNames.takeName(highestTakeNumber + 1)
    }

    private fun insertTrack(context: Context, relativePath: String, displayName: String, source: File) {
        val resolver = context.contentResolver
        val mediaUri = resolver.insert(COLLECTION, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.IS_RECORDING, 1)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("MediaStore refused to create $relativePath$displayName")

        try {
            resolver.openOutputStream(mediaUri, "w")!!.use { mediaStoreOut ->
                source.inputStream().use { it.copyTo(mediaStoreOut) }
            }
            resolver.update(mediaUri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
        }
        catch (e: Throwable) {
            resolver.delete(mediaUri, null, null)
            throw e
        }
        Log.i(LOG_TAG, "Copied ${source.absolutePath} to $mediaUri ($relativePath$displayName, ${source.length()} bytes)")
    }

    /**
     * Moves recordings made by app versions that stored all tracks flat into `Music/` into the hierarchy,
     * see [planLegacyMigration].
     *
     * @return whether any file was moved
     */
    fun migrateLegacyRecordings(context: Context, library: RecordingLibrary): Boolean {
        synchronized(writeLock) {
            val plan = planLegacyMigration(queryOwnedTracks(context))
            for (session in plan) {
                library.registerExistingSession(
                    RecordingNames.UNNAMED_PROJECT,
                    session.name,
                    session.startedAt.atZone(ZoneId.systemDefault()).toInstant(),
                )
                for (move in session.moves) {
                    try {
                        context.contentResolver.update(move.track.uri, ContentValues().apply {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, move.relativePath)
                            put(MediaStore.MediaColumns.DISPLAY_NAME, move.displayName)
                        }, null, null)
                        Log.i(LOG_TAG, "Migrated ${move.track.relativePath}${move.track.displayName} to ${move.relativePath}${move.displayName}")
                    }
                    catch (e: Exception) {
                        // the file stays where it is and will show up as unsorted; migration is retried next time
                        Log.e(LOG_TAG, "Failed to migrate ${move.track.uri}", e)
                    }
                }
            }

            return plan.isNotEmpty()
        }
    }

    /**
     * Plans how to sort recordings made by app versions that stored all tracks flat into `Music/`, named
     * `<timestamp>_<label>.wav`, into the hierarchy: they go into the project [RecordingNames.UNNAMED_PROJECT], one
     * session per recording day (named after the first take of that day), one take per recording timestamp.
     *
     * @param allTracks all tracks currently in the MediaStore, so take numbers continue where an earlier,
     * interrupted migration left off.
     */
    internal fun planLegacyMigration(allTracks: List<StoredTrack>): List<PlannedLegacySession> {
        val legacyTakes = allTracks
            .filter { !it.isInHierarchyRoot }
            .mapNotNull { track ->
                val (timestamp, label) = track.legacyRecordingTimestampAndLabel ?: return@mapNotNull null
                val recordedAt = try {
                    LocalDateTime.parse(timestamp, LEGACY_TIMESTAMP_FORMAT)
                } catch (_: DateTimeParseException) {
                    return@mapNotNull null
                }
                LegacyTrack(track, recordedAt, label)
            }
            .groupBy { it.recordedAt }
            .toSortedMap()

        return legacyTakes.entries
            .groupBy { (recordedAt, _) -> recordedAt.toLocalDate() }
            .values
            .map { takes ->
                val sessionStartedAt = takes.first().key
                val target = RecordingTarget(RecordingNames.UNNAMED_PROJECT, RecordingNames.defaultSessionName(sessionStartedAt))
                var nextTakeNumber = RecordingNames.parseTakeNumber(nextTakeName(allTracks, target))!!
                val moves = takes.flatMap { (_, tracksInTake) ->
                    val relativePath = relativePathOf(target.project, target.session, RecordingNames.takeName(nextTakeNumber++))
                    val sortedTracks = tracksInTake.sortedBy { it.track.id }
                    sortedTracks.zip(RecordingNames.trackFileNames(sortedTracks.map { it.label })) { legacyTrack, fileName ->
                        PlannedMove(legacyTrack.track, relativePath, fileName)
                    }
                }
                PlannedLegacySession(target.session, sessionStartedAt, moves)
            }
    }

    internal data class PlannedLegacySession(val name: String, val startedAt: LocalDateTime, val moves: List<PlannedMove>)
    internal data class PlannedMove(val track: StoredTrack, val relativePath: String, val displayName: String)

    /**
     * Permanently deletes all recordings in [node] (a project, session or take) from the device and removes deleted
     * projects and sessions from [library].
     *
     * @return the number of tracks that could not be deleted; if not 0, projects and sessions are kept
     */
    fun delete(context: Context, library: RecordingLibrary, node: RecordingNode): Int {
        require(node !is TrackNode) { "Deleting single tracks is not supported" }

        synchronized(writeLock) {
            // includes takes that were stored after the tree was loaded
            val tracksOnDisk = queryOwnedTracks(context).filter { track ->
                val location = track.location ?: return@filter false
                listOf(location.project, location.session, location.take)
                    .zip(node.path)
                    .all { (actual, expected) -> actual.equals(expected, ignoreCase = true) }
            }
            val trackUris = (node.allTracks.map { it.stored.uri } + tracksOnDisk.map { it.uri }).distinct()

            var nFailed = 0
            for (uri in trackUris) {
                try {
                    context.contentResolver.delete(uri, null, null)
                }
                catch (e: Exception) {
                    Log.e(LOG_TAG, "Failed to delete $uri", e)
                    nFailed++
                }
            }
            if (nFailed == 0) {
                when (node) {
                    is ProjectNode -> library.deleteProject(node.name)
                    is SessionNode -> library.deleteSession(node.project, node.name)
                    is TakeNode, is TrackNode -> { /* the library doesn't know about takes */ }
                }
            }
            Log.i(LOG_TAG, "Deleted ${node.path} (${trackUris.size - nFailed} of ${trackUris.size} tracks)")
            return nFailed
        }
    }

    private fun relativePathOf(project: String, session: String, take: String): String {
        return "$ROOT_RELATIVE_PATH$project/$session/$take/"
    }

    private data class LegacyTrack(val track: StoredTrack, val recordedAt: LocalDateTime, val label: String)

    data class StoredTrack(
        val id: Long,
        val displayName: String,
        val relativePath: String,
        val dateAdded: Instant,
        val sizeInBytes: Long,
        val durationMillis: Long,
        val mimeType: String,
        val sampleRate: Int,
        val bitsPerSample: Int,
    ) {
        val uri: Uri get() = ContentUris.withAppendedId(COLLECTION, id)

        val isInHierarchyRoot: Boolean get() = relativePath.startsWith(ROOT_RELATIVE_PATH, ignoreCase = true)

        /**
         * Where in the hierarchy this track is, or `null` if it isn't stored according to the hierarchy.
         */
        val location: Location? by lazy {
            if (!isInHierarchyRoot) {
                return@lazy null
            }
            val segments = relativePath.substring(ROOT_RELATIVE_PATH.length).split('/').filter { it.isNotEmpty() }
            if (segments.size != 3) {
                return@lazy null
            }
            Location(segments[0], segments[1], segments[2])
        }

        /**
         * Recording timestamp and track label if the file is named according to the pre-hierarchy scheme
         */
        val legacyRecordingTimestampAndLabel: Pair<String, String>? get() {
            return LEGACY_FILE_NAME.matchEntire(displayName)?.let { it.groupValues[1] to it.groupValues[2] }
        }

        data class Location(val project: String, val session: String, val take: String)

        companion object {
            fun fromCursor(cursor: Cursor): StoredTrack {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                return StoredTrack(
                    id = id,
                    displayName = cursor.getStringOrNull(MediaStore.MediaColumns.DISPLAY_NAME) ?: "",
                    relativePath = cursor.getStringOrNull(MediaStore.MediaColumns.RELATIVE_PATH) ?: "",
                    dateAdded = Instant.ofEpochSecond(cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED))),
                    sizeInBytes = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
                    durationMillis = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)),
                    mimeType = cursor.getStringOrNull(MediaStore.MediaColumns.MIME_TYPE) ?: "audio/x-wav",
                    sampleRate = cursor.getInt(cursor.getColumnIndexOrThrow(COLUMN_SAMPLE_RATE)),
                    bitsPerSample = cursor.getInt(cursor.getColumnIndexOrThrow(COLUMN_BITS_PER_SAMPLE)),
                )
            }

            private fun Cursor.getStringOrNull(column: String): String? {
                val index = getColumnIndexOrThrow(column)
                return if (isNull(index)) null else getString(index)
            }
        }
    }
}
