package com.xlollx.songport.providers

import com.xlollx.songport.data.Tokens
import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.ProviderException
import com.xlollx.songport.model.Track
import com.xlollx.songport.net.*
import com.xlollx.songport.platform.Env
import com.xlollx.songport.platform.BuildDefaults
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Read-only source using the unofficial Yandex Music API. Never writes to Yandex. */
class YandexMusicProvider(override val slot: String = "") : CredentialsProvider() {
    override val serviceId = SERVICE
    override val displayName = "Yandex Music"
    override val brandColor = 0xFFFFCC00
    override val noteName = "provider_note_yandex"
    override val alpha = true
    override val canWrite = false
    override val canCreatePlaylists = false
    override val canRemoveTracks = false
    override val supportsLikedSongs = true
    override val supportsAlbums = true
    override val supportsArtists = true
    override val authDomain = "music.yandex.ru"
    override val loginForm = LoginForm(
        needsUrl = false, needsUser = false, needsSecret = true,
        secretLabelName = "login_yandex_token", hintName = "login_hint_yandex",
    )

    override fun supportsLibrary(playlistId: String?, asTarget: Boolean): Boolean =
        !asTarget && super.supportsLibrary(playlistId, false)

    override fun libraryEntries(ctx: Env, asTarget: Boolean): List<Playlist> =
        if (asTarget) emptyList() else super.libraryEntries(ctx, false)

    private suspend fun call(token: String, path: String, ids: List<String>? = null): JsonElement {
        val resp = Http.send(if (ids == null) "GET" else "POST", BASE + path,
            headers = mapOf("Authorization" to "OAuth $token", "Accept" to "application/json"),
            body = ids?.let { Http.form(mapOf("track-ids" to it.joinToString(","))) },
            retryServerErrors = true)
        if (!resp.ok) throw ProviderException("$displayName: HTTP ${resp.code}")
        val envelope = parseJson(resp.body)
        if (!envelope["error"].isNullish) throw ProviderException("$displayName: API error")
        return envelope["result"]?.takeUnless { it.isNullish }
            ?: throw ProviderException("$displayName: missing result")
    }

    override suspend fun login(ctx: Env, url: String, user: String, secret: String) {
        val token = try { YandexBrowserAuth.token(secret) } catch (e: IllegalArgumentException) {
            throw ProviderException(e.message ?: "Invalid Yandex sign-in result.")
        }
        val account = call(token, "/account/status")["account"]
        val uid = account["uid"].str?.takeIf { it.matches(Regex("[0-9]+")) }
            ?: throw ProviderException("Yandex Music: missing account UID")
        // A valid Yandex ID token alone is not proof of permission to read Music.
        requireArray(call(token, "/users/$uid/likes/tracks?if-modified-since-revision=0")["library"]["tracks"])
        save(ctx, Tokens(accessToken = token, userId = uid,
            userName = account["displayName"].str ?: account["login"].str ?: uid))
    }

    /** Only a distributor's authorized native client, not credentials copied from another app. */
    class DeviceClient(val id: String, val secret: String)
    fun configuredDeviceClient(ctx: Env? = null): DeviceClient? {
        val client = BuildDefaults["YANDEX_MUSIC_CLIENT_ID"].trim()
        val secret = BuildDefaults["YANDEX_MUSIC_CLIENT_SECRET"].trim()
        return validDeviceClient(client, secret) ?: ctx?.let { localDeviceClient(it) }
    }
    // Distinct from the account's access token: signing out must not require entering
    // the installation's own client credentials again. Stored only after explicit opt-in.
    private val clientVaultKey get() = "$id:oauth-client"
    fun localDeviceClient(ctx: Env): DeviceClient? =
        ctx.tokens.get(clientVaultKey)?.let { validDeviceClient(it.userId, it.accessToken) }
    fun rememberDeviceClient(ctx: Env, clientId: String, clientSecret: String) {
        val c = validDeviceClient(clientId, clientSecret) ?: throw DeviceAuthException("Invalid OAuth client configuration.")
        ctx.tokens.set(clientVaultKey, Tokens(accessToken = c.secret, userId = c.id))
    }
    fun forgetDeviceClient(ctx: Env) = ctx.tokens.clear(clientVaultKey)
    private fun validDeviceClient(client: String, secret: String): DeviceClient? =
        if (client.isNotBlank() && secret.isNotBlank() && client.length <= 256 && secret.length <= 512)
            DeviceClient(client.trim(), secret.trim()) else null
    private fun deviceId(ctx: Env): String {
        val kv = ctx.keyValues("yandex_device")
        return kv["id"]?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also { kv["id"] = it }
    }
    /** Request only read permissions for migration. */
    data class DeviceCode(val code: String, val deviceCode: String, val expiresSeconds: Long, val intervalSeconds: Long,
                          val verificationUrl: String = DEVICE_URL)
    class DeviceAuthException(message: String) : IllegalStateException(message)

