package com.xlollx.songport.providers

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/** Unofficial browser flow documented by yandex-music-api. The identifier is public. */
object YandexBrowserAuth {
    const val PUBLIC_CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"
    fun newState() = UUID.randomUUID().toString()
    fun url(state: String? = null) =
        "https://oauth.yandex.ru/authorize?response_type=token&client_id=$PUBLIC_CLIENT_ID" +
            (state?.let { "&state=" + URLEncoder.encode(it, "UTF-8") } ?: "")
    private fun uri(value: String) = runCatching { URI(value) }.getOrNull()
    fun allowedPage(value: String): Boolean {
        val u = uri(value) ?: return false
        val host = u.host?.lowercase() ?: return false
        return u.scheme == "https" && u.userInfo == null && (u.port == -1 || u.port == 443) &&
            listOf("yandex.ru", "yandex.com", "ya.ru").any { host == it || host.endsWith(".$it") }
    }
    fun isReturn(value: String): Boolean {
        val u = uri(value) ?: return false
        if (!allowedPage(value)) return false
        val host = u.host.lowercase()
        val path = u.path.orEmpty()
        return (host == "music.yandex.ru" && path in listOf("", "/")) ||
            (host in listOf("oauth.yandex.ru", "oauth.yandex.com") && path == "/verification_code")
    }
    fun token(value: String, expectedState: String? = null): String {
        val input = value.trim()
        require(input.length in 1..16000) { "Missing or invalid Yandex sign-in result." }
        val result = if (input.startsWith("https://")) {
            require(isReturn(input)) { "Paste the Yandex Music sign-in return address." }
            val parts = uri(input)?.rawFragment.orEmpty().split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.groupBy({ it.first }, { it.second })
            if (expectedState != null) require(parts["state"]?.singleOrNull() == expectedState) { "Sign-in state did not match. Try again." }
            require(parts["error"].isNullOrEmpty()) { "Yandex authorization was declined." }
            parts["access_token"]?.singleOrNull().orEmpty()
        } else {
            require(expectedState == null) { "Missing authorization return address." }
            input
        }
        require(result.matches(Regex("[A-Za-z0-9._~+/=-]{1,4096}"))) { "No valid token in the sign-in result." }
        return result
    }
    fun hasResult(value: String): Boolean = isReturn(value) &&
        uri(value)?.rawFragment.orEmpty().split('&').any { it.startsWith("access_token=") || it.startsWith("error=") }
}
