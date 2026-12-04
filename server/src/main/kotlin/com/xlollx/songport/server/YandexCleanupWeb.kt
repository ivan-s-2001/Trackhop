package com.xlollx.songport.server

import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.model.Playlist
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h
import com.xlollx.songport.sync.SyncEngine
import kotlinx.coroutines.withContext
import java.util.UUID

/** Explicit post-migration cleanup: never delete a mapped or otherwise referenced playlist. */
internal object YandexCleanupPolicy {
    fun extras(playlists: List<Playlist>, jobs: List<SyncJob>, destination: String): List<Playlist> {
        val protected = jobs.flatMap { job ->
            listOf(job.source, job.target).filter { it.provider == destination }.mapNotNull { it.playlistId }
        }.toSet()
        return playlists.distinctBy { it.id }.filter { !MusicProvider.isLibrary(it.id) && it.id !in protected }
    }
}

internal class YandexCleanupPreviews {
    data class Review(val source: String, val destination: String, val sourceIdentity: String,
                      val destinationIdentity: String, val sourceLibrary: YandexMigrationBackup.Library,
                      val destinationLibrary: YandexMigrationBackup.Library, val jobs: List<SyncJob>,
                      val candidates: Set<String>, val created: Long = System.currentTimeMillis())
    private var current: Pair<String, Review>? = null
    @Synchronized fun put(review: Review): String = UUID.randomUUID().toString().also { current = it to review }
    @Synchronized fun take(id: String): Review? {
        val item = current ?: return null
        if (item.first != id) return null
        current = null
        return item.second.takeIf { System.currentTimeMillis() - it.created in 0..900_000L }
    }
}

private fun Web.cleanupIdle(src: String, dst: String): Boolean =
    !Tasks.running("Yandex migration run") &&
        env.store.data.jobs.none { j ->
            (j.source.provider in setOf(src, dst) || j.target.provider in setOf(src, dst)) && runner.isRunning(j.id)
        }

private suspend fun Web.verifyMigrated(src: String, dst: String, library: YandexMigrationBackup.Library): List<SyncJob> {
    val target = Providers.byId(dst) ?: error("Destination disconnected.")
    val jobs = env.store.data.jobs.filter { it.source.provider == src && it.target.provider == dst }
    val required = library.sections.map { it.playlist.id }.toSet()
    if (required.isEmpty()) error("No source library entries. Cleanup is blocked.")
    val verified = ArrayList<SyncJob>()
    for (id in required) {
        if (!target.supportsLibrary(id, true)) error("Destination does not support every source section. Cleanup is blocked.")
        val j = jobs.filter { it.source.playlistId == id }.singleOrNull()
            ?: error("Every source section needs exactly one migration sync.")
        val targetId = j.target.playlistId ?: error("A destination playlist has not been created.")
        if (MusicProvider.isLibrary(id) && targetId != id) error("Library section mapping is incorrect.")
        if (!MusicProvider.isLibrary(id) && MusicProvider.isLibrary(targetId)) error("Playlist mapping is incorrect.")
        val report = j.lastReportId?.let { env.store.report(it) } ?: error("Run every migration sync before cleanup.")
        if (!j.mirrorRemovals || j.linkedJobId != null || j.archive || !report.ok || report.partial ||
            report.searchInterrupted || report.heldBack > 0 || report.ignored > 0 ||
            report.notAdded.isNotEmpty() || report.unmatched.isNotEmpty() || report.reviewTracks.isNotEmpty())
            error("Incomplete migration: ${j.name}")
        val plan = SyncEngine(env).plan(j, createTarget = false, interactive = true)
        if (plan.toAdd.isNotEmpty() || plan.toRemove.isNotEmpty() || plan.unmatched.isNotEmpty() ||
            plan.uncertain.isNotEmpty() || plan.ignored > 0 || plan.searchInterrupted ||
            plan.heldBackRemovals > 0 || plan.targetShrunkFrom > 0 ||
            plan.sourceCount == 0 || plan.sourceCount != plan.targetCount)
            error("Current libraries do not match: ${j.name}")
        verified += j
    }
    if (verified.map { it.target.playlistId }.distinct().size != verified.size)
        error("Multiple source sections map to the same destination.")
    return verified
}

