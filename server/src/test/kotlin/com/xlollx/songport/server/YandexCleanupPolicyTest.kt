package com.xlollx.songport.server

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.PlaylistRef
import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.providers.MusicProvider
import org.junit.Assert.assertEquals
import org.junit.Test

class YandexCleanupPolicyTest {
    @Test fun protectsEveryReferencedPlaylistAndSpecialLibrary() {
        val p = listOf("extra", "mapped", "otherSource", "otherTarget", MusicProvider.LIKED_ID).map { Playlist(it, it) }
        val jobs = listOf(
            SyncJob("1", "migration", PlaylistRef("ya", "source"), PlaylistRef("dst", "mapped")),
            SyncJob("2", "other", PlaylistRef("dst", "otherSource"), PlaylistRef("dst", "otherTarget"))
        )
        assertEquals(listOf("extra"), YandexCleanupPolicy.extras(p, jobs, "dst").map { it.id })
    }
}
