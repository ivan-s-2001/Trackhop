package com.xlollx.songport.server

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Track
import com.xlollx.songport.net.json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test

class YandexMigrationBackupTest {
    @Test fun jsonRoundTripPreservesMetadataOrderAndDuplicates() {
        val list = YandexMigrationBackup.Library("yandex_music", "Example", listOf(
            YandexMigrationBackup.Section(Playlist("1:2", "Плейлист", 3, description = "Описание"),
                listOf(Track("a", "Первый", addedAt = 100), Track("b", "Второй", addedAt = 200), Track("a", "Первый", addedAt = 300)))
        ))
        val snapshot = YandexMigrationBackup.Snapshot(createdAt = 123, source = list,
            destination = YandexMigrationBackup.Library("spotify_bridge", null, emptyList()))
        val serialized = json.encodeToString(snapshot)
        assertEquals(snapshot, json.decodeFromString<YandexMigrationBackup.Snapshot>(serialized))
        assertTrue(serialized.contains("Плейлист"))
    }
}
