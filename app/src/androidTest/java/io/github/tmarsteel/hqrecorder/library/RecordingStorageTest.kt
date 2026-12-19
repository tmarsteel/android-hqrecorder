package io.github.tmarsteel.hqrecorder.library

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tmarsteel.hqrecorder.recording.WavFileWriter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDateTime
import java.util.zip.ZipInputStream

/**
 * Runs against the real storage of the device. **Deletes all recordings of the app!**
 */
@RunWith(AndroidJUnit4::class)
class RecordingStorageTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library = RecordingLibrary.get(context)
    private val storage = RecordingStorage.get(context)
    private val root = RecordingStorage.rootDirectory(context)

    @Before
    @After
    fun deleteAllRecordingsAndLibraryState() {
        root.listFiles()!!.forEach { assertTrue(it.deleteRecursively()) }
        context.getSharedPreferences("recording_library", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun storesTakesInSessionOfTheDayAndExportsHierarchyAsZip() {
        val now = LocalDateTime.now()
        library.selectProject("Test Band")

        val target = library.resolveRecordingTarget(now)
        assertEquals(RecordingTarget("Test Band", RecordingNames.defaultSessionName(now)), target)
        assertEquals("a second take on the same day goes into the same session", target, library.resolveRecordingTarget(now))

        assertEquals("Take 001", record(target, "Vocals" to 10, "vocals" to 11).save())
        assertEquals("Take 002", record(target, "Bass/Synth" to 12).save())
        assertEquals(
            setOf(
                ".nomedia",
                "Test Band/${target.session}/Take 001/Vocals.wav",
                "Test Band/${target.session}/Take 001/vocals (2).wav",
                "Test Band/${target.session}/Take 002/Bass_Synth.wav",
            ),
            filesOnDisk(),
        )

        // an explicitly selected older session wins over the session of the day
        library.createSession("Test Band", "Older", createdAt = Instant.parse("2020-01-01T12:00:00Z"))
        library.selectSession("Older")
        assertEquals(RecordingTarget("Test Band", "Older"), library.resolveRecordingTarget(now))
        library.selectSession(null)
        assertEquals(target, library.resolveRecordingTarget(now))

        val session = loadSession(target)
        assertEquals(listOf("Take 002", "Take 001"), session.takes.map { it.name })
        assertEquals(setOf("Vocals.wav", "vocals (2).wav"), session.takes[1].tracks.map { it.name }.toSet())
        assertEquals(listOf("Bass_Synth.wav"), session.takes[0].tracks.map { it.name })
        assertEquals(
            RecordingStorage.AudioProperties(sampleRate = 48000, bitsPerSample = 16, durationMillis = 100),
            session.takes[0].tracks.single().stored.audio,
        )

        // a whole session is exported as a ZIP with the folder structure
        val sessionShare = runBlocking { HierarchyExporter.buildShareIntent(context, session) { _, _ -> } }
        assertEquals("application/zip", sessionShare.type)
        val zipEntries = readZip(sessionShare.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!)
        val prefix = "Test Band/${target.session}/"
        assertEquals(
            setOf(
                "Test Band/", prefix, "${prefix}Take 002/", "${prefix}Take 001/",
                "${prefix}Take 002/Bass_Synth.wav", "${prefix}Take 001/Vocals.wav", "${prefix}Take 001/vocals (2).wav",
            ),
            zipEntries.keys,
        )
        assertArrayEquals(wavBytes(10), zipEntries["${prefix}Take 001/Vocals.wav"])
        assertArrayEquals(wavBytes(11), zipEntries["${prefix}Take 001/vocals (2).wav"])
        assertArrayEquals(wavBytes(12), zipEntries["${prefix}Take 002/Bass_Synth.wav"])

        // a single track is shared as-is
        val track = session.takes[0].tracks[0]
        val trackShare = runBlocking { HierarchyExporter.buildShareIntent(context, track) { _, _ -> } }
        val trackUri = trackShare.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertArrayEquals(wavBytes(12), context.contentResolver.openInputStream(trackUri)!!.use { it.readBytes() })
        assertTrue(trackShare.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun discardedTakesDisappearWithoutUsingUpANumber() {
        val target = library.resolveRecordingTarget()
        val discarded = record(target, "Vocals" to 1)
        val kept = record(target, "Vocals" to 2)

        discarded.discard()
        // the app is restarted before the trash is emptied; the discarded take must not come back
        RecordingStorage.create(context).tidyUp()

        // ...but this one was not known to the restarted app, so it was saved
        assertEquals(setOf(".nomedia", "${target.project}/${target.session}/Take 001/Vocals.wav"), filesOnDisk())
        kept.abandon()
        assertEquals("Take 002", record(target, "Vocals" to 3).save())
    }

    @Test
    fun doesNotTouchTakesThatAreStillBeingRecorded() {
        val target = library.resolveRecordingTarget()
        val recording = record(target, "Vocals" to 1)

        storage.tidyUp()
        assertEquals(emptyList<TrackNode>(), RecordingTree.load(context).projects.flatMap { it.allTracks })

        assertEquals("Take 001", recording.save())
        assertEquals(1, loadSession(target).allTracks.size)
    }

    @Test
    fun savesTakesLeftBehindByACrash() {
        val target = RecordingTarget("Test Band", "Crashed")
        val take = storage.createPendingTake(target, listOf("Vocals", "Silent", "Never written"))
        val (vocals, silent, _) = take.trackFiles
        // the sizes in the header are not written until the file is closed, and the last frame might be incomplete
        val intact = wavBytes(1)
        val damaged = intact.copyOf().also { it.fill(0, 4, 8); it.fill(0, 40, 44) } + byteArrayOf(1)
        vocals.writeBytes(damaged)
        silent.writeBytes(damaged.copyOf(44))

        RecordingStorage.create(context).tidyUp()

        assertEquals(setOf(".nomedia", "Test Band/Crashed/Take 001/Vocals.wav"), filesOnDisk())
        assertArrayEquals(intact, File(root, "Test Band/Crashed/Take 001/Vocals.wav").readBytes())
        assertEquals(listOf("Take 001"), loadSession(target).takes.map { it.name })
        assertFalse("nothing remains", File(root, ".pending").list()!!.any())
    }

    @Test
    fun wavFileWriterProducesValidFilesEvenWithoutAudio() {
        val target = library.resolveRecordingTarget()
        val take = storage.createPendingTake(target, listOf("Empty", "Short"))
        val format = AudioFormat.Builder()
            .setSampleRate(48000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelIndexMask(1)
            .build()
        WavFileWriter(take.trackFiles[0], false, format).close()
        val intact = wavBytes(7)
        WavFileWriter(take.trackFiles[1], false, format).use { it.writeSampleData(intact, 44, intact.size - 44) }
        assertArrayEquals(intact, take.trackFiles[1].readBytes())
        take.save()

        val tracks = loadSession(target).allTracks
        assertEquals(listOf(0L, 100L), tracks.map { it.stored.audio!!.durationMillis })
    }

    @Test
    fun deletesSessionWithAllItsRecordings() {
        val now = LocalDateTime.now()
        library.selectProject("Test Band")
        val target = library.resolveRecordingTarget(now)
        record(target, "Vocals" to 1).save()
        val otherSession = library.createSession("Test Band", "Other")!!
        record(RecordingTarget("Test Band", otherSession), "Vocals" to 2).save()
        library.selectSession(target.session)

        val session = loadSession(target)
        // stored after loading the tree, must be deleted nonetheless
        record(target, "Vocals" to 3).save()

        storage.delete(session)

        assertEquals(setOf(".nomedia", "Test Band/Other/Take 001/Vocals.wav"), filesOnDisk())
        val sessions = RecordingTree.load(context).projects.single { it.name == "Test Band" }.sessions.map { it.name }
        assertEquals(listOf("Other"), sessions)
        assertEquals("the explicit selection of the deleted session is gone", "Other", library.currentTarget(now).session)
        assertEquals(false, library.currentTarget(now).sessionSelectedExplicitly)
    }

    @Test
    fun deletesTakesWithoutReusingTheirNumbers() {
        val target = RecordingTarget("Test Band", library.createSession(library.selectProject("Test Band")!!, "Session")!!)
        repeat(3) { record(target, "Vocals" to it).save() }

        val session = loadSession(target)
        storage.delete(session.takes.single { it.name == "Take 003" })
        storage.delete(session.takes.single { it.name == "Take 001" })

        assertEquals("Take 004", record(target, "Vocals" to 9).save())
        assertEquals(listOf("Take 004", "Take 002"), loadSession(target).takes.map { it.name })
    }

    @Test
    fun deletesProjectWithAllItsSessions() {
        library.selectProject("Keep")
        record(library.resolveRecordingTarget(), "Vocals" to 1).save()
        library.selectProject("Doomed")
        record(library.resolveRecordingTarget(), "Vocals" to 2).save()
        library.createSession("Doomed", "Empty")

        storage.delete(RecordingTree.load(context).projects.single { it.name == "Doomed" })

        assertEquals(listOf("Keep"), storage.loadTracks().map { it.project })
        assertEquals(listOf("Keep"), library.snapshot().projects.map { it.name })
        assertEquals("the current project falls back to the default", RecordingNames.UNNAMED_PROJECT, library.currentProject())
    }

    private fun record(target: RecordingTarget, vararg tracks: Pair<String, Int>): RecordingStorage.PendingTake {
        val take = storage.createPendingTake(target, tracks.map { (label, _) -> label })
        take.trackFiles.zip(tracks).forEach { (file, track) -> file.writeBytes(wavBytes(track.second)) }
        return take
    }

    private fun loadSession(target: RecordingTarget): SessionNode = RecordingTree.load(context).projects
        .single { it.name == target.project }
        .sessions.single { it.name == target.session }

    private fun filesOnDisk(): Set<String> = root.walk().filter { it.isFile }.map { it.relativeTo(root).path }.toSet()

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

    /** a valid, 100ms long, 16 bit mono 48kHz WAV file with content depending on [seed] */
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
