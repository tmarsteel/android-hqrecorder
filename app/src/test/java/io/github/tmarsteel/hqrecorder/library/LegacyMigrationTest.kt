package io.github.tmarsteel.hqrecorder.library

import io.github.tmarsteel.hqrecorder.library.MediaStoreRecordings.ROOT_RELATIVE_PATH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class LegacyMigrationTest {
    @Test
    fun groupsLegacyFilesIntoSessionsPerDayAndTakesPerTimestamp() {
        val day1Take1Vocals = storedTrack("Music/", "20240301_101500_Vocals.wav")
        val day1Take1Guitar = storedTrack("Music/", "20240301_101500_Guitar.wav")
        val day1Take2Vocals = storedTrack("Music/", "20240301_103000_Vocals.wav")
        val day2Take1Vocals = storedTrack("Music/", "20240305_200000_Vocals.wav")

        val plan = MediaStoreRecordings.planLegacyMigration(listOf(day2Take1Vocals, day1Take2Vocals, day1Take1Guitar, day1Take1Vocals))

        assertEquals(listOf("20240301T101500", "20240305T200000"), plan.map { it.name })
        assertEquals(LocalDateTime.of(2024, 3, 1, 10, 15), plan[0].startedAt)

        val session1 = "${ROOT_RELATIVE_PATH}Unnamed Project/20240301T101500/"
        assertEquals(
            listOf(
                Triple(day1Take1Vocals, "${session1}Take 001/", "Vocals.wav"),
                Triple(day1Take1Guitar, "${session1}Take 001/", "Guitar.wav"),
                Triple(day1Take2Vocals, "${session1}Take 002/", "Vocals.wav"),
            ),
            plan[0].moves.map { Triple(it.track, it.relativePath, it.displayName) },
        )
        assertEquals(
            listOf(Triple(day2Take1Vocals, "${ROOT_RELATIVE_PATH}Unnamed Project/20240305T200000/Take 001/", "Vocals.wav")),
            plan[1].moves.map { Triple(it.track, it.relativePath, it.displayName) },
        )
    }

    @Test
    fun leavesFilesAloneThatAreAlreadyInTheHierarchyOrNotNamedLikeLegacyRecordings() {
        val plan = MediaStoreRecordings.planLegacyMigration(listOf(
            storedTrack("${ROOT_RELATIVE_PATH}P/S/Take 001/", "Vocals.wav"),
            storedTrack("Music/", "something else.wav"),
            storedTrack("Music/", "20241399_250000_invalid date.wav"),
        ))

        assertTrue(plan.isEmpty())
    }

    @Test
    fun continuesTakeNumbersOfAnInterruptedMigration() {
        val alreadyMigrated = storedTrack("${ROOT_RELATIVE_PATH}Unnamed Project/20240301T101500/Take 001/", "Vocals.wav")
        val remaining = storedTrack("Music/", "20240301T101500_Vocals.wav".replace("T", "_"))

        val plan = MediaStoreRecordings.planLegacyMigration(listOf(alreadyMigrated, remaining))

        assertEquals("${ROOT_RELATIVE_PATH}Unnamed Project/20240301T101500/Take 002/", plan.single().moves.single().relativePath)
    }

    @Test
    fun keepsTrackNamesUniqueAndSanitized() {
        val plan = MediaStoreRecordings.planLegacyMigration(listOf(
            storedTrack("Music/", "20240301_101500_Vox.wav"),
            storedTrack("Music/", "20240301_101500_vox.wav"),
            storedTrack("Music/", "20240301_101500_.wav"),
        ))

        assertEquals(listOf("Vox.wav", "vox (2).wav", "Track.wav"), plan.single().moves.map { it.displayName })
    }
}
