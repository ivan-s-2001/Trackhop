package com.xlollx.songport.sync

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Track
import com.xlollx.songport.net.json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test

class MigrationSnapshotTest {
    @Test fun preservesLibraryMetadataAndRepeatedTracks() {
        val a = Track("a", "Первый", addedAt = 123L)
        val b = Track("b", "Второй", addedAt = 456L)
        val source = MigrationSnapshot.Library("yandex_music", "test",
            listOf(MigrationSnapshot.Section(Playlist("1:2", "Плейлист", 3, description = "Описание"), listOf(a, b, a))))
        val snapshot = MigrationSnapshot.Snapshot(createdAt = 1L, source = source,
            destination = MigrationSnapshot.Library("ytm", null, emptyList()))
        val encoded = json.encodeToString(snapshot)
        assertEquals(snapshot, json.decodeFromString<MigrationSnapshot.Snapshot>(encoded))
        assertTrue(encoded.contains("Плейлист"))
    }
}