    suspend fun startDeviceLogin(clientId: String, ctx: Env? = null): DeviceCode {
        val response = Http.send("POST", "$OAUTH/device/code",
            body = Http.form(mapOf("client_id" to clientId.trim(),
                "device_id" to (ctx?.let { deviceId(it) } ?: UUID.randomUUID().toString()), "device_name" to "Trackhop",
                "scope" to "music:content music:read")))
        val j = runCatching { parseJson(response.body) }.getOrElse {
            throw DeviceAuthException(oauthMessage(null, response.code))
        }
        if (!response.ok) throw DeviceAuthException(oauthMessage(j["error"].str, response.code))
        return parseDeviceCode(j)
    }

    // A single poll also serves the desktop, which holds no HTTP request open while the user signs in.
    class DevicePoll(val token: String? = null, val slowDown: Boolean = false)
    suspend fun pollDeviceLogin(device: DeviceCode, clientId: String, clientSecret: String): DevicePoll {
        val response = Http.send("POST", "$OAUTH/token", body = Http.form(mapOf(
            "grant_type" to "device_code", "code" to device.deviceCode,
            "client_id" to clientId.trim(), "client_secret" to clientSecret.trim())))
        val j = runCatching { parseJson(response.body) }.getOrElse {
            throw DeviceAuthException(oauthMessage(null, response.code))
        }
        return when {
            response.ok -> DevicePoll(required(j["access_token"].str, "OAuth token"))
            j["error"].str == "authorization_pending" -> DevicePoll()
            j["error"].str == "slow_down" -> DevicePoll(slowDown = true)
            else -> throw DeviceAuthException(oauthMessage(j["error"].str, response.code))
        }
    }

    suspend fun finishDeviceLogin(ctx: Env, device: DeviceCode, clientId: String, clientSecret: String, rememberClient: Boolean = false) {
        val token = withTimeoutOrNull(device.expiresSeconds * 1000L) {
            var interval = device.intervalSeconds
            var access: String? = null
            while (access == null) {
                delay(interval * 1000L)
                val result = pollDeviceLogin(device, clientId, clientSecret)
                access = result.token
                if (result.slowDown) interval += 5L
            }
            access
        } ?: throw ProviderException("Yandex OAuth: device code expired")
        login(ctx, "", "", token)
        if (rememberClient) rememberDeviceClient(ctx, clientId, clientSecret)
    }

    private suspend fun read(ctx: Env, path: String, ids: List<String>? = null): JsonElement =
        call(creds(ctx).accessToken, path, ids)

    private fun userPath(ctx: Env) = "/users/" + Http.enc(creds(ctx).userId)

    override suspend fun playlists(ctx: Env): List<Playlist> {
        val uid = creds(ctx).userId
        val own = requireArray(read(ctx, userPath(ctx) + "/playlists/list")).map { playlist(it, uid, uid) }
        val saved = requireArray(read(ctx, userPath(ctx) + "/likes/playlists")).map {
            playlist(it["playlist"] ?: it, null, uid)
        }
        return (own + saved).distinctBy { it.id }
    }

