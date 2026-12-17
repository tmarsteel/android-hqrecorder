package io.github.tmarsteel.hqrecorder.library

import java.time.Instant

private var nextId = 1L

fun storedTrack(
    relativePath: String,
    displayName: String,
    id: Long = nextId++,
    dateAdded: Instant = Instant.ofEpochSecond(1_700_000_000L + id),
) = MediaStoreRecordings.StoredTrack(
    id = id,
    displayName = displayName,
    relativePath = relativePath,
    dateAdded = dateAdded,
    sizeInBytes = 1000,
    durationMillis = 2000,
    mimeType = "audio/x-wav",
    sampleRate = 48000,
    bitsPerSample = 24,
)
