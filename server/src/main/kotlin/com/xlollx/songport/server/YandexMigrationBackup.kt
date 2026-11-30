package com.xlollx.songport.server

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Track
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.platform.Env
import com.xlollx.songport.net.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID

/** A local metadata snapshot. Never contains OAuth credentials or cookies. */
internal object YandexMigrationBackup {
    @Serializable data class Section(val playlist: Playlist, val tracks: List<Track>)
    @Serializable data class Library(val provider: String, val accountName: String?, val sections: List<Section>)
    @Serializable data class Snapshot(val schema: Int = 1, val createdAt: Long, val source: Library, val destination: Library)

    internal suspend fun read(env: Env, provider: MusicProvider): Library {
        val library = com.xlollx.songport.sync.MigrationSnapshot.read(env, provider)
        return Library(library.provider, library.accountName, library.sections.map { Section(it.playlist, it.tracks) })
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
