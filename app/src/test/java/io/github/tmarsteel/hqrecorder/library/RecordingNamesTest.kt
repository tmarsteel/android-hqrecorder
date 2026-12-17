package io.github.tmarsteel.hqrecorder.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class RecordingNamesTest {
    @Test
    fun defaultSessionNameIsDateAndTimeWithoutSeparators() {
        assertEquals("20261217 090507", RecordingNames.defaultSessionName(LocalDateTime.of(2026, 12, 17, 9, 5, 7)))
    }

    @Test
    fun sanitizeRemovesCharactersIllegalOnWindows() {
        assertEquals("AC_DC _ Live_ 1_2", RecordingNames.sanitize("AC/DC | Live: 1\\2"))
        assertEquals("what_", RecordingNames.sanitize("what?"))
        assertEquals("trailing", RecordingNames.sanitize("  trailing. . "))
        assertEquals("hidden", RecordingNames.sanitize("..hidden"))
        assertEquals("CON_", RecordingNames.sanitize("con").uppercase())
        assertEquals("", RecordingNames.sanitize(" . "))
    }

    @Test
    fun takeNamesRoundTrip() {
        assertEquals("Take 007", RecordingNames.takeName(7))
        assertEquals(7, RecordingNames.parseTakeNumber("Take 007"))
        assertEquals(1234, RecordingNames.parseTakeNumber(RecordingNames.takeName(1234)))
        assertNull(RecordingNames.parseTakeNumber("20240101_120000"))
    }

    @Test
    fun trackFileNamesAreUniqueWithinTake() {
        assertEquals(
            listOf("Guitar.wav", "guitar (2).wav", "Track.wav", "Track (2).wav", "Vocals.wav"),
            RecordingNames.trackFileNames(listOf("Guitar", "guitar", "", " ", "Vocals")),
        )
    }

    @Test
    fun makeUniqueIsCaseInsensitive() {
        assertEquals("Session (3)", RecordingNames.makeUnique("Session", listOf("session", "SESSION (2)")))
        assertEquals("Other", RecordingNames.makeUnique("Other", listOf("session")))
    }
}
