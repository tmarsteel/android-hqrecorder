package io.github.tmarsteel.hqrecorder.library

import android.content.Context
import android.content.SharedPreferences
import io.github.tmarsteel.hqrecorder.util.GsonInSharedPreferencesDelegate.Companion.gsonInSharedPreferences
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Keeps track of the projects and sessions the user has set up, including empty ones (the actual audio lives in
 * the MediaStore, see [MediaStoreRecordings]), and of the project new takes are recorded into.
 *
 * New takes always go into the most recently created session of the current project.
 */
class RecordingLibrary private constructor(appContext: Context) {
    private val preferences: SharedPreferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private var persisted: PersistedLibrary by gsonInSharedPreferences({ preferences }, { PersistedLibrary() })

    @Synchronized
    fun snapshot(): LibrarySnapshot {
        val state = persisted
        return LibrarySnapshot(
            currentProject = state.currentProjectOrDefault,
            projects = state.projectsOrEmpty.map { project ->
                ProjectInfo(
                    name = project.name!!,
                    sessions = project.sessionsOrEmpty
                        .map { SessionInfo(it.name!!, Instant.ofEpochMilli(it.createdAtEpochMillis ?: 0)) }
                        .sortedByDescending { it.createdAt },
                )
            },
        )
    }

    @Synchronized
    fun currentProject(): String = persisted.currentProjectOrDefault

    /**
     * @return the session that the next take would be recorded into, or `null` if a new one will be created.
     */
    @Synchronized
    fun currentSession(): String? {
        val state = persisted
        return state.findProject(state.currentProjectOrDefault)?.latestSession?.name
    }

    /**
     * Makes [name] the current project, creating it if necessary.
     * @return the name of the selected project; can differ from [name] by sanitization or capitalization
     */
    @Synchronized
    fun selectProject(name: String): String? {
        val sanitized = RecordingNames.sanitize(name).ifEmpty { return null }
        var state = persisted
        val existing = state.findProject(sanitized)
        val actualName = existing?.name ?: sanitized
        if (existing == null) {
            state = state.withProject(PersistedProject(actualName, emptyList()))
        }
        persisted = state.copy(currentProject = actualName)
        return actualName
    }

    /**
     * Creates a new session in [projectName], which thereby becomes the one new takes are recorded into.
     * @return the name of the new session; can differ from [name] by sanitization or to avoid duplicates.
     */
    @Synchronized
    fun createSession(projectName: String, name: String, createdAt: Instant = Instant.now()): String? {
        val sanitized = RecordingNames.sanitize(name).ifEmpty { return null }
        val state = persisted
        val project = state.findProject(projectName) ?: PersistedProject(RecordingNames.sanitize(projectName), emptyList())
        val actualName = RecordingNames.makeUnique(sanitized, project.sessionsOrEmpty.map { it.name!! })
        persisted = state.withProject(project.copy(
            sessions = project.sessionsOrEmpty + PersistedSession(actualName, createdAt.toEpochMilli())
        ))
        return actualName
    }

    /**
     * Determines where a take that starts right now goes: the most recent session of the current project. Creates
     * the project and/or session if they don't exist yet.
     */
    @Synchronized
    fun resolveRecordingTarget(now: LocalDateTime = LocalDateTime.now()): RecordingTarget {
        val projectName = selectProject(currentProject())!!
        val sessionName = currentSession()
            ?: createSession(
                projectName,
                RecordingNames.defaultSessionName(now),
                now.atZone(ZoneId.systemDefault()).toInstant(),
            )!!

        return RecordingTarget(projectName, sessionName)
    }

    /**
     * Makes sure a session found on disk is known, without changing the current project.
     */
    @Synchronized
    fun registerExistingSession(projectName: String, sessionName: String, createdAt: Instant) {
        val state = persisted
        val project = state.findProject(projectName) ?: PersistedProject(projectName, emptyList())
        if (project.sessionsOrEmpty.any { it.name.equals(sessionName, ignoreCase = true) }) {
            return
        }
        persisted = state.withProject(project.copy(
            sessions = project.sessionsOrEmpty + PersistedSession(sessionName, createdAt.toEpochMilli())
        ))
    }

    // all fields nullable with defaults so that gson can deal with missing/older data
    private data class PersistedLibrary(
        val currentProject: String? = null,
        val projects: List<PersistedProject>? = null,
    ) {
        val currentProjectOrDefault: String get() = currentProject ?: RecordingNames.UNNAMED_PROJECT
        val projectsOrEmpty: List<PersistedProject> get() = projects.orEmpty().filter { it.name != null }

        fun findProject(name: String) = projectsOrEmpty.find { it.name.equals(name, ignoreCase = true) }

        fun withProject(project: PersistedProject) = copy(
            projects = projectsOrEmpty.filterNot { it.name.equals(project.name, ignoreCase = true) } + project
        )
    }

    private data class PersistedProject(
        val name: String? = null,
        val sessions: List<PersistedSession>? = null,
    ) {
        val sessionsOrEmpty: List<PersistedSession> get() = sessions.orEmpty().filter { it.name != null }
        val latestSession: PersistedSession? get() = sessionsOrEmpty.maxByOrNull { it.createdAtEpochMillis ?: 0 }
    }

    private data class PersistedSession(
        val name: String? = null,
        val createdAtEpochMillis: Long? = null,
    )

    companion object {
        private const val PREFERENCES_NAME = "recording_library"

        @Volatile
        private var instance: RecordingLibrary? = null

        fun get(context: Context): RecordingLibrary {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: RecordingLibrary(context.applicationContext).also { instance = it }
            }
        }
    }
}

data class RecordingTarget(val project: String, val session: String)

data class LibrarySnapshot(
    val currentProject: String,
    val projects: List<ProjectInfo>,
)

data class ProjectInfo(
    val name: String,
    /** newest first */
    val sessions: List<SessionInfo>,
)

data class SessionInfo(
    val name: String,
    val createdAt: Instant,
)
