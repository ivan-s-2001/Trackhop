package com.xlollx.songport.server

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Track
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.platform.Env
import com.xlollx.songport.net.json
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID

/** A local metadata snapshot. Never contains OAuth credentials or cookies. */
internal object YandexMigrationBackup {
    @Serializable data class Section(val playlist: Playlist, val tracks: List<Track>)
    @Serializable data class Library(val provider: String, val accountName: String?, val sections: List<Section>)
    @Serializable data class Snapshot(val schema: Int = 1, val createdAt: Long, val source: Library, val destination: Library)

    internal suspend fun read(env: Env, provider: MusicProvider): Library = withContext(MusicProvider.FreshRead) {
        val lists = (provider.libraryEntries(env, false) + provider.playlists(env)).distinctBy { it.id }
        val sections = lists.map { p ->
            val tracks = provider.tracks(env, p.id)
            if (p.trackCount >= 0 && p.trackCount != tracks.size)
                error("Incomplete or changed playlist: ${p.name} (${tracks.size}/${p.trackCount})")
            Section(p, tracks)
        }
        Library(provider.id, provider.accountName(env), sections)
    }

    suspend fun capture(env: Env, source: MusicProvider, destination: MusicProvider): File {
        val src = read(env, source)
        val dst = read(env, destination)
        return write(env, src, dst)
    }

    internal fun write(env: Env, src: Library, dst: Library): File {
        val snapshot = Snapshot(createdAt = System.currentTimeMillis(), source = src, destination = dst)
        val file = File(File(env.dataDir, "migration-backups"), "migration-${snapshot.createdAt}-${UUID.randomUUID()}.json")
        writePrivate(file, json.encodeToString(snapshot))
        return file
    }
}
