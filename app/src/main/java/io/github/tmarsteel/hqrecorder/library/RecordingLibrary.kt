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
 * New takes go into the session of the current project that was created on the same day (by its creation
 * timestamp, not its name); if there is none, a new session is created for the day. The user can override this by
 * explicitly selecting a session, which lasts until the end of the day. See [chooseSessionForTake].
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
     * @return the session that a take started at [now] would be recorded into, or `null` if a new one will be created.
     */
    @Synchronized
    fun currentSession(now: LocalDateTime = LocalDateTime.now()): String? = currentTarget(now).session

    /**
     * @return where a take started at [now] would be recorded into
     */
    @Synchronized
    fun currentTarget(now: LocalDateTime = LocalDateTime.now()): TargetPreview {
        val state = persisted
        val project = state.findProject(state.currentProjectOrDefault)
        val sessions = project
            ?.sessionsOrEmpty
            .orEmpty()
            .map { SessionInfo(it.name!!, Instant.ofEpochMilli(it.createdAtEpochMillis ?: 0)) }
        val explicitSelection = project?.selectedSession?.let { selectedSession ->
            ExplicitSessionSelection(selectedSession, Instant.ofEpochMilli(project.selectedSessionAtEpochMillis ?: 0))
        }
        val session = chooseSessionForTake(sessions, now, explicitSelection = explicitSelection)
        return TargetPreview(
            project = state.currentProjectOrDefault,
            session = session?.name,
            sessionSelectedExplicitly = session != null && explicitSelection?.session.equals(session.name, ignoreCase = true),
        )
    }

    /**
     * Makes takes of the current project go into [sessionName] until the end of the day, regardless of when
     * it was created.
     * @param sessionName `null` to go back to choosing the session automatically
     */
    @Synchronized
    fun selectSession(sessionName: String?, now: Instant = Instant.now()) {
        val state = persisted
        val project = state.findProject(state.currentProjectOrDefault)
            ?: PersistedProject(state.currentProjectOrDefault, emptyList())
        val actualSessionName = sessionName?.let { name ->
            project.sessionsOrEmpty.find { it.name.equals(name, ignoreCase = true) }?.name
                ?: return
        }
        persisted = state.withProject(project.copy(
            selectedSession = actualSessionName,
            selectedSessionAtEpochMillis = actualSessionName?.let { now.toEpochMilli() },
        ))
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
     * Creates a new session in [projectName], which thereby becomes the one new takes are recorded into
     * (it is the latest session of the day, and an explicit session selection is reset).
     * @return the name of the new session; can differ from [name] by sanitization or to avoid duplicates.
     */
    @Synchronized
    fun createSession(projectName: String, name: String, createdAt: Instant = Instant.now()): String? {
        val sanitized = RecordingNames.sanitize(name).ifEmpty { return null }
        val state = persisted
        val project = state.findProject(projectName) ?: PersistedProject(RecordingNames.sanitize(projectName), emptyList())
        val actualName = RecordingNames.makeUnique(sanitized, project.sessionsOrEmpty.map { it.name!! })
        persisted = state.withProject(project.copy(
            sessions = project.sessionsOrEmpty + PersistedSession(actualName, createdAt.toEpochMilli()),
            selectedSession = null,
            selectedSessionAtEpochMillis = null,
        ))
        return actualName
    }

    /**
     * Determines where a take that starts at [now] goes, see [currentSession]. Creates the project and/or session
     * if they don't exist yet.
     */
    @Synchronized
    fun resolveRecordingTarget(now: LocalDateTime = LocalDateTime.now()): RecordingTarget {
        val projectName = selectProject(currentProject())!!
        val sessionName = currentSession(now)
            ?: createSession(
                projectName,
                RecordingNames.defaultSessionName(now),
                now.atZone(ZoneId.systemDefault()).toInstant(),
            )!!

        return RecordingTarget(projectName, sessionName)
    }

    /**
     * Forgets about a project and all its sessions. Doesn't touch any recordings, see [MediaStoreRecordings.delete].
     * If it is the current project, [RecordingNames.UNNAMED_PROJECT] becomes the current one.
     */
    @Synchronized
    fun deleteProject(projectName: String) {
        val state = persisted
        persisted = state.copy(
            projects = state.projectsOrEmpty.filterNot { it.name.equals(projectName, ignoreCase = true) },
            currentProject = state.currentProject.takeUnless { it.equals(projectName, ignoreCase = true) },
        )
    }

    /**
     * @return the highest take number ever used in the session, even if that take was deleted since; 0 if unknown
     */
    @Synchronized
    fun highestTakeNumber(projectName: String, sessionName: String): Int {
        return persisted.findProject(projectName)
            ?.sessionsOrEmpty
            ?.find { it.name.equals(sessionName, ignoreCase = true) }
            ?.highestTakeNumber
            ?: 0
    }

    /**
     * Remembers that take number [takeNumber] was used in the session, see [highestTakeNumber].
     */
    @Synchronized
    fun registerTakeNumber(projectName: String, sessionName: String, takeNumber: Int) {
        val state = persisted
        val project = state.findProject(projectName) ?: return
        persisted = state.withProject(project.copy(
            sessions = project.sessionsOrEmpty.map { session ->
                if (session.name.equals(sessionName, ignoreCase = true) && (session.highestTakeNumber ?: 0) < takeNumber) {
                    session.copy(highestTakeNumber = takeNumber)
                } else session
            }
        ))
    }

    /**
     * Forgets about a session. Doesn't touch any recordings, see [MediaStoreRecordings.delete].
     */
    @Synchronized
    fun deleteSession(projectName: String, sessionName: String) {
        val state = persisted
        val project = state.findProject(projectName) ?: return
        val selectionIsDeleted = project.selectedSession.equals(sessionName, ignoreCase = true)
        persisted = state.withProject(project.copy(
            sessions = project.sessionsOrEmpty.filterNot { it.name.equals(sessionName, ignoreCase = true) },
            selectedSession = project.selectedSession.takeUnless { selectionIsDeleted },
            selectedSessionAtEpochMillis = project.selectedSessionAtEpochMillis.takeUnless { selectionIsDeleted },
        ))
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
        /** see [selectSession] */
        val selectedSession: String? = null,
        val selectedSessionAtEpochMillis: Long? = null,
    ) {
        val sessionsOrEmpty: List<PersistedSession> get() = sessions.orEmpty().filter { it.name != null }
    }

    private data class PersistedSession(
        val name: String? = null,
        val createdAtEpochMillis: Long? = null,
        /** see [highestTakeNumber] */
        val highestTakeNumber: Int? = null,
    )

    companion object {
        private const val PREFERENCES_NAME = "recording_library"

        /**
         * @return the session a take started at [now] belongs into: the explicitly selected one if that selection
         * was made on the same calendar day; otherwise the latest session created on the same calendar day;
         * or `null` if there is none and a new session should be created.
         */
        internal fun chooseSessionForTake(
            sessions: List<SessionInfo>,
            now: LocalDateTime,
            zone: ZoneId = ZoneId.systemDefault(),
            explicitSelection: ExplicitSessionSelection? = null,
        ): SessionInfo? {
            if (explicitSelection != null && explicitSelection.selectedAt.atZone(zone).toLocalDate() == now.toLocalDate()) {
                sessions.find { it.name.equals(explicitSelection.session, ignoreCase = true) }?.let { return it }
            }

            return sessions
                .filter { it.createdAt.atZone(zone).toLocalDate() == now.toLocalDate() }
                .maxByOrNull { it.createdAt }
        }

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

data class TargetPreview(
    val project: String,
    /** `null` if a new session will be created */
    val session: String?,
    /** whether [session] was chosen by the user rather than automatically */
    val sessionSelectedExplicitly: Boolean,
)

data class ExplicitSessionSelection(val session: String, val selectedAt: Instant)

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
