package com.xlollx.songport.server

import com.xlollx.songport.providers.YandexMusicProvider
import org.junit.Assert.*
import org.junit.Test

class YandexDesktopSignInsTest {
    private fun code() = YandexMusicProvider.DeviceCode("user-code", "private-code", 60, 5)

    @Test fun oneTicketPerAccount() {
        val store = YandexDesktopSignIns()
        val a = store.put("a", code(), "client", "secret")
        val b = store.put("b", code(), "client", "secret")
        assertNull(store.get("b", a.ticket))
        assertSame(a, store.get("a", a.ticket))
        assertSame(b, store.get("b", b.ticket))
        val replacement = store.put("a", code(), "client", "secret")
        assertNull(store.get("a", a.ticket))
        assertSame(replacement, store.get("a", replacement.ticket))
        store.cancel("a")
        assertNull(store.get("a", replacement.ticket))
        assertSame(b, store.get("b", b.ticket))
    }
}