    private fun playlistPath(id: String): String {
        val parts = id.split(':')
        if (parts.size != 2 || parts.any { !it.matches(Regex("[0-9]+")) })
            throw ProviderException("Yandex Music: invalid playlist ID")
        return "/users/${parts[0]}/playlists/${parts[1]}"
    }

    override suspend fun playlistInfo(ctx: Env, playlistId: String): Playlist {
        if (MusicProvider.isLibrary(playlistId)) return libraryEntries(ctx, false).firstOrNull { it.id == playlistId }
            ?: throw ProviderException("Yandex Music: unsupported library section")
        val p = read(ctx, playlistPath(playlistId))
        return playlist(p, playlistId.substringBefore(':'), creds(ctx).userId)
    }

    override suspend fun tracks(ctx: Env, playlistId: String): List<Track> {
        val path = userPath(ctx)
        return when (playlistId) {
            MusicProvider.LIKED_ID -> {
                val library = read(ctx, "$path/likes/tracks?if-modified-since-revision=0")["library"]
                val entries = requireArray(library["tracks"])
                val count = library["totalCount"].int
                if (count != null && count != entries.size) throw ProviderException("Yandex Music: incomplete likes")
                val tracks = resolve(ctx, entries)
                newestFirst(tracks)
            }
            MusicProvider.ALBUMS_ID -> newestFirst(requireArray(read(ctx, "$path/likes/albums?rich=true")).map { entity(it, "album") })
            MusicProvider.ARTISTS_ID -> newestFirst(requireArray(read(ctx, "$path/likes/artists?with-timestamps=true")).map { entity(it, "artist") })
            else -> {
                val p = read(ctx, playlistPath(playlistId))
                val entries = requireArray(p["tracks"])
                val count = p["trackCount"].int
                if (count != null && count != entries.size) throw ProviderException("Yandex Music: incomplete playlist")
                resolve(ctx, entries)
            }
        }
    }

    // Preserve source ordering and duplicate playlist entries, regardless of batch response order.
    private suspend fun resolve(ctx: Env, entries: List<JsonElement>): List<Track> {
        val out = ArrayList<Track>()
        for (batch in entries.chunked(100)) {
            val missing = batch.filter { it["track"]["title"].str.isNullOrBlank() }
            val ids = missing.map { reference(it) }.distinct()
            val found = if (ids.isEmpty()) emptyMap() else requireArray(read(ctx, "/tracks", ids))
                .associateBy { required(it["id"].str, "track ID") }
            for (entry in batch) {
                val inline = entry["track"]
                val t = if (!inline["title"].str.isNullOrBlank()) inline else found[reference(entry).substringBefore(':')]
                out += song(t ?: throw ProviderException("Yandex Music: incomplete track metadata"), entry["timestamp"].str)
            }
        }
        return out
    }

    override suspend fun search(ctx: Env, track: Track): List<Track> = unsupported(ctx)
    override suspend fun createPlaylist(ctx: Env, name: String, description: String): Playlist = unsupported(ctx)
    override suspend fun addTracks(ctx: Env, playlistId: String, tracks: List<Track>): Unit = unsupported(ctx)
    override suspend fun removeTracks(ctx: Env, playlistId: String, tracks: List<Track>): Unit = unsupported(ctx)

