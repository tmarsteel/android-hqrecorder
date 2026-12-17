package io.github.tmarsteel.hqrecorder.library

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.util.zip.ZipInputStream

/**
 * Runs against the real MediaStore of the device. **Deletes all recordings of the app!**
 */
@RunWith(AndroidJUnit4::class)
class MediaStoreHierarchyTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library = RecordingLibrary.get(context)

    @Before
    @After
    fun deleteAllRecordingsAndLibraryState() {
        MediaStoreRecordings.queryOwnedTracks(context).forEach {
            context.contentResolver.delete(it.uri, null, null)
        }
        context.getSharedPreferences("recording_library", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun migratesLegacyRecordingsOnUpdate() {
        // exactly how versions before the hierarchy stored takes
        val vocals1 = insertLegacyRecording("20240301_101500_Vocals.wav", seed = 1)
        insertLegacyRecording("20240301_101500_Guitar.wav", seed = 2)
        insertLegacyRecording("20240301_103000_Vocals.wav", seed = 3)
        insertLegacyRecording("20240305_200000_Vocals.wav", seed = 4)
        val legacyPaths = MediaStoreRecordings.queryOwnedTracks(context).map { it.relativePath }.toSet()
        assertEquals("legacy recordings are expected in Music/", setOf("Music/"), legacyPaths)

        val loaded = RecordingTree.load(context)

        val stored = MediaStoreRecordings.queryOwnedTracks(context)
            .map { it.relativePath + it.displayName }
            .toSet()
        val root = MediaStoreRecordings.ROOT_RELATIVE_PATH + "Unnamed Project/"
        assertEquals(
            setOf(
                root + "20240301 101500/Take 001/Vocals.wav",
                root + "20240301 101500/Take 001/Guitar.wav",
                root + "20240301 101500/Take 002/Vocals.wav",
                root + "20240305 200000/Take 001/Vocals.wav",
            ),
            stored,
        )

        val project = loaded.projects.single()
        assertEquals("Unnamed Project", project.name)
        assertEquals(listOf("20240305 200000", "20240301 101500"), project.sessions.map { it.name })
        assertEquals(listOf("Take 002", "Take 001"), project.sessions[1].takes.map { it.name })
        assertEquals(listOf("Vocals.wav", "Guitar.wav"), project.sessions[1].takes[1].tracks.map { it.name })

        // the audio itself is untouched
        val migratedVocals = project.sessions[1].takes[1].tracks[0].stored
        assertArrayEquals(wavBytes(seed = 1), readAll(migratedVocals.uri))
        assertEquals(vocals1, migratedVocals.uri)

        // migration is idempotent
        val reloaded = RecordingTree.load(context)
        assertEquals(stored, MediaStoreRecordings.queryOwnedTracks(context).map { it.relativePath + it.displayName }.toSet())
        assertEquals(4, reloaded.projects.single().allTracks.size)
    }

    @Test
    fun storesTakesInSessionOfTheDayAndExportsHierarchyAsZip() {
        val now = LocalDateTime.now()
        library.selectProject("Test Band")

        val target = library.resolveRecordingTarget(now)
        assertEquals(RecordingTarget("Test Band", RecordingNames.defaultSessionName(now)), target)
        assertEquals("a second take on the same day goes into the same session", target, library.resolveRecordingTarget(now))

        val take1 = MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(10) to "Vocals", tempWav(11) to "vocals"), onTrackStored = File::delete)
        val take2 = MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(12) to "Bass/Synth"), onTrackStored = File::delete)
        assertEquals("Take 001", take1)
        assertEquals("Take 002", take2)

        // an explicitly selected older session wins over the session of the day
        library.createSession("Test Band", "Older", createdAt = java.time.Instant.parse("2020-01-01T12:00:00Z"))
        library.selectSession("Older")
        assertEquals(RecordingTarget("Test Band", "Older"), library.resolveRecordingTarget(now))
        library.selectSession(null)
        assertEquals(target, library.resolveRecordingTarget(now))

        val session = RecordingTree.load(context).projects
            .first { it.name == "Test Band" }
            .sessions.first { it.name == target.session }
        assertEquals(listOf("Take 002", "Take 001"), session.takes.map { it.name })
        assertEquals(listOf("Vocals.wav", "vocals (2).wav"), session.takes[1].tracks.map { it.name })
        assertEquals(listOf("Bass_Synth.wav"), session.takes[0].tracks.map { it.name })

        // a whole session is exported as a ZIP with the folder structure
        val sessionShare = runBlocking { HierarchyExporter.buildShareIntent(context, session) { _, _ -> } }
        assertEquals("application/zip", sessionShare.type)
        val zipEntries = readZip(sessionShare.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!)
        val prefix = "Test Band/${target.session}/"
        assertEquals(
            listOf(
                "Test Band/", prefix, "${prefix}Take 002/", "${prefix}Take 001/",
                "${prefix}Take 002/Bass_Synth.wav", "${prefix}Take 001/Vocals.wav", "${prefix}Take 001/vocals (2).wav",
            ),
            zipEntries.keys.toList(),
        )
        assertArrayEquals(wavBytes(10), zipEntries["${prefix}Take 001/Vocals.wav"])
        assertArrayEquals(wavBytes(12), zipEntries["${prefix}Take 002/Bass_Synth.wav"])

        // a single track is shared as-is
        val track = session.takes[1].tracks[0]
        val trackShare = runBlocking { HierarchyExporter.buildShareIntent(context, track) { _, _ -> } }
        assertEquals(track.stored.uri, trackShare.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertTrue(trackShare.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun deletesSessionWithAllItsRecordings() {
        val now = LocalDateTime.now()
        library.selectProject("Test Band")
        val target = library.resolveRecordingTarget(now)
        MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(1) to "Vocals"), onTrackStored = File::delete)
        val otherSession = library.createSession("Test Band", "Other")!!
        MediaStoreRecordings.storeTake(context, RecordingTarget("Test Band", otherSession), null, listOf(tempWav(2) to "Vocals"), onTrackStored = File::delete)
        library.selectSession(target.session)

        val session = RecordingTree.load(context).projects.single { it.name == "Test Band" }.sessions.single { it.name == target.session }
        // stored after loading the tree, must be deleted nonetheless
        MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(3) to "Vocals"), onTrackStored = File::delete)

        assertEquals(0, MediaStoreRecordings.delete(context, library, session))

        val remaining = MediaStoreRecordings.queryOwnedTracks(context).map { it.relativePath + it.displayName }
        assertEquals(listOf("${MediaStoreRecordings.ROOT_RELATIVE_PATH}Test Band/Other/Take 001/Vocals.wav"), remaining)
        val sessions = RecordingTree.load(context).projects.single { it.name == "Test Band" }.sessions.map { it.name }
        assertEquals(listOf("Other"), sessions)
        assertEquals("the explicit selection of the deleted session is gone", "Other", library.currentTarget(now).session)
        assertEquals(false, library.currentTarget(now).sessionSelectedExplicitly)
    }

    @Test
    fun deletesTakesWithoutReusingTheirNumbers() {
        val target = RecordingTarget("Test Band", library.createSession(library.selectProject("Test Band")!!, "Session")!!)
        repeat(3) { MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(it) to "Vocals"), onTrackStored = File::delete) }

        val session = RecordingTree.load(context).projects.single { it.name == "Test Band" }.sessions.single()
        assertEquals(0, MediaStoreRecordings.delete(context, library, session.takes.single { it.name == "Take 003" }))
        assertEquals(0, MediaStoreRecordings.delete(context, library, session.takes.single { it.name == "Take 001" }))

        assertEquals("Take 004", MediaStoreRecordings.storeTake(context, target, null, listOf(tempWav(9) to "Vocals"), onTrackStored = File::delete))
        val takes = RecordingTree.load(context).projects.single { it.name == "Test Band" }.sessions.single().takes.map { it.name }
        assertEquals(listOf("Take 004", "Take 002"), takes)
    }

    @Test
    fun deletesProjectWithAllItsSessions() {
        library.selectProject("Keep")
        MediaStoreRecordings.storeTake(context, library.resolveRecordingTarget(), null, listOf(tempWav(1) to "Vocals"), onTrackStored = File::delete)
        library.selectProject("Doomed")
        MediaStoreRecordings.storeTake(context, library.resolveRecordingTarget(), null, listOf(tempWav(2) to "Vocals"), onTrackStored = File::delete)
        library.createSession("Doomed", "Empty")

        val doomed = RecordingTree.load(context).projects.single { it.name == "Doomed" }
        assertEquals(0, MediaStoreRecordings.delete(context, library, doomed))

        assertEquals(listOf("Keep"), MediaStoreRecordings.queryOwnedTracks(context).map { it.location!!.project }.distinct())
        assertEquals(listOf("Keep"), library.snapshot().projects.map { it.name })
        assertEquals("the current project falls back to the default", RecordingNames.UNNAMED_PROJECT, library.currentProject())
    }

    private fun insertLegacyRecording(displayName: String, seed: Int): Uri {
        val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.IS_RECORDING, 1)
        })!!
        context.contentResolver.openOutputStream(uri, "w")!!.use { it.write(wavBytes(seed)) }
        return uri
    }

    private fun tempWav(seed: Int): File {
        return File.createTempFile("test", ".wav", context.cacheDir).apply { writeBytes(wavBytes(seed)) }
    }

    private fun readAll(uri: Uri): ByteArray = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    private fun readZip(uri: Uri): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(context.contentResolver.openInputStream(uri)!!).use { zipIn ->
            while (true) {
                val entry = zipIn.nextEntry ?: break
                entries[entry.name] = zipIn.readBytes()
            }
        }
        return entries
    }

    /** a valid, short, 16 bit mono 48kHz WAV file with content depending on [seed] */
    private fun wavBytes(seed: Int): ByteArray {
        val nSamples = 4800
        val buffer = ByteBuffer.allocate(44 + nSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + nSamples * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(nSamples * 2)
        for (i in 0 until nSamples) {
            buffer.putShort(((i * seed) % 20000).toShort())
        }
        return buffer.array()
    }
}
