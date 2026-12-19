package io.github.tmarsteel.hqrecorder.library

import android.content.Context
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

    val recordedAt: Instant? get() = tracks.minOfOrNull { it.stored.recordedAt }
    val durationMillis: Long get() = tracks.maxOfOrNull { it.stored.audio?.durationMillis ?: 0 } ?: 0
}

class TrackNode(
    val project: String,
    val session: String,
    val take: String,
    /** the file name, including extension */
    override val name: String,
    val stored: RecordingStorage.StoredTrack,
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
     * Saves takes left behind by a crash, then loads the entire hierarchy. Blocking; must not be called from the
     * main thread.
     */
    fun load(context: Context): LoadedRecordings {
        val library = RecordingLibrary.get(context)
        val storage = RecordingStorage.get(context)
        storage.tidyUp()
        val tracks = storage.loadTracks()

        // sessions can exist on disk without the library knowing about them, e.g. if the app data was cleared
        tracks
            .groupBy { it.project.lowercase() to it.session.lowercase() }
            .values
            .forEach { tracksInSession ->
                val track = tracksInSession.first()
                library.registerExistingSession(track.project, track.session, tracksInSession.minOf { it.recordedAt })
            }

        val snapshot = library.snapshot()
        return LoadedRecordings(
            build(snapshot, tracks),
            snapshot.currentProject,
            library.currentSession(),
        )
    }

    fun build(library: LibrarySnapshot, tracks: List<RecordingStorage.StoredTrack>): List<ProjectNode> {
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
            project(track.project).session(track.session).take(track.take).tracks.add(track)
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
        val tracks = ArrayList<RecordingStorage.StoredTrack>()

        fun build(project: String, session: String): TakeNode {
            val trackNodes = tracks
                .map { TrackNode(project, session, name, it.file.name, it) }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            return TakeNode(project, session, name, trackNodes)
        }
    }
}
