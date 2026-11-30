package com.xlollx.songport.server

import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.model.SyncPlan
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h
import com.xlollx.songport.sync.SyncEngine
import java.util.UUID
import java.security.MessageDigest
import com.xlollx.songport.data.Tokens

/** Some web routes (YouTube Music) leave userId blank; include the channel and session identity.
 * Never render or persist this digest. A renewed or changed session requires a fresh review.
 */
internal fun migrationSessionIdentity(t: Tokens?): String? {
    if (t == null) return null
    val digest = MessageDigest.getInstance("SHA-256")
    fun part(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    part(t.userId); part(t.userName); part(t.accessToken)
    t.extra.toSortedMap().forEach { (k, v) -> part(k); part(v) }
    return java.util.Base64.getEncoder().encodeToString(digest.digest())
}

/** Preview approvals are one-time and local to the desktop session. They never contain credentials. */
internal class YandexBatchPreviews {
    data class Entry(val job: SyncJob, val remove: Set<String>, val blocked: Boolean)
    data class Review(val source: String, val destination: String, val sourceIdentity: String, val destinationIdentity: String,
                      val entries: List<Entry>, val created: Long = System.currentTimeMillis())
    private var ticket: Pair<String, Review>? = null
    @Synchronized fun put(review: Review): String = UUID.randomUUID().toString().also { ticket = it to review }
    @Synchronized fun take(id: String): Review? {
        val current = ticket ?: return null
        if (current.first != id) return null
        ticket = null
        return current.second.takeIf { System.currentTimeMillis() - it.created in 0..900_000L }
    }
}

private fun Web.yandexJobs(src: String, dst: String): List<SyncJob> {
    val source = Providers.byId(src) ?: return emptyList()
    val target = Providers.byId(dst) ?: return emptyList()
    if (source.serviceId != YandexMusicProvider.SERVICE || !source.isConnected(env) ||
        target.serviceId !in setOf(SpotifyWebServerProvider.SERVICE, YtmServerProvider.SERVICE) || !target.isConnected(env))
        return emptyList()
    return env.store.data.jobs.filter {
        it.source.provider == src && it.target.provider == dst &&
            it.linkedJobId == null && it.radio == null && !it.archive
    }
}

private fun unsafeMirror(job: SyncJob, p: SyncPlan): Boolean = job.mirrorRemovals &&
    (p.searchInterrupted || p.unmatched.isNotEmpty() || p.uncertain.isNotEmpty() ||
        p.ignored > 0 || p.heldBackRemovals > 0 || p.targetShrunkFrom > 0 || p.sourceCount == 0)

internal fun Web.yandexBatch(r: Web.Req) {
    if (edition != Html.Edition.DESKTOP) return send(r.ex, 404, errorPage(404))
    val args = if (r.method == "POST") r.form else r.query
    val src = args["src"].orEmpty()
    val dst = args["dst"].orEmpty()
    val back = "/yandex-migrate/batch?src=${q(src)}&dst=${q(dst)}"
    val jobs = yandexJobs(src, dst)
    val title = "Yandex migration review"
    if (jobs.isEmpty()) return send(r.ex, 200, page(title, """<div class="card">No prepared migration. <a href="/yandex-migrate">Prepare migration</a></div>"""))
    if (r.method == "POST" && args["action"] == "preview") {
        val selected = r.rawForm.filter { it.first == "job" }.map { it.second }.toSet()
        val chosen = jobs.filter { it.id in selected }
        if (chosen.isEmpty() || chosen.size != selected.size || chosen.any { runner.isRunning(it.id) })
            return redirect(r.ex, "$back&err=${q("Select prepared, idle syncs.")}")
        val sourceIdentity = migrationSessionIdentity(env.tokens.get(src)) ?: return redirect(r.ex, "$back&err=${q("Source disconnected.")}")
        val destinationIdentity = migrationSessionIdentity(env.tokens.get(dst)) ?: return redirect(r.ex, "$back&err=${q("Destination disconnected.")}")
        val task = Tasks.startOnce("Yandex migration preview", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            val entries = ArrayList<YandexBatchPreviews.Entry>()
            val body = StringBuilder(migrationSteps(3))
            chosen.forEachIndexed { i, job ->
                t.progress = "${i + 1}/${chosen.size}: ${job.name}"
                val result = runCatching { SyncEngine(env).plan(job, createTarget = false, interactive = true) }
                val p = result.getOrNull()
                if (p == null) {
                    body.append("""<div class="card err"><b>${h(job.name)}</b>: ${h(result.exceptionOrNull()?.message ?: "Read failed")}</div>""")
                    entries += YandexBatchPreviews.Entry(job, emptySet(), true)
                } else {
                    val blocked = unsafeMirror(job, p) || p.searchInterrupted
                    entries += YandexBatchPreviews.Entry(job, p.toRemove.map { it.id }.toSet(), blocked)
                    body.append("""<div class="card"><h3>${h(job.name)}</h3><p>Source: ${p.sourceCount} · Present: ${p.alreadyPresent} · Add: ${p.toAdd.size} · Remove: ${p.toRemove.size} · Not found: ${p.unmatched.size} · Review: ${p.uncertain.size}</p>""")
                    if (blocked) body.append("""<p class="err">Blocked: resolve missing or uncertain matches, incomplete reads or other safety warnings before a replacement.</p>""")
                    fun tracks(label: String, items: List<com.xlollx.songport.model.Track>) {
                        if (items.isEmpty()) return
                        body.append("""<details><summary>${h(label)} (${items.size})</summary><ul>""")
                        items.forEach { body.append("<li>${h(it.artistLine)} — ${h(it.title)}</li>") }
                        body.append("</ul></details>")
                    }
                    tracks("Add", p.toAdd)
                    tracks("Remove", p.toRemove)
                    tracks("Not found", p.unmatched)
                    tracks("Review", p.uncertain.map { it.source })
                    p.notes.forEach { body.append("""<p class="muted">${h(it)}</p>""") }
                    body.append("""<p><a href="/syncs/${q(job.id)}">Open individual sync</a></p></div>""")
                }
            }
            if (entries.none { it.blocked } && migrationSessionIdentity(env.tokens.get(src)) == sourceIdentity &&
                migrationSessionIdentity(env.tokens.get(dst)) == destinationIdentity) {
                val ticket = yandexPreviews.put(YandexBatchPreviews.Review(src, dst, sourceIdentity, destinationIdentity, entries))
                val count = entries.sumOf { it.remove.size }
                body.append("""<form method="post" class="card" action="/yandex-migrate/batch"><input type="hidden" name="src" value="${h(src)}"><input type="hidden" name="dst" value="${h(dst)}"><input type="hidden" name="action" value="apply"><input type="hidden" name="ticket" value="${h(ticket)}">
<label class="check"><input type="checkbox" name="confirm" required> Run ${entries.size} reviewed syncs and approve only the ${count} listed removal IDs. A changed plan can stop the operation.</label>
<p><button>Run migration sequentially</button></p><p class="muted">Approval expires after 15 minutes. A fresh backup is required before the first write.</p></form>""")
            } else body.append("""<div class="card err">Batch cannot run until every blocked sync is resolved. No account data was changed.</div>""")
            body.toString()
        } ?: return redirect(r.ex, "$back&err=${q("Preview already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    if (r.method == "POST" && args["action"] == "apply") {
        if (args["confirm"] != "on") return redirect(r.ex, "$back&err=${q("Confirmation required.")}")
        val review = yandexPreviews.take(args["ticket"].orEmpty())
            ?: return redirect(r.ex, "$back&err=${q("Preview expired or already used.")}")
        if (review.source != src || review.destination != dst || review.entries.any { it.blocked } ||
            review.sourceIdentity != migrationSessionIdentity(env.tokens.get(src)) ||
            review.destinationIdentity != migrationSessionIdentity(env.tokens.get(dst)) ||
            review.entries.any { e -> jobs.none { it == e.job } || runner.isRunning(e.job.id) })
            return redirect(r.ex, "$back&err=${q("Accounts or jobs changed. Preview again.")}")
        val task = Tasks.startOnce("Yandex migration run", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            t.progress = "Creating fresh local backup…"
            val source = Providers.byId(src) ?: error("Source disconnected")
            val target = Providers.byId(dst) ?: error("Destination disconnected")
            val backup = YandexMigrationBackup.capture(env, source, target)
            val body = StringBuilder("""<div class="card"><p>Backup: ${h(backup.name)}</p></div>""")
            for ((index, e) in review.entries.withIndex()) {
                if (review.sourceIdentity != migrationSessionIdentity(env.tokens.get(src)) ||
                    review.destinationIdentity != migrationSessionIdentity(env.tokens.get(dst))) {
                    body.append("""<p class="err">Account changed. Remaining syncs not started.</p>""")
                    break
                }
                t.progress = "${index + 1}/${review.entries.size}: ${e.job.name}"
                val report = runner.runYandexReviewed(e.job, e.remove, review.sourceIdentity, review.destinationIdentity)
                body.append("""<div class="card"><h3>${h(e.job.name)}</h3>""")
                if (report == null) {
                    body.append("""<p class="err">Not run. Remaining syncs stopped.</p></div>""")
                    break
                }
                body.append("""<p>Added: ${report.added} · Removed: ${report.removed} · Not found: ${report.unmatched.size}</p><p><a href="/syncs/${q(e.job.id)}">See report</a></p></div>""")
                if (!report.ok || report.partial || report.offline || report.unmatched.isNotEmpty() ||
                    report.reviewTracks.isNotEmpty() || report.notAdded.isNotEmpty() || report.heldBack > 0 || report.searchInterrupted || report.removed != e.remove.size) {
                    body.append("""<p class="err">Result differs from the reviewed plan. Remaining syncs not started; inspect the report and preview again.</p>""")
                    break
                }
            }
            body.append("""<p><a class="button secondary" href="/yandex-migrate/cleanup?src=${q(src)}&amp;dst=${q(dst)}">Review extra destination playlists</a></p>""")
            body.toString()
        } ?: return redirect(r.ex, "$back&err=${q("Migration already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    val body = StringBuilder(notice(r)).append(migrationSteps(3)).append(migrationAccounts())
    body.append("""<form class="card" method="post" action="/yandex-migrate/batch"><input type="hidden" name="src" value="${h(src)}"><input type="hidden" name="dst" value="${h(dst)}"><input type="hidden" name="action" value="preview"><h3>Prepared syncs</h3>""")
    jobs.forEach { job -> body.append("""<label class="check"><input type="checkbox" name="job" value="${h(job.id)}"${if (runner.isRunning(job.id)) " disabled" else " checked"}> ${h(job.name)} · ${if (job.mirrorRemovals) "Mirror" else "Add only"}</label>""") }
    body.append("""<p><button>Preview all selected syncs</button> <a href="/yandex-migrate">Back</a></p></form>""")
    body.append("""<p><a href="/yandex-migrate/cleanup?src=${q(src)}&amp;dst=${q(dst)}">Review extra destination playlists</a></p>""")
    send(r.ex, 200, page(title, body.toString()))
}
