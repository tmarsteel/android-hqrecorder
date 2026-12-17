package io.github.tmarsteel.hqrecorder.library

import android.content.Context
import android.os.CancellationSignal
import java.time.Instant

/**
 * A node in the Project -> Session -> Take -> Track hierarchy.
 */
sealed class RecordingNode {
    abstract val name: String

    /** The names of all nodes from the project down to and including this one. */
    abstract val path: List<String>

    abstract val children: List<RecordingNode>

    /** Identifies this node within the tree. */
    val key: String get() = path.joinToString("/") { it.lowercase() }

    open val allTracks: List<TrackNode> get() = children.flatMap { it.allTracks }
}

class ProjectNode(
    override val name: String,
    val sessions: List<SessionNode>,
) : RecordingNode() {
    override val path get() = listOf(name)
    override val children get() = sessions
}

class SessionNode(
    val project: String,
    override val name: String,
    val createdAt: Instant,
    val takes: List<TakeNode>,
) : RecordingNode() {
    override val path get() = listOf(project, name)
    override val children get() = takes
}

class TakeNode(
    val project: String,
    val session: String,
    override val name: String,
    val tracks: List<TrackNode>,
) : RecordingNode() {
    override val path get() = listOf(project, session, name)
    override val children get() = tracks

    val recordedAt: Instant? get() = tracks.minOfOrNull { it.stored.dateAdded }
    val durationMillis: Long get() = tracks.maxOfOrNull { it.stored.durationMillis } ?: 0
}

class TrackNode(
    val project: String,
    val session: String,
    val take: String,
    /** the file name, including extension */
    override val name: String,
    val stored: MediaStoreRecordings.StoredTrack,
) : RecordingNode() {
    override val path get() = listOf(project, session, take, name)
    override val children get() = emptyList<RecordingNode>()
    override val allTracks get() = listOf(this)
}

data class LoadedRecordings(
    /** current project first, then alphabetically */
    val projects: List<ProjectNode>,
    val currentProject: String,
    /** the session new takes are recorded into, `null` if a new one will be created */
    val currentSession: String?,
)

object RecordingTree {
    /**
     * Migrates legacy recordings, then loads the entire hierarchy. Blocking; must not be called from the main thread.
     */
    fun load(context: Context, cancellationSignal: CancellationSignal? = null): LoadedRecordings {
        val library = RecordingLibrary.get(context)
        MediaStoreRecordings.migrateLegacyRecordings(context, library)
        val tracks = MediaStoreRecordings.queryOwnedTracks(context, cancellationSignal)

        // sessions can exist on disk without the library knowing about them, e.g. if the app data was cleared
        tracks
            .mapNotNull { track -> track.location?.let { it to track.dateAdded } }
            .groupBy({ (location, _) -> location.project.lowercase() to location.session.lowercase() })
            .values
            .forEach { tracksInSession ->
                val (location, _) = tracksInSession.first()
                library.registerExistingSession(location.project, location.session, tracksInSession.minOf { it.second })
            }

        val snapshot = library.snapshot()
        return LoadedRecordings(
            build(snapshot, tracks),
            snapshot.currentProject,
            library.currentSession(),
        )
    }

    fun build(library: LibrarySnapshot, tracks: List<MediaStoreRecordings.StoredTrack>): List<ProjectNode> {
        val projects = LinkedHashMap<String, ProjectBuilder>()
        fun project(name: String) = projects.getOrPut(name.lowercase()) { ProjectBuilder(name) }

        for (projectInfo in library.projects) {
            val project = project(projectInfo.name)
            for (sessionInfo in projectInfo.sessions) {
                project.session(sessionInfo.name).createdAt = sessionInfo.createdAt
            }
        }
        project(library.currentProject)

        for (track in tracks) {
            val location = track.location
            if (location != null) {
                project(location.project).session(location.session).take(location.take).tracks.add(track.displayName to track)
                continue
            }

            // not in the hierarchy, probably because migrating a legacy recording failed. Shouldn't get lost, though
            val (legacyTimestamp, legacyLabel) = track.legacyRecordingTimestampAndLabel
                ?: (RecordingNames.UNSORTED_SESSION to track.displayName.removeSuffix(RecordingNames.TRACK_FILE_EXTENSION))
            project(RecordingNames.UNNAMED_PROJECT)
                .session(RecordingNames.UNSORTED_SESSION)
                .take(legacyTimestamp)
                .tracks.add(RecordingNames.trackFileName(legacyLabel) to track)
        }

        return projects.values
            .map { it.build() }
            .sortedWith(
                compareByDescending<ProjectNode> { it.name.equals(library.currentProject, ignoreCase = true) }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            )
    }

    private class ProjectBuilder(val name: String) {
        val sessions = LinkedHashMap<String, SessionBuilder>()
        fun session(name: String) = sessions.getOrPut(name.lowercase()) { SessionBuilder(name) }

        fun build() = ProjectNode(
            name,
            sessions.values
                .map { it.build(name) }
                .sortedByDescending { it.createdAt },
        )
    }

    private class SessionBuilder(val name: String) {
        var createdAt: Instant? = null
        val takes = LinkedHashMap<String, TakeBuilder>()
        fun take(name: String) = takes.getOrPut(name.lowercase()) { TakeBuilder(name) }

        fun build(project: String): SessionNode {
            val takeNodes = takes.values
                .map { it.build(project, name) }
                .sortedWith(
                    compareByDescending<TakeNode> { RecordingNames.parseTakeNumber(it.name) ?: -1 }
                        .thenByDescending { it.name }
                )
            return SessionNode(
                project,
                name,
                createdAt ?: takeNodes.mapNotNull { it.recordedAt }.minOrNull() ?: Instant.EPOCH,
                takeNodes,
            )
        }
    }

    private class TakeBuilder(val name: String) {
        val tracks = ArrayList<Pair<String, MediaStoreRecordings.StoredTrack>>()

        fun build(project: String, session: String): TakeNode {
            // names must be unique, e.g. for exporting. They already are unless tracks from outside the hierarchy
            // are grouped together here
            val usedBaseNames = ArrayList<String>(tracks.size)
            val trackNodes = tracks
                .sortedBy { (_, track) -> track.id }
                .map { (fileName, track) ->
                    val extension = fileName.substring(fileName.lastIndexOf('.').coerceAtLeast(0))
                    val baseName = RecordingNames.makeUnique(fileName.removeSuffix(extension), usedBaseNames)
                    usedBaseNames.add(baseName)
                    TrackNode(project, session, name, baseName + extension, track)
                }
            return TakeNode(project, session, name, trackNodes)
        }
    }
}
