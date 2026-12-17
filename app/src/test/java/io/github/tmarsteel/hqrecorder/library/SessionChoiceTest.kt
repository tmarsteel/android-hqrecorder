package io.github.tmarsteel.hqrecorder.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class SessionChoiceTest {
    private val zone = ZoneOffset.ofHours(1)

    private fun session(name: String, createdAt: LocalDateTime) = SessionInfo(name, createdAt.atZone(zone).toInstant())

    @Test
    fun usesSessionCreatedOnTheSameDay() {
        val sessions = listOf(
            session("yesterday", LocalDateTime.of(2026, 12, 16, 22, 0)),
            session("this morning", LocalDateTime.of(2026, 12, 17, 9, 0)),
        )

        assertEquals("this morning", RecordingLibrary.chooseSessionForTake(sessions, LocalDateTime.of(2026, 12, 17, 23, 59), zone)?.name)
    }

    @Test
    fun usesTheLatestOfSeveralSessionsFromTheSameDay() {
        val sessions = listOf(
            session("afternoon", LocalDateTime.of(2026, 12, 17, 15, 0)),
            session("morning", LocalDateTime.of(2026, 12, 17, 9, 0)),
        )

        assertEquals("afternoon", RecordingLibrary.chooseSessionForTake(sessions, LocalDateTime.of(2026, 12, 17, 18, 0), zone)?.name)
    }

    @Test
    fun startsNewSessionOnANewDayRegardlessOfSessionNames() {
        val sessions = listOf(
            // named like today, but created yesterday: the metadata counts, not the name
            session("20261217 090000", LocalDateTime.of(2026, 12, 16, 23, 30)),
        )

        assertNull(RecordingLibrary.chooseSessionForTake(sessions, LocalDateTime.of(2026, 12, 17, 0, 10), zone))
        assertNull(RecordingLibrary.chooseSessionForTake(emptyList(), LocalDateTime.of(2026, 12, 17, 0, 10), zone))
    }
}

class ExplicitSessionChoiceTest {
    private val zone = ZoneOffset.ofHours(1)
    private fun at(day: Int, hour: Int) = LocalDateTime.of(2026, 12, day, hour, 0)
    private fun instant(day: Int, hour: Int) = at(day, hour).atZone(zone).toInstant()

    private val sessions = listOf(
        SessionInfo("today", instant(17, 9)),
        SessionInfo("last week", instant(10, 9)),
    )

    @Test
    fun explicitSelectionWinsOnTheDayItWasMade() {
        val selection = ExplicitSessionSelection("LAST WEEK", instant(17, 12))
        assertEquals("last week", RecordingLibrary.chooseSessionForTake(sessions, at(17, 20), zone, selection)?.name)
    }

    @Test
    fun explicitSelectionExpiresTheNextDay() {
        val selection = ExplicitSessionSelection("last week", instant(16, 12))
        assertEquals("today", RecordingLibrary.chooseSessionForTake(sessions, at(17, 20), zone, selection)?.name)
    }

    @Test
    fun explicitSelectionOfAMissingSessionIsIgnored() {
        val selection = ExplicitSessionSelection("deleted", instant(17, 12))
        assertEquals("today", RecordingLibrary.chooseSessionForTake(sessions, at(17, 20), zone, selection)?.name)
    }
}