internal fun Web.yandexCleanup(r: Web.Req) {
    if (edition != Html.Edition.DESKTOP) return send(r.ex, 404, errorPage(404))
    val args = if (r.method == "POST") r.form else r.query
    val src = args["src"].orEmpty()
    val dst = args["dst"].orEmpty()
    val source = Providers.byId(src)
    val target = Providers.byId(dst)
    val back = "/yandex-migrate/cleanup?src=${q(src)}&dst=${q(dst)}"
    val title = "Clean up extra playlists"
    if (source !is YandexMusicProvider || target == null ||
        target !is SpotifyWebServerProvider && target !is YtmServerProvider ||
        !source.isConnected(env) || !target.isConnected(env))
        return send(r.ex, 200, page(title, """<p>Connect the migration accounts first. <a href="/yandex-migrate">Back</a></p>"""))
    fun identity(id: String) = migrationSessionIdentity(env.tokens.get(id))
    if (r.method == "POST" && args["action"] == "preview") {
        if (!cleanupIdle(src, dst)) return redirect(r.ex, "$back&err=${q("Stop active syncs before cleanup.")}")
        val srcIdentity = identity(src) ?: return redirect(r.ex, back)
        val dstIdentity = identity(dst) ?: return redirect(r.ex, back)
        val task = Tasks.startOnce("Yandex playlist cleanup", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            t.progress = "Verifying all migrated sections…"
            val a = YandexMigrationBackup.read(env, source)
            val b = YandexMigrationBackup.read(env, target)
            val verified = verifyMigrated(src, dst, a)
            if (!cleanupIdle(src, dst) || identity(src) != srcIdentity || identity(dst) != dstIdentity)
                error("Accounts or syncs changed.")
            val extra = YandexCleanupPolicy.extras(b.sections.map { it.playlist }, env.store.data.jobs, dst)
            val candidates = ArrayList<Playlist>()
            val skipped = ArrayList<Playlist>()
            for (pl in extra) {
                t.progress = "Checking playlist: ${pl.name}"
                val allowed = when (target) {
                    is SpotifyWebServerProvider -> pl.id.matches(Regex("[A-Za-z0-9]{22}"))
                    is YtmServerProvider -> pl.id.matches(Regex("[A-Za-z0-9_-]+")) && target.canCleanupPlaylist(env, pl.id)
                    else -> false
                }
                if (allowed) candidates += pl else skipped += pl
            }
            val ticket = yandexCleanupPreviews.put(YandexCleanupPreviews.Review(src, dst, srcIdentity, dstIdentity, a, b, verified, candidates.map { it.id }.toSet()))
            val body = StringBuilder("""<div class="card"><p>All source sections passed migration checks. Only unmapped, unreferenced destination playlists are offered here.</p></div>""")
            if (candidates.isEmpty()) body.append("""<p>No eligible extra playlists.</p>""")
            else {
                body.append("""<form class="card" method="post" action="/yandex-migrate/cleanup"><input type="hidden" name="src" value="${h(src)}"><input type="hidden" name="dst" value="${h(dst)}"><input type="hidden" name="ticket" value="${h(ticket)}"><input type="hidden" name="action" value="apply"><p>Select playlists to remove from the destination:</p>""")
                for (pl in candidates) body.append("""<label class="check"><input type="checkbox" name="playlist" value="${h(pl.id)}"> ${h(pl.name)}</label>""")
                body.append("""<p>Type DELETE to confirm selected playlist removals.</p><input name="confirm" autocomplete="off" required><p><button class="danger">Remove selected playlists</button></p><p class="muted">A fresh backup and revalidation are required. Review expires after 15 minutes.</p></form>""")
            }
            if (skipped.isNotEmpty()) body.append("""<div class="card"><p>Not eligible for safe automatic removal:</p><ul>""" + skipped.joinToString("") { "<li>${h(it.name)}</li>" } + "</ul></div>")
            body.toString()
        } ?: return redirect(r.ex, "$back&err=${q("Cleanup already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    if (r.method == "POST" && args["action"] == "apply") {
        if (args["confirm"] != "DELETE") return redirect(r.ex, "$back&err=${q("Type DELETE to confirm.")}")
        val review = yandexCleanupPreviews.take(args["ticket"].orEmpty())
            ?: return redirect(r.ex, "$back&err=${q("Review expired or already used.")}")
        val ids = r.rawForm.filter { it.first == "playlist" }.map { it.second }.toSet()
        if (ids.isEmpty() || !review.candidates.containsAll(ids) || review.source != src || review.destination != dst ||
            identity(src) != review.sourceIdentity || identity(dst) != review.destinationIdentity || !cleanupIdle(src, dst))
            return redirect(r.ex, "$back&err=${q("Selection, accounts or syncs changed.")}")
        val task = Tasks.startOnce("Yandex playlist cleanup", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            t.progress = "Rechecking libraries and creating backup…"
            val a = YandexMigrationBackup.read(env, source)
            val b = YandexMigrationBackup.read(env, target)
            if (a != review.sourceLibrary || b != review.destinationLibrary || verifyMigrated(src, dst, a) != review.jobs)
                error("Libraries changed since review. Preview again.")
            val backup = YandexMigrationBackup.write(env, a, b)
            val result = StringBuilder("""<div class="card"><p>Backup: ${h(backup.name)}</p><ul>""")
            for (id in ids) {
                if (!cleanupIdle(src, dst) || identity(src) != review.sourceIdentity || identity(dst) != review.destinationIdentity ||
                    review.jobs.any { env.store.job(it.id) != it })
                    error("Accounts or syncs changed. Remaining removals stopped.")
                val before = b.sections.single { it.playlist.id == id }
                t.progress = "Removing: ${before.playlist.name}"
                val listed = withContext(MusicProvider.FreshRead) { target.playlists(env) }
                if (YandexCleanupPolicy.extras(listed, env.store.data.jobs, dst).none { it.id == id })
                    error("Playlist is missing or now referenced. Remaining removals stopped.")
                val current = withContext(MusicProvider.FreshRead) { target.tracks(env, id) }
                if (current != before.tracks || listed.single { it.id == id } != before.playlist)
                    error("Playlist changed. Remaining removals stopped.")
                when (target) {
                    is SpotifyWebServerProvider -> target.deletePlaylist(env, id)
                    is YtmServerProvider -> target.cleanupOwnedPlaylist(env, id)
                }
                val stillThere = withContext(MusicProvider.FreshRead) { target.playlists(env).any { it.id == id } }
                if (stillThere) error("Service did not confirm removal. Remaining removals stopped.")
                result.append("<li>Removed: ${h(before.playlist.name)}</li>")
            }
            result.append("</ul></div>").toString()
        } ?: return redirect(r.ex, "$back&err=${q("Cleanup already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    val body = notice(r) + migrationSteps(4) + """<div class="card"><p>Cleanup is separate from migration. It requires all source sections to have been mirrored and verified. No playlist is selected automatically. Other syncs' playlists are protected.</p>${Html.postButton("/yandex-migrate/cleanup", "Preview extra playlists", fields = mapOf("src" to src, "dst" to dst, "action" to "preview"))}<p><a href="/yandex-migrate/batch?src=${q(src)}&amp;dst=${q(dst)}">Back to migration</a></p></div>"""
    send(r.ex, 200, page(title, body))
}
