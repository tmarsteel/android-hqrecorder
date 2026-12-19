package io.github.tmarsteel.hqrecorder.library

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class RecordingTreeTest {
    @Test
    fun buildsHierarchyFromLibraryAndStoredTracks() {
        val library = LibrarySnapshot(
            currentProject = "Band",
            projects = listOf(
                ProjectInfo("Band", listOf(
                    SessionInfo("Rehearsal 2", Instant.ofEpochSecond(2000)),
                    SessionInfo("Empty session", Instant.ofEpochSecond(1500)),
                    SessionInfo("Rehearsal 1", Instant.ofEpochSecond(1000)),
                )),
                ProjectInfo("Album", emptyList()),
            ),
        )
        val tracks = listOf(
            storedTrack("Band", "Rehearsal 1", "Take 001", "Drums.wav"),
            storedTrack("Band", "Rehearsal 1", "Take 001", "Bass.wav"),
            storedTrack("Band", "Rehearsal 1", "Take 002", "Drums.wav"),
            storedTrack("band", "Rehearsal 2", "Take 001", "Drums.wav"),
            storedTrack("Zebra", "Found on disk", "Take 001", "Drums.wav"),
        )

        val projects = RecordingTree.build(library, tracks)

        assertEquals(listOf("Band", "Album", "Zebra"), projects.map { it.name })
        val band = projects[0]
        assertEquals(listOf("Rehearsal 2", "Empty session", "Rehearsal 1"), band.sessions.map { it.name })
        assertEquals(listOf("Take 002", "Take 001"), band.sessions[2].takes.map { it.name })
        assertEquals(listOf("Bass.wav", "Drums.wav"), band.sessions[2].takes[1].tracks.map { it.name })
        assertEquals(
            listOf("Band", "Rehearsal 1", "Take 001", "Drums.wav"),
            band.sessions[2].takes[1].tracks[1].path,
        )
        assertEquals(4, band.allTracks.size)
    }
}
