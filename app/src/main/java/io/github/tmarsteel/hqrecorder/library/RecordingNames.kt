package io.github.tmarsteel.hqrecorder.library

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Naming rules for the Project -> Session -> Take -> Track hierarchy. All names produced here are used verbatim
 * as folder/file names, both on the device and in exported archives, so they must be valid on Windows, macOS and
 * Linux alike.
 */
object RecordingNames {
    const val UNNAMED_PROJECT = "Unnamed Project"

    /** Recordings that couldn't be sorted into the hierarchy (e.g. a failed migration) are shown under this session. */
    const val UNSORTED_SESSION = "Unsorted"

    private const val MAX_NAME_LENGTH = 100

    private val ILLEGAL_CHARACTERS = Regex("[\\u0000-\\u001F<>:\"/\\\\|?*]")
    private val WINDOWS_RESERVED_NAMES = Regex("^(CON|PRN|AUX|NUL|COM\\d|LPT\\d)(\\..*)?$", RegexOption.IGNORE_CASE)

    /**
     * Date and time without separators (colons are not allowed in file names on Windows), e.g. `20261217 143005`.
     */
    private val SESSION_NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd HHmmss", Locale.ROOT)

    private val TAKE_NAME_PATTERN = Regex("^Take (\\d+)$", RegexOption.IGNORE_CASE)

    const val TRACK_FILE_EXTENSION = ".wav"

    /**
     * @return [raw], modified so it is usable as a file/folder name on all common platforms. Can be empty.
     */
    fun sanitize(raw: String): String {
        var name = raw
            .replace(ILLEGAL_CHARACTERS, "_")
            .trim()
            .trimStart('.') // leading dots hide files on unix-like systems
            .take(MAX_NAME_LENGTH)
            .trimEnd('.', ' ') // windows silently drops trailing dots and spaces

        if (WINDOWS_RESERVED_NAMES.matches(name)) {
            name = "${name}_"
        }

        return name
    }

    fun defaultSessionName(startedAt: LocalDateTime): String = SESSION_NAME_FORMAT.format(startedAt)

    fun takeName(number: Int): String = String.format(Locale.ROOT, "Take %03d", number)

    /**
     * @return the number of a take named according to [takeName], or `null` if the name doesn't follow that scheme.
     */
    fun parseTakeNumber(takeName: String): Int? = TAKE_NAME_PATTERN.matchEntire(takeName)?.groupValues?.get(1)?.toIntOrNull()

    fun trackFileName(trackLabel: String): String = trackBaseName(trackLabel) + TRACK_FILE_EXTENSION

    /**
     * @return file names for all the tracks of one take, in the same order; unique even if labels are not.
     */
    fun trackFileNames(trackLabels: List<String>): List<String> {
        val usedBaseNames = ArrayList<String>(trackLabels.size)
        return trackLabels.map { label ->
            val baseName = makeUnique(trackBaseName(label), usedBaseNames)
            usedBaseNames.add(baseName)
            baseName + TRACK_FILE_EXTENSION
        }
    }

    private fun trackBaseName(trackLabel: String) = sanitize(trackLabel).ifEmpty { "Track" }

    /**
     * @return [candidate], or [candidate] with a numeric suffix such that it doesn't (case-insensitively) collide
     * with any of [existing].
     */
    fun makeUnique(candidate: String, existing: Collection<String>): String {
        fun isTaken(name: String) = existing.any { it.equals(name, ignoreCase = true) }

        if (!isTaken(candidate)) {
            return candidate
        }
        return generateSequence(2) { it + 1 }
            .map { "$candidate ($it)" }
            .first { !isTaken(it) }
    }
}