    companion object {
        const val SERVICE = "yandex_music"
        private const val BASE = "https://api.music.yandex.net"
        private const val OAUTH = "https://oauth.yandex.ru"
        const val DEVICE_URL = "https://oauth.yandex.ru/device"
        // Only known HTTPS authorization pages are accepted; never open an arbitrary API-supplied URL.
        internal fun verificationUrl(value: String?): String = when (value) {
            DEVICE_URL, "https://oauth.yandex.com/device", "https://ya.ru/device" -> value
            else -> DEVICE_URL
        }
        internal fun parseDeviceCode(j: JsonElement): DeviceCode {
            val expires = j["expires_in"].long ?: 300L
            val interval = j["interval"].long ?: 5L
            if (expires !in 1L..1800L || interval !in 1L..1800L)
                throw DeviceAuthException("Yandex OAuth: invalid device-code timing.")
            return DeviceCode(required(j["user_code"].str, "user code"),
                required(j["device_code"].str, "device code"), expires, interval.coerceAtLeast(5L),
                verificationUrl(j["verification_url"].str))
        }
        // Only fixed, safe explanations are displayed; never return arbitrary OAuth response bodies.
        internal fun oauthMessage(error: String?, status: Int): String = when (error) {
            "invalid_client" -> "Yandex OAuth: incorrect client credentials or client blocked."
            "unauthorized_client" -> "Yandex OAuth: client not authorized or awaiting approval."
            "invalid_scope" -> "Yandex OAuth: client does not have the required Music permissions."
            "access_denied", "authorization_declined" -> "Yandex OAuth: authorization declined."
            "invalid_grant", "expired_token", "bad_verification_code" -> "Yandex OAuth: code expired or invalid. Request a new code."
            else -> "Yandex OAuth: request failed (HTTP $status)."
        }
        internal fun requireArray(value: JsonElement?): List<JsonElement> =
            value as? JsonArray ?: throw ProviderException("Yandex Music: incomplete or unexpected library response")
        private fun required(value: String?, field: String): String =
            value?.takeIf { it.isNotBlank() } ?: throw ProviderException("Yandex Music: missing $field")
        // A partial timestamp set cannot reliably be sorted: keep the API order in that case.
        internal fun newestFirst(tracks: List<Track>): List<Track> =
            if (tracks.all { it.addedAt > 0 }) tracks.sortedByDescending { it.addedAt } else tracks
        internal fun date(value: String?): Long =
            value?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: 0L
        private fun names(value: JsonElement?) = value.arr.mapNotNull { it["name"].str }
        internal fun reference(entry: JsonElement): String {
            val track = entry["track"]
            val id = required(entry["id"].str ?: track["id"].str, "track ID")
            val album = entry["albumId"].str ?: track["albums"][0]["id"].str
            return if (album.isNullOrBlank()) id else "$id:$album"
        }
        internal fun song(t: JsonElement, timestamp: String?): Track {
            val album = t["albums"][0]
            val title = required(t["title"].str, "track title")
            val version = t["version"].str?.takeIf { it.isNotBlank() }
            return Track(
                id = required(t["id"].str, "track ID"),
                title = if (version == null || title.contains(version, ignoreCase = true)) title else "$title ($version)",
                artists = names(t["artists"]), album = album["title"].str.orEmpty(),
                durationMs = t["durationMs"].long ?: 0L, isrc = t["isrc"].str,
                explicit = t["explicit"].bool, available = t["available"].bool,
                year = album["year"].int ?: 0, addedAt = date(timestamp),
            )
        }
        internal fun entity(entry: JsonElement, type: String): Track {
            val value = entry[type] ?: entry
            return Track(id = required(value["id"].str, "$type ID"),
                title = required(value[if (type == "artist") "name" else "title"].str, "$type title"),
                artists = if (type == "artist") emptyList() else names(value["artists"]),
                kind = if (type == "artist") Track.KIND_ARTIST else Track.KIND_ALBUM,
                year = value["year"].int ?: 0, addedAt = date(entry["timestamp"].str))
        }
        internal fun playlist(p: JsonElement, fallbackOwner: String?, currentUid: String): Playlist {
            val owner = required(p["owner"]["uid"].str ?: p["uid"].str ?: fallbackOwner, "playlist owner")
            val kind = required(p["kind"].str, "playlist kind")
            val cover = p["cover"]["uri"].str?.replace("%%", "400x400")
            val image = cover?.let { if (it.startsWith("https://")) it else if (it.startsWith("//")) "https:$it" else "https://$it" }
            return Playlist(id = "$owner:$kind", name = required(p["title"].str, "playlist name"),
                trackCount = p["trackCount"].int ?: -1, ownedByMe = owner == currentUid,
                description = p["description"].str.orEmpty(), imageUrl = image,
                isPublic = when (p["visibility"].str) { "public" -> true; "private" -> false; else -> null })
        }
    }
}
