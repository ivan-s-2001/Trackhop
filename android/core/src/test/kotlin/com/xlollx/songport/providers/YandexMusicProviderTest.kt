package com.xlollx.songport.providers

import com.xlollx.songport.net.parseJson
import com.xlollx.songport.model.Track
import org.junit.Test
import org.junit.Assert.*

class YandexMusicProviderTest {
    @Test fun trackMetadataAndDate() {
        val t = YandexMusicProvider.song(parseJson("""{"id":12,"title":"Song","version":"Live","artists":[{"name":"Artist"}],"albums":[{"title":"Album","year":2020}],"durationMs":123000,"explicit":true}"""), "2024-01-01T00:00:00Z")
        assertEquals("12", t.id)
        assertEquals("Song (Live)", t.title)
        assertEquals(listOf("Artist"), t.artists)
        assertEquals(123000L, t.durationMs)
        assertEquals(1704067200000L, t.addedAt)
        assertEquals(true, t.explicit)
    }
    @Test fun savedArtistAndPlaylist() {
        val artist = YandexMusicProvider.entity(parseJson("""{"artist":{"id":3,"name":"Artist"}}"""), "artist")
        assertEquals(Track.KIND_ARTIST, artist.kind)
        val playlist = YandexMusicProvider.playlist(parseJson("""{"kind":42,"owner":{"uid":5},"title":"List","trackCount":2}"""), null, "9")
        assertEquals("5:42", playlist.id)
        assertFalse(playlist.ownedByMe)
    }
    @Test fun chronologicalOrderOnlyWhenKnown() {
        val old = Track("1", "Old", addedAt = 10)
        val fresh = Track("2", "Fresh", addedAt = 20)
        val unknown = Track("3", "Unknown")
        assertEquals(listOf(fresh, old), YandexMusicProvider.newestFirst(listOf(old, fresh)))
        assertEquals(listOf(old, unknown, fresh), YandexMusicProvider.newestFirst(listOf(old, unknown, fresh)))
    }
    @Test fun deviceResponseHonorsServerIntervalAndVerificationPage() {
        val code = YandexMusicProvider.parseDeviceCode(parseJson("""{"device_code":"opaque","user_code":"ABCD","expires_in":300,"interval":90,"verification_url":"https://oauth.yandex.com/device"}"""))
        assertEquals("ABCD", code.code)
        assertEquals(90L, code.intervalSeconds)
        assertEquals(300L, code.expiresSeconds)
        assertEquals("https://oauth.yandex.com/device", code.verificationUrl)
    }
    @Test fun untrustedVerificationUrlIsRejected() {
        assertEquals(YandexMusicProvider.DEVICE_URL, YandexMusicProvider.verificationUrl("https://oauth.yandex.ru.example.org/device"))
        assertEquals(YandexMusicProvider.DEVICE_URL, YandexMusicProvider.verificationUrl("http://oauth.yandex.ru/device"))
        assertEquals(YandexMusicProvider.DEVICE_URL, YandexMusicProvider.verificationUrl(null))
    }
    @Test(expected = YandexMusicProvider.DeviceAuthException::class)
    fun invalidTimingIsRejected() {
        YandexMusicProvider.parseDeviceCode(parseJson("""{"device_code":"opaque","user_code":"ABCD","expires_in":0,"interval":5}"""))
    }
    @Test fun errorsDistinguishMissingPermissionsAndExpiredCode() {
        assertTrue(YandexMusicProvider.oauthMessage("invalid_scope", 400).contains("permissions"))
        assertTrue(YandexMusicProvider.oauthMessage("invalid_grant", 400).contains("expired"))
        assertFalse(YandexMusicProvider.oauthMessage("untrusted-response", 400).contains("untrusted-response"))
    }
    @Test fun sourceOnly() {
        val provider = YandexMusicProvider()
        assertFalse(provider.canWrite)
        assertTrue(provider.supportsLibrary(MusicProvider.ALBUMS_ID, false))
        assertFalse(provider.supportsLibrary(MusicProvider.ALBUMS_ID, true))
    }
    @Test(expected = com.xlollx.songport.model.ProviderException::class)
    fun missingListIsNotEmptyLibrary() {
        YandexMusicProvider.requireArray(null)
    }
}
