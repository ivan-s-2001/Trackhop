package com.xlollx.songport.server

import com.xlollx.songport.providers.Providers
import com.xlollx.songport.server.Html.h
import com.xlollx.songport.sync.MigrationRestore
import java.util.UUID

internal class MigrationRestoreReview {
    private var pending: Triple<String, Long, MigrationRestore.Plan>? = null
    @Synchronized fun put(plan: MigrationRestore.Plan): String = UUID.randomUUID().toString().also {
        pending = Triple(it, System.currentTimeMillis(), plan)
    }
    @Synchronized fun take(id: String): MigrationRestore.Plan? {
        val p = pending ?: return null
        if (p.first != id) return null
        pending = null
        return p.third.takeIf { System.currentTimeMillis() - p.second in 0..900000L }
    }
}

internal fun Web.migrationRestore(r: Web.Req) {
    if (edition != Html.Edition.DESKTOP) return send(r.ex, 404, errorPage(404))
    val back = "/yandex-migrate/restore"
    val title = "Restore music backup"
    val args = if (r.method == "POST") r.form else r.query
    val files = MigrationRestore.files(env)
    val targets = Providers.connectors().filter { MigrationRestore.supports(it) && it.isConnected(env) }
    if (r.method == "POST" && args["action"] == "apply") {
        if (args["confirm"] != "on") return redirect(r.ex, "$back?err=${q("Confirm recovery.")}")
        val plan = migrationRestoreReview.take(args["ticket"].orEmpty()) ?: return redirect(r.ex, "$back?err=${q("Preview expired.")}")
        val target = targets.firstOrNull { it.id == plan.provider } ?: return redirect(r.ex, "$back?err=${q("Account disconnected.")}")
        val task = Tasks.startOnce("Restore music backup", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            val result = MigrationRestore.apply(env, target, plan) { t.progress = it }
            """<div class="card"><h3>Verified recovery</h3><ul>""" + result.joinToString("") { "<li>${h(it)}</li>" } + "</ul></div>"
        } ?: return redirect(r.ex, "$back?err=${q("Recovery already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    val file = files.firstOrNull { it.name == args["file"] }
    val body = StringBuilder(notice(r))
    body.append("""<div class="card"><p>Add missing library entries and create private copies of playlists. Existing music is never removed. Choose a backup and the original service.</p><form method="get" action="$back"><label>Backup</label><select name="file">""")
    files.forEach { f -> body.append("""<option value="${h(f.name)}"${if (file == f) " selected" else ""}>${h(f.name)}</option>""") }
    body.append("""</select><p><button${if (files.isEmpty()) " disabled" else ""}>Open backup</button></p></form></div>""")
    if (file == null) return send(r.ex, 200, page(title, body.toString()))
    val snapshot = runCatching { MigrationRestore.read(file) }.getOrElse { return send(r.ex, 200, page(title, body.toString() + "<p class=\"err\">Invalid backup.</p>")) }
    val library = snapshot.destination
    val eligible = targets.filter { it.serviceId == library.provider.substringBefore('@') }
    if (eligible.isEmpty()) return send(r.ex, 200, page(title, body.toString() + """<p>Connect ${h(library.provider)} first.</p>"""))
    if (r.method == "POST" && args["action"] == "preview") {
        val target = eligible.firstOrNull { it.id == args["target"] } ?: return redirect(r.ex, "$back?err=${q("Choose an account.")}")
        val selected = r.rawForm.filter { it.first == "section" }.map { it.second }.toSet()
        val task = Tasks.startOnce("Preview music restore", back, { env.log("migration", it) }, env.owner, env.marks) { t ->
            t.progress = "Reading current library…"
            val plan = MigrationRestore.prepare(env, library, target, selected)
            val result = StringBuilder("""<div class="card"><p>Restore into ${h(target.label(env))}. No deletions.</p><ul>""")
            plan.entries.forEach { e -> result.append("<li>${h(e.section.playlist.name)}: ${e.tracks.size} additions${if (e.createCopy) " · new copy" else ""}</li>") }
            result.append("</ul>")
            plan.skipped.forEach { result.append("<p>Unsupported: ${h(it)}</p>") }
            result.append("</div>")
            if (plan.entries.isNotEmpty()) {
                val ticket = migrationRestoreReview.put(plan)
                result.append("""<form class="card" method="post" action="$back"><input type="hidden" name="action" value="apply"><input type="hidden" name="ticket" value="${h(ticket)}"><label class="check"><input name="confirm" type="checkbox" required> Restore into the selected account</label><p><button>Restore</button></p></form>""")
            }
            result.toString()
        } ?: return redirect(r.ex, "$back?err=${q("Preview already running.")}")
        return redirect(r.ex, "/tools/task/${q(task.id)}")
    }
    body.append("""<form class="card" method="post" action="$back"><input type="hidden" name="file" value="${h(file.name)}"><input type="hidden" name="action" value="preview"><p>Saved account: ${h(library.accountName ?: library.provider)}</p><label>Destination account</label><select name="target">""")
    eligible.forEach { p -> body.append("""<option value="${h(p.id)}">${h(p.label(env))}</option>""") }
    body.append("</select>")
    library.sections.forEach { s -> body.append("""<label class="check"><input name="section" type="checkbox" value="${h(s.playlist.id)}" checked> ${h(s.playlist.name)} · ${s.tracks.size}</label>""") }
    body.append("""<p><button>Preview recovery</button></p></form>""")
    send(r.ex, 200, page(title, body.toString()))
}
