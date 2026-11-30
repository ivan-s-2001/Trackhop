package com.xlollx.songport.providers
import org.junit.Test
import org.junit.Assert.*
class YandexBrowserAuthTest {
    @Test fun returnAddressAndState() {
        assertEquals("fake-token", YandexBrowserAuth.token("https://music.yandex.ru/#access_token=fake-token&state=abc", "abc"))
        assertEquals("fake-token", YandexBrowserAuth.token("fake-token"))
    }
    @Test(expected = IllegalArgumentException::class) fun wrongState() {
        YandexBrowserAuth.token("https://music.yandex.ru/#access_token=fake-token&state=wrong", "abc")
    }
    @Test(expected = IllegalArgumentException::class) fun spoofedHost() {
        YandexBrowserAuth.token("https://music.yandex.ru.example.org/#access_token=fake-token")
    }
    @Test(expected = IllegalArgumentException::class) fun duplicateToken() {
        YandexBrowserAuth.token("https://music.yandex.ru/#access_token=one&access_token=two")
    }
    @Test fun allowOnlyYandexHttps() {
        assertTrue(YandexBrowserAuth.allowedPage("https://passport.yandex.ru/auth"))
        assertFalse(YandexBrowserAuth.allowedPage("https://yandex.ru@example.org/"))
        assertFalse(YandexBrowserAuth.allowedPage("http://passport.yandex.ru/auth"))
    }
}
