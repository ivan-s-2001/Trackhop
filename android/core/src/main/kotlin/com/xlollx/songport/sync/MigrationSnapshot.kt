package com.xlollx.songport.sync

import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Track
import com.xlollx.songport.net.json
import com.xlollx.songport.platform.Env
import com.xlollx.songport.providers.MusicProvider
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Metadata-only library snapshots; no credentials or audio are included. */
object MigrationSnapshot {
    @Serializable data class Section(val playlist: Playlist, val tracks: List<Track>)
    @Serializable data class Library(val provider: String, val accountName: String?, val sections: List<Section>)
    @Serializable data class Snapshot(val schema: Int = 1, val createdAt: Long, val source: Library, val destination: Library)

    suspend fun read(env: Env, provider: MusicProvider, progress: (String) -> Unit = {}): Library =
        withContext(MusicProvider.FreshRead) {
            val lists = (provider.libraryEntries(env, false) + provider.playlists(env)).distinctBy { it.id }
            Library(provider.id, provider.accountName(env), lists.mapIndexed { index, p ->
                progress("${provider.displayName}: ${index + 1}/${lists.size}")
                val tracks = provider.tracks(env, p.id)
                if (p.trackCount >= 0 && p.trackCount != tracks.size)
                    error("Incomplete or changed playlist: ${p.name} (${tracks.size}/${p.trackCount})")
                Section(p, tracks)
            })
        }

    suspend fun capture(env: Env, source: MusicProvider, destination: MusicProvider,
                        progress: (String) -> Unit = {}): File {
        val a = read(env, source, progress)
        val b = read(env, destination, progress)
        return write(env, Snapshot(createdAt = System.currentTimeMillis(), source = a, destination = b))
    }

    fun write(env: Env, snapshot: Snapshot): File {
        val directory = File(env.dataDir, "migration-backups")
        if (!directory.isDirectory && !directory.mkdirs()) error("Cannot create backup directory")
        val target = File(directory, "migration-${snapshot.createdAt}-${UUID.randomUUID()}.json")
        val temp = File(directory, target.name + ".tmp")
        try {
            java.io.FileOutputStream(temp).use {
                it.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return target
        } finally { temp.delete() }
    }
}
