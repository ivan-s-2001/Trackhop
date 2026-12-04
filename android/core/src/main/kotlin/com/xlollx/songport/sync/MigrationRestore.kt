package com.xlollx.songport.sync

import com.xlollx.songport.model.Track
import com.xlollx.songport.net.json
import com.xlollx.songport.platform.Env
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.data.Tokens
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.io.File

/** Restore to the original service only, using native catalogue IDs. No removals. */
object MigrationRestore {
    private const val MAX_BYTES = 64 * 1024 * 1024
    private val supported = setOf("spotify_bridge", "ytm")
    private val libraryIds = setOf(MusicProvider.LIKED_ID, MusicProvider.ALBUMS_ID, MusicProvider.ARTISTS_ID)
    data class Entry(val section: MigrationSnapshot.Section, val tracks: List<Track>, val createCopy: Boolean)
    class Plan(val provider: String, val entries: List<Entry>, val skipped: List<String>, internal val session: Tokens)
    fun supports(provider: MusicProvider) = provider.serviceId in supported && provider.canWrite

    fun files(env: Env): List<File> = File(env.dataDir, "migration-backups").listFiles()
        .orEmpty().filter { it.isFile && it.name.matches(Regex("migration-[0-9]+-[a-fA-F0-9-]+\\.json")) }
        .sortedByDescending { it.lastModified() }

    fun read(file: File): MigrationSnapshot.Snapshot {
        require(file.length() in 1L..MAX_BYTES.toLong()) { "Invalid backup size" }
        val snapshot = json.decodeFromString<MigrationSnapshot.Snapshot>(file.readText().removePrefix("\uFEFF"))
        require(snapshot.schema == 1) { "Unsupported backup schema" }
        for (library in listOf(snapshot.source, snapshot.destination)) {
            require(library.sections.size <= 10000 && library.sections.sumOf { it.tracks.size.toLong() } <= 500000L)
            require(library.sections.map { it.playlist.id }.distinct().size == library.sections.size) { "Duplicate backup sections" }
            require(library.sections.all { it.playlist.trackCount < 0 || it.playlist.trackCount == it.tracks.size }) { "Incomplete backup" }
        }
        return snapshot
    }

    internal fun missing(saved: List<Track>, current: List<Track>): List<Track> {
        val ids = current.mapTo(HashSet()) { it.id }
        return saved.filter { ids.add(it.id) }
    }

    internal fun safeTrack(service: String, section: String, t: Track): Track {
        val kind = when (section) {
            MusicProvider.ALBUMS_ID -> Track.KIND_ALBUM
            MusicProvider.ARTISTS_ID -> Track.KIND_ARTIST
            else -> ""
        }
        require(t.kind == kind) { "Unexpected entry type in backup" }
        val id = t.id
        if (service == "spotify_bridge") {
            require(id.matches(Regex("[A-Za-z0-9]{22}"))) { "Invalid Spotify item ID" }
            val type = kind.ifEmpty { "track" }
            return t.copy(uri = "spotify:$type:$id", itemId = null)
        }
        require(service == "ytm")
        val valid = when (kind) {
            Track.KIND_ALBUM -> id.startsWith("MPREb") && id.matches(Regex("[A-Za-z0-9_-]{6,128}"))
            Track.KIND_ARTIST -> id.matches(Regex("[A-Za-z0-9_-]{10,128}"))
            else -> id.matches(Regex("[A-Za-z0-9_-]{11}"))
        }
        require(valid) { "Invalid YouTube Music item ID" }
        return t.copy(uri = null, itemId = null)
    }

    suspend fun prepare(env: Env, library: MigrationSnapshot.Library, target: MusicProvider,
                        selected: Set<String>): Plan {
        require(supports(target) && target.isConnected(env) && library.provider.substringBefore('@') == target.serviceId) {
            "Connect the original music service first"
        }
        val session = env.tokens.get(target.id) ?: error("Account disconnected")
        require(selected.isNotEmpty() && library.sections.map { it.playlist.id }.containsAll(selected))
        val entries = ArrayList<Entry>()
        val skipped = ArrayList<String>()
        for (s in library.sections.filter { it.playlist.id in selected }) {
            val id = s.playlist.id
            if ((MusicProvider.isLibrary(id) && (id !in libraryIds || !target.supportsLibrary(id, true))) ||
                (!MusicProvider.isLibrary(id) && (!target.canCreatePlaylists || !target.canSetVisibility))) {
                skipped += s.playlist.name
                continue
            }
            val tracks = s.tracks.map { safeTrack(target.serviceId, id, it) }
            if (MusicProvider.isLibrary(id)) {
                val current = withContext(MusicProvider.FreshRead) { target.tracks(env, id) }
                entries += Entry(s, missing(tracks, current), false)
            } else entries += Entry(s, tracks, true)
        }
        check(env.tokens.get(target.id) == session) { "Account changed" }
        return Plan(target.id, entries, skipped, session)
    }

    suspend fun apply(env: Env, target: MusicProvider, plan: Plan, progress: (String) -> Unit = {}): List<String> {
        require(supports(target) && target.id == plan.provider && target.isConnected(env))
        fun checkSession() {
            check(env.tokens.get(target.id) == plan.session) { "Account changed; restore stopped" }
            check(env.store.data.jobs.none { j -> (j.source.provider == target.id || j.target.provider == target.id) && j.id in SyncState.running.value }) {
                "Stop other syncs on this account first"
            }
        }
        val result = ArrayList<String>()
        for (entry in plan.entries) {
            checkSession()
            val p = entry.section.playlist
            progress(p.name)
            val id = if (entry.createCopy) {
                val created = target.createPlaylist(env, p.name.take(160) + " (restored)", MusicProvider.plainDescription(p.description).take(500))
                checkSession()
                target.setPlaylistVisibility(env, created.id, false)
                created.id
            } else p.id
            val current = if (entry.createCopy) emptyList() else withContext(MusicProvider.FreshRead) { target.tracks(env, id) }
            val pending = if (entry.createCopy) entry.tracks else missing(entry.tracks, current)
            val ordered = if (!entry.createCopy && pending.all { it.addedAt > 0 }) pending.sortedBy { it.addedAt }
                else if (!entry.createCopy) pending.asReversed() else pending
            for (chunk in ordered.chunked(20)) {
                checkSession()
                withContext(MusicProvider.OrderedAdds) { target.addTracks(env, id, chunk) }
            }
            checkSession()
            val actual = withContext(MusicProvider.FreshRead) { target.tracks(env, id) }
            val actualIds = actual.mapTo(HashSet()) { it.id }
            val verified = if (entry.createCopy) actual.map { it.id } == entry.tracks.map { it.id }
                else (current + entry.tracks).all { it.id in actualIds }
            check(verified) { "Restore could not verify ${p.name}; inspect the account before retrying." }
            result += "${p.name}: ${pending.size}"
        }
        return result
    }
}
