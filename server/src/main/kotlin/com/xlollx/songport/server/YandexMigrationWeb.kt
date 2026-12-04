package com.xlollx.songport.server

import com.xlollx.songport.model.PlaylistRef
import com.xlollx.songport.model.Schedule
import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** Bulk migration prepares manual jobs, never starts a write or removes an unrelated playlist. */
internal fun Web.yandexMigration(r: Web.Req) {
    if (edition != Html.Edition.DESKTOP) return send(r.ex, 404, errorPage(404))
    val sources = Providers.connectors().filter { it.serviceId == YandexMusicProvider.SERVICE && it.isConnected(env) }
    val targets = Providers.connectors().filter {
        it.isConnected(env) && it.canWrite && it.canCreatePlaylists &&
            it.serviceId in setOf(SpotifyWebServerProvider.SERVICE, YtmServerProvider.SERVICE)
    }
    val title = "Music migration"
    val body = StringBuilder(notice(r)).append(migrationSteps(if (r.query["src"] != null && r.query["dst"] != null) 2 else 1)).append(migrationAccounts()).append("""<p><a class="button secondary" href="/yandex-migrate/restore">Restore from backup</a></p>""")
    if (sources.isEmpty() || targets.isEmpty()) {
        return send(r.ex, 200, page(title, """<div class="card">Connect Yandex Music and a Spotify or YouTube Music web account first. <a href="/connectors">Services</a> · <a href="/yandex-migrate/restore">Restore backup</a></div>"""))
    }
    val args = if (r.method == "POST") r.form else r.query
    val src = sources.firstOrNull { it.id == args["src"] } ?: sources.first()
    val dst = targets.firstOrNull { it.id == args["dst"] } ?: targets.first()
    fun opts(list: List<MusicProvider>, id: String) = list.joinToString("") {
        """<option value="${h(it.id)}"${if (it.id == id) " selected" else ""}>${h(it.label(env))}</option>"""
    }
    body.append("""<form class="card" method="get" action="/yandex-migrate"><label>Source</label><select name="src">${opts(sources, src.id)}</select><label>Destination (web connector)</label><select name="dst">${opts(targets, dst.id)}</select><p><button>Continue to library</button></p></form>""")
    if (r.method != "POST" && (args["src"] == null || args["dst"] == null)) return send(r.ex, 200, page(title, body.toString()))
    if (args["src"] != src.id || args["dst"] != dst.id) return redirect(r.ex, "/yandex-migrate?err=${q("Choose connected accounts.")}")
    val sourceLists = runCatching { runBlocking { (src.libraryEntries(env, false) + src.playlists(env)).distinctBy { it.id } } }
        .getOrElse { return send(r.ex, 200, page(title, body.toString() + """<div class="card err">${h(it.message ?: "Source read failed")}</div>""")) }
    val targetLists = runCatching { runBlocking { dst.playlists(env).filter { it.ownedByMe }.distinctBy { it.id } } }
        .getOrElse { return send(r.ex, 200, page(title, body.toString() + """<div class="card err">${h(it.message ?: "Destination read failed")}</div>""")) }
    val allowed = sourceLists.filter { dst.supportsLibrary(it.id, true) }
    val back = "/yandex-migrate?src=${q(src.id)}&dst=${q(dst.id)}"
    if (r.method == "POST") {
        if (r.form["action"] == "backup") {
            val backup = runCatching { runBlocking { YandexMigrationBackup.capture(env, src, dst) } }
                .getOrElse { return redirect(r.ex, "$back&err=${q("Backup failed: " + (it.message ?: "unknown error"))}") }
            return redirect(r.ex, "$back&ok=${q("Local JSON backup saved: " + backup.name)}")
        }
        if (r.form["confirm"] != "on") return redirect(r.ex, "$back&err=${q("Confirm preparation.")}")
        val selected = r.rawForm.filter { it.first == "source" }.map { it.second }.toSet()
        val chosen = allowed.filter { it.id in selected }
        if (chosen.isEmpty() || chosen.size != selected.size) return redirect(r.ex, "$back&err=${q("Choose supported library entries.")}")
        val mirror = r.form["mirror"] == "on"
        if (mirror) {
            runCatching { runBlocking { YandexMigrationBackup.capture(env, src, dst) } }
                .getOrElse { return redirect(r.ex, "$back&err=${q("Migration preparation stopped: backup failed.")}") }
        }
        val existing = env.store.data.jobs
        val jobs = ArrayList<SyncJob>()
        val usedTargets = HashSet<String>()
        for (pl in chosen) {
            val target = if (MusicProvider.isLibrary(pl.id)) pl.id else r.form["target_${pl.id}"].orEmpty().ifBlank { null }
            if (target != null && !MusicProvider.isLibrary(pl.id) && targetLists.none { it.id == target }) {
                return redirect(r.ex, "$back&err=${q("The destination playlist is no longer available.")}")
            }
            if (existing.any { it.source.provider == src.id && it.source.playlistId == pl.id && it.target.provider == dst.id }) continue
            if (target != null && (!usedTargets.add(target) || existing.any { it.target.provider == dst.id && it.target.playlistId == target })) {
                return redirect(r.ex, "$back&err=${q("A destination already has a sync. Choose a different playlist.")}")
            }
            val name = targetLists.firstOrNull { it.id == target }?.name ?: pl.name
            jobs += SyncJob(UUID.randomUUID().toString(), pl.name,
                PlaylistRef(src.id, pl.id, pl.name), PlaylistRef(dst.id, target, name),
                schedule = Schedule.MANUAL, mirrorRemovals = mirror, keepOrder = true)
        }
        jobs.forEach { env.store.upsertJob(it) }
        env.store.flush()
        return redirect(r.ex, "/yandex-migrate/batch?src=${q(src.id)}&dst=${q(dst.id)}&ok=${q("Prepared ${jobs.size} manual syncs. Existing routes were skipped.")}")
    }
    body.append("""<p><a class="button secondary" href="/yandex-migrate/batch?src=${q(src.id)}&amp;dst=${q(dst.id)}">Review prepared migration</a></p>""")
    body.append("""<div class="card"><h3>1. Back up both libraries</h3><p>Read every available library section and playlist, including saved playlists where the service lists them. Backups contain metadata, not audio or account credentials.</p>${Html.postButton("/yandex-migrate", "Create local JSON backup", fields = mapOf("src" to src.id, "dst" to dst.id, "action" to "backup"))}<p class="muted">Saved under ${h(java.io.File(env.dataDir, "migration-backups").absolutePath)}.</p></div>""")
    body.append("""<form method="post" class="card" action="/yandex-migrate"><h3>2. Prepare migration</h3><input type="hidden" name="src" value="${h(src.id)}"><input type="hidden" name="dst" value="${h(dst.id)}"><p>Select the library sections and playlists. New playlists are created when the sync runs. Existing playlists are only used if explicitly selected.</p>""")
    body.append("""<div class="finder"><input id="migration-filter" type="search" placeholder="Find a section or playlist" aria-label="Search playlists"><button type="button" class="secondary" id="migration-all">Select all</button><button type="button" class="secondary" id="migration-none">Clear</button></div><div id="migration-list">""")
    for (pl in sourceLists) {
        val supported = pl in allowed
        body.append("""<div class="migration-row" data-name="${h(pl.name)}"><label class="check"><input type="checkbox" name="source" value="${h(pl.id)}"${if (supported) " checked" else " disabled"}> ${h(pl.name)}${if (pl.trackCount >= 0) " · ${pl.trackCount}" else ""}${if (!supported) " (unsupported)" else ""}</label>""")
        if (supported && !MusicProvider.isLibrary(pl.id)) {
            body.append("""<select name="target_${h(pl.id)}"><option value="">Create new playlist</option>""")
            targetLists.forEach { t -> body.append("""<option value="${h(t.id)}">${h(t.name)}</option>""") }
            body.append("</select>")
        }
        body.append("</div>")
    }
    body.append("""</div><div class="migration-options"><label><input type="radio" name="mirror" value="off" checked> <b>Add only</b><br><small>Keep existing destination music.</small></label><label><input type="radio" name="mirror" value="on"> <b>Replace selected sections</b><br><small>Review removals separately before applying.</small></label></div><p class="muted">Order is preserved where supported. Preparing manual syncs does not change music accounts.</p><label class="check"><input type="checkbox" name="confirm" required> Prepare selected sections</label><div class="migration-footer"><span id="migration-count" role="status">Select sections</span><button id="migration-next">Continue to review</button></div></form>
<script>(function(){var list=document.getElementById('migration-list'),search=document.getElementById('migration-filter'),count=document.getElementById('migration-count'),next=document.getElementById('migration-next');if(!list)return;
var boxes=Array.from(list.querySelectorAll('input[name=source]:not(:disabled)'));
function update(){var n=boxes.filter(function(b){return b.checked}).length;count.textContent=n+' of '+boxes.length+' selected';next.disabled=n===0;}
function select(on){boxes.forEach(function(b){b.checked=on});update();}
document.getElementById('migration-all').addEventListener('click',function(){select(true)});
document.getElementById('migration-none').addEventListener('click',function(){select(false)});
search.addEventListener('input',function(){var q=search.value.toLowerCase();list.querySelectorAll('.migration-row').forEach(function(r){r.hidden=!r.getAttribute('data-name').toLowerCase().includes(q)})});
list.addEventListener('change',update);update();})();</script>""")
    send(r.ex, 200, page(title, body.toString(), wide = true))
}
