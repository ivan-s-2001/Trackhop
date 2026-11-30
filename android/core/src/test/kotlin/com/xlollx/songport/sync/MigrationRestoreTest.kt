package com.xlollx.songport.sync

import com.xlollx.songport.model.Track
import com.xlollx.songport.providers.MusicProvider
import org.junit.Assert.*
import org.junit.Test

class MigrationRestoreTest {
    @Test fun missingLibraryItemsAreDeduplicatedInOriginalOrder() {
        val a = Track("a", "A")
        val b = Track("b", "B")
        val c = Track("c", "C")
        assertEquals(listOf(c, b), MigrationRestore.missing(listOf(a, c, b, c), listOf(a)))
    }
    @Test fun spotifyUsesValidatedNativeIdNotSuppliedUri() {
        val id = "a".repeat(22)
        val t = Track(id, "Album", kind = Track.KIND_ALBUM, uri = "wrong")
        assertEquals("spotify:album:$id", MigrationRestore.safeTrack("spotify_bridge", MusicProvider.ALBUMS_ID, t).uri)
    }
    @Test(expected = IllegalArgumentException::class)
    fun invalidNativeIdCannotBeRestored() {
        MigrationRestore.safeTrack("ytm", MusicProvider.LIKED_ID, Track("../invalid", "Bad"))
    }
}
