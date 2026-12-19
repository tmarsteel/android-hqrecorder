package io.github.tmarsteel.hqrecorder.library

import java.io.File
import java.time.Instant

fun storedTrack(
    project: String,
    session: String,
    take: String,
    fileName: String,
    recordedAt: Instant = Instant.ofEpochSecond(1_700_000_000L),
) = RecordingStorage.StoredTrack(
    file = File("$project/$session/$take/$fileName"),
    project = project,
    session = session,
    take = take,
    recordedAt = recordedAt,
    sizeInBytes = 1000,
    audio = RecordingStorage.AudioProperties(sampleRate = 48000, bitsPerSample = 24, durationMillis = 2000),
)
