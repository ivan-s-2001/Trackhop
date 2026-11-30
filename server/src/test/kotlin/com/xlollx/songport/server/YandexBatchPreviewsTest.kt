package com.xlollx.songport.server

import com.xlollx.songport.data.Tokens
import org.junit.Assert.*
import org.junit.Test

class YandexBatchPreviewsTest {
    private fun review(created: Long = System.currentTimeMillis()) =
        YandexBatchPreviews.Review("yandex_music", "ytm", "source", "destination", emptyList(), created)

    @Test fun ticketIsOneUseAndWrongTicketDoesNotConsumeIt() {
        val store = YandexBatchPreviews()
        val r = review()
        val id = store.put(r)
        assertNull(store.take("wrong"))
        assertEquals(r, store.take(id))
        assertNull(store.take(id))
    }
    @Test fun expiredTicketAndSupersededTicketAreRejected() {
        val store = YandexBatchPreviews()
        assertNull(store.take(store.put(review(System.currentTimeMillis() - 901_000))))
        val old = store.put(review())
        val latest = store.put(review())
        assertNull(store.take(old))
        assertNotNull(store.take(latest))
    }
    @Test fun differentYtmChannelsAndSessionsInvalidateReview() {
        val a = Tokens("cookie", userName = "same", extra = mapOf("channel" to "a"))
        val b = a.copy(extra = mapOf("channel" to "b"))
        assertNotEquals(migrationSessionIdentity(a), migrationSessionIdentity(b))
        assertNotEquals(migrationSessionIdentity(a), migrationSessionIdentity(a.copy(accessToken = "new")))
        assertEquals(migrationSessionIdentity(a), migrationSessionIdentity(a.copy()))
        assertNull(migrationSessionIdentity(null))
    }
}
