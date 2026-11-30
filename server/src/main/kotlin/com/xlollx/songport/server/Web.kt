package com.xlollx.songport.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.PlaylistRef
import com.xlollx.songport.model.Schedule
import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.providers.CredentialsProvider
import com.xlollx.songport.providers.DeezerProvider
import com.xlollx.songport.providers.JellyfinProvider
import com.xlollx.songport.providers.LastFmProvider
import com.xlollx.songport.providers.LocalFilesProvider
import com.xlollx.songport.providers.MusicProvider
import com.xlollx.songport.providers.OAuthProvider
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YouTubeProvider
import com.xlollx.songport.providers.RatingWriter
import com.xlollx.songport.server.Html.h
import com.xlollx.songport.sync.JobConflicts
import com.xlollx.songport.sync.PlaylistLinks
import com.xlollx.songport.sync.SoundCloudPublic
import com.xlollx.songport.sync.Labels
import com.xlollx.songport.sync.SyncFilter
import com.xlollx.songport.sync.SyncState
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors

/** A page this person's permissions on a shared server leave out (Permissions.kt). */
internal const val NOT_ALLOWED = """<div class="card"><p>This is not turned on for you on this server: ask its admin, on the Users page.</p><p><a href="/">Back</a></p></div>"""

/** The largest request body accepted: a playlist file is far smaller. */
private const val MAX_BODY = 20_000_000

/**
 * True when a POST comes from this server's own pages: its Origin is the address the browser used
 * (Host) or [baseUrl] (SONGPORT_URL, for a reverse proxy that rewrites Host). "Origin: null" is
 * refused. Without an Origin (older browsers), the fetch metadata or the Referer decide; with none of
 * them it is not a browser's cross-site form, and the password is still asked.
 */
internal fun sameOrigin(header: (String) -> String?, baseUrl: String): Boolean {
    fun hostOf(url: String) = url.substringAfter("://", "").substringBefore('/').lowercase()
    val allowed = setOfNotNull(header("Host")?.lowercase(), hostOf(baseUrl).ifEmpty { null })
    header("Origin")?.let { return hostOf(it) in allowed }
    header("Sec-Fetch-Site")?.let { return it == "same-origin" || it == "none" }
    header("Referer")?.let { return hostOf(it) in allowed }
    return true
}

/**
 * The web interface: services, syncs, runs and the log, as plain pages and forms. Served by the
 * JDK's own HTTP server; with SONGPORT_PASSWORD every page asks for it (HTTP basic auth).
 */
class Web(
    internal val env: ServerEnv,
    internal val runner: Runner,
    private val auth: Auth,
    private val password: String?,
    internal val version: String,
    internal val edition: Html.Edition = Html.Edition.SERVER,
    /** Desktop: stops the app (the page's "Quit" button). */
    private val onQuit: (() -> Unit)? = null,
    /** Desktop: brings its window up (a second start asks the running one). */
    private val onShow: (() -> Unit)? = null,
    /** Several people on one server (MultiUser.kt): whose pages these are; null on a single-user one. */
    internal val account: Html.Account? = null,
    /**
     * Several people: the data volume shared by everyone, which this user's folders (a backup's) may
     * not point into except their own part. Null for the admin and on a single-user server.
     */
    internal val sharedRoot: java.io.File? = null,
    /** SONGPORT_USER: the only user name the sign-in takes with [password]; null, any name. */
    private val user: String? = null,
) {
    /** Jellyfin Quick Connect codes waiting for their approval (AccountsWeb.kt). */
    internal val quickConnects = QuickConnects()
    internal val yandexSignIns = YandexDesktopSignIns()
    internal val yandexPreviews = YandexBatchPreviews()
    internal val yandexCleanupPreviews = YandexCleanupPreviews()
    internal val migrationRestoreReview = MigrationRestoreReview()

    /** The addresses a desktop install answers to; null (a server) answers to any. */
    @Volatile private var localHosts: Set<String>? = null

    /**
     * A server without a password that the network can reach (not Desktop, which answers this
     * computer only): anyone there opens its pages. It does not hand out the sign-ins, sealed or not.
     */
    internal val unprotected: Boolean get() = password == null && localHosts == null

    /**
     * Serves the pages on [port] (0: any free port, for tests); returns the running server.
     * [loopbackOnly] (desktop): listens on 127.0.0.1 only and answers only requests addressed to it
     * by that name or as localhost, so a web page that points its own domain at 127.0.0.1 (DNS
     * rebinding) cannot reach it.
     */
    fun start(port: Int, loopbackOnly: Boolean = false): HttpServer {
        val address = if (loopbackOnly) InetSocketAddress(InetAddress.getLoopbackAddress(), port) else InetSocketAddress(port)
        val server = HttpServer.create(address, 0)
        if (loopbackOnly) server.address.port.let { p -> localHosts = setOf("127.0.0.1:$p", "localhost:$p") }
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/", handler())
        server.start()
        env.log("web", "listening on port ${server.address.port}, reachable as ${env.baseUrl}")
        return server
    }

    /** Every request, answered and closed: what [start] serves, and what a shared server hands each user's requests to. */
    fun handler(): HttpHandler = HttpHandler { ex ->
        try {
            handle(ex)
        } catch (e: Exception) {
            env.log("web", "${ex.requestMethod} ${ex.requestURI.path}: ${e.javaClass.simpleName}: ${e.message}")
            runCatching { send(ex, 500, errorPage(500, "${e.javaClass.simpleName}: ${e.message.orEmpty()}")) }
        } finally {
            ex.close()
        }
    }

    /** True when this server's API would take [header] from [from]: its token, the command line's key, or the key of one of its group mailboxes. */
    fun acceptsApi(header: String?, from: InetAddress?): Boolean = calendarIs(header) || env.may(Permissions.API) && (LocalKey.matches(header, from) || Api.authorized(env, header) ||
        Api.listKeyMatches(env, header) || GroupMailboxes.capabilityOf(header)?.let { GroupMailboxes.knows(env, it) } == true)

    /** A shared server asking whose calendar address it is ("Calendar <token>", never a request's own header). */
    private fun calendarIs(header: String?): Boolean =
        Features.v2 && header?.startsWith(ServerCalendar.HEADER) == true && ServerCalendar.matches(env, header.removePrefix(ServerCalendar.HEADER))

    // ------------------------------------------------------------------ plumbing

    internal class Req(
        val ex: HttpExchange, val method: String, val path: List<String>, val query: Map<String, String>, val form: Map<String, String>,
        /** Uploaded files (multipart forms): field name to file name and content. */
        val files: Map<String, Multipart.File> = emptyMap(),
        /** The urlencoded form as sent, with repeated names (several ticked checkboxes). */
        val rawForm: List<Pair<String, String>> = emptyList(),
    )

    private fun handle(ex: HttpExchange) {
        // An encrypted set-up waiting for its password or its confirmation does not outlive its minutes (ConfigWeb.kt).
        Pending.expire()
        yandexSignIns.expire()
        val path = ex.requestURI.path.trim('/').split('/').filter { it.isNotEmpty() }.map { decode(it) }
        // Health checks (Docker, a reverse proxy) need no password.
        localHosts?.let { hosts ->
            if (ex.requestHeaders.getFirst("Host")?.lowercase() !in hosts) return send(ex, 403, "Unknown host", "text/plain")
        }
        if (path == listOf("health")) return send(ex, 200, "ok", "text/plain")
        // The installable app's manifest, icons and service worker (Pwa.kt): nothing private, and the
        // browser fetches them on its own, without the password.
        if (path.size == 1 && path[0] in Pwa.files && ex.requestMethod.uppercase() == "GET") {
            val (bytes, type) = Pwa.file(path[0]) ?: return send(ex, 404, "Not found", "text/plain")
            ex.responseHeaders.set("Content-Type", type)
            ex.responseHeaders.set("Cache-Control", if (path[0] == "sw.js") "no-cache" else "max-age=86400")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            return ex.responseBody.use { it.write(bytes) }
        }
        // The concerts' calendar (AlertsWeb.kt): a calendar app cannot sign in, the secret is in the address.
        if (Features.v2 && path.size == 2 && path[0] == "cal" && ex.requestMethod.uppercase() == "GET") {
            if (!ServerCalendar.matches(env, ServerCalendar.tokenOf(path[1]))) return send(ex, 404, "Not found", "text/plain")
            return send(ex, 200, ServerCalendar.ics(env), "text/calendar")
        }
        // The API has its own token (Tools › API) instead of the page's password, and no cookies to forge.
        if (path.size >= 2 && path[0] == "api" && path[1] == "v1") return api(ex, ex.requestMethod.uppercase(), path, parseForm(ex.requestURI.rawQuery ?: ""))
        // The MCP tools for AI assistants (McpWeb.kt): the API's token too.
        if (path == listOf("mcp")) return mcp(ex)
        if (!authorized(ex)) {
            ex.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Trackhop\", charset=\"UTF-8\"")
            return send(ex, 401, "Password required", "text/plain")
        }
        val method = ex.requestMethod.uppercase()
        // A form posted from another site is refused: every change comes from these pages.
        if (method == "POST" && !sameOrigin({ ex.requestHeaders.getFirst(it) }, env.baseUrl)) return send(ex, 403, "Cross-site request refused", "text/plain")
        val type = ex.requestHeaders.getFirst("Content-Type").orEmpty()
        // A playlist file goes to disk as it arrives, never whole into memory (#67): a library can be big.
        if (method == "POST" && path == listOf("files") && type.startsWith("multipart/form-data")) return uploadToDisk(ex, type)
        // A listening history export: big too (Tools › All-time stats).
        if (method == "POST" && path == listOf("tools", "lifetime") && type.startsWith("multipart/form-data")) return lifetimeUpload(ex, type)
        val bytes = if (method == "POST") ex.requestBody.readNBytes(MAX_BODY + 1) else ByteArray(0)
        if (bytes.size > MAX_BODY) return send(ex, 413, page("Too large", "<p>Files up to ${MAX_BODY / 1_000_000} MB.</p>"))
        val parts = if (type.startsWith("multipart/form-data")) Multipart.parse(type, bytes) else null
        val raw = if (method == "POST" && parts == null) parsePairs(String(bytes, StandardCharsets.UTF_8)) else emptyList()
        val form = parts?.fields ?: raw.toMap()
        val r = Req(ex, method, path, parseForm(ex.requestURI.rawQuery ?: ""), form, parts?.files.orEmpty(), raw)
        currentPath.set(path.joinToString("/"))
        when {
            path.isEmpty() -> home(r)
            path == listOf("style.css") -> send(ex, 200, Html.CSS, "text/css")
            path == listOf("log") -> log(r)
            path == listOf("callback") -> callback(r)
            path == listOf("quit") && onQuit != null && method == "POST" -> quit(r, onQuit)
            path == listOf("show") && onShow != null && method == "POST" -> { onShow(); send(ex, 200, "ok", "text/plain") }
            path[0] == "connectors" -> connectors(r, path.drop(1))
            // Before files/<name>: the playlist files all end in .csv, so "try" is never one.
            path == listOf("files", "try") && method == "POST" -> tryPatterns(r)
            path == listOf("files", "bulk") && method == "POST" -> bulkFiles(r)
            path == listOf("files", "text") && method == "POST" -> pasteText(r)
            path == listOf("files", "library") && method == "GET" -> libraryPage(r)
            path == listOf("files", "library") && method == "POST" -> libraryAdd(r)
            path.size == 2 && path[0] == "files" && method == "GET" -> download(r, path[1])
            path.size == 2 && path[0] == "files" && method == "POST" -> fileAction(r, path[1])
            path == listOf("files") && method == "POST" -> upload(r)
            path[0] == "tools" -> tools(r, path.drop(1))
            path == listOf("settings") -> settingsPage(r)
            path == listOf("settings", "notifications") -> notificationsPage(r)
            path == listOf("notifications") -> notificationHistoryPage(r)
            path == listOf("settings", "schedules") -> schedulesPage(r)
            path == listOf("tofix") -> toFixPage(r)
            path[0] == "playlists" -> playlists(r, path.drop(1))
            path == listOf("yandex-migrate", "phone") -> migrationPhone(r)
            path == listOf("yandex-migrate", "restore") -> migrationRestore(r)
            path == listOf("yandex-migrate", "cleanup") -> yandexCleanup(r)
            path == listOf("yandex-migrate", "batch") -> yandexBatch(r)
            path == listOf("yandex-migrate") -> yandexMigration(r)
            path[0] == "syncs" -> syncs(r, path.drop(1))
            // Multi syncs: one source, several targets (MultiWeb.kt).
            path[0] == "multi" -> multiPages(r, path.drop(1))
            else -> send(ex, 404, errorPage(404))
        }
    }

    private fun authorized(ex: HttpExchange): Boolean {
        val pw = password ?: return true
        val header = ex.requestHeaders.getFirst("Authorization") ?: return false
        if (!header.startsWith("Basic ")) return false
        val decoded = runCatching { String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8) }.getOrNull() ?: return false
        val given = decoded.substringAfter(':', "")
        val nameOk = user == null || decoded.substringBefore(':').trim().equals(user, ignoreCase = true)
        return MessageDigest.isEqual(given.toByteArray(), pw.toByteArray()) && nameOk
    }


    private fun decode(s: String) = URLDecoder.decode(s, StandardCharsets.UTF_8)

    private fun parsePairs(body: String): List<Pair<String, String>> = body.split('&').filter { it.isNotEmpty() }.map {
        decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
    }

    private fun parseForm(body: String): Map<String, String> = parsePairs(body).toMap()

    internal fun send(ex: HttpExchange, code: Int, body: String, type: String = "text/html") {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "$type; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("X-Frame-Options", "DENY")
        // Not "no-referrer": with it browsers send "Origin: null" on this page's own forms, which
        // [sameOrigin] must refuse. "same-origin" still tells other sites nothing.
        ex.responseHeaders.set("Referrer-Policy", "same-origin")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** A download that is not text (a .zip): the same headers as [send], without a charset. */
    internal fun sendBytes(ex: HttpExchange, code: Int, bytes: ByteArray, type: String) {
        ex.responseHeaders.set("Content-Type", type)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("X-Frame-Options", "DENY")
        ex.responseHeaders.set("Referrer-Policy", "same-origin")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    internal fun redirect(ex: HttpExchange, to: String) {
        ex.responseHeaders.set("Location", to)
        ex.sendResponseHeaders(303, -1)
    }

    /** "Trackhop server" or "Trackhop Desktop". */
    internal val productName: String get() = edition.product

    internal fun page(title: String, body: String, refresh: Int? = null, wide: Boolean = false) =
        Html.page(title, body, version, refresh, edition, currentPath.get().orEmpty(), account, theme = Theme.of(env), banner = updateBanner() + storageBanner() + offlineBanner(), wide = wide)

    /**
     * A friendly error page, in the server's language: what happened in plain words and where to go
     * from here (home; for an error of ours, the log too). The technical detail, if any, stays folded
     * away for whoever wants it, and in the log.
     */
    internal fun errorPage(code: Int, detail: String? = null): String {
        val missing = code == 404
        val title = env.text(if (missing) "web_err_404_title" else "web_err_500_title")
        val text = env.text(if (missing) "web_err_404_text" else "web_err_500_text")
        val log = if (missing) "" else """ <a class="button secondary" href="/log">${h(env.text("web_err_log"))}</a>"""
        val more = detail?.takeIf { it.isNotBlank() }?.let {
            """<details style="margin-top:18px;text-align:left"><summary>${h(env.text("web_err_details"))}</summary><pre style="white-space:pre-wrap">${h(it)}</pre></details>"""
        }.orEmpty()
        return page(title, """<div class="card" style="text-align:center;padding:32px 20px">
<p style="font-size:56px;font-weight:800;line-height:1;margin:0 0 8px" aria-hidden="true">$code</p>
<p style="margin:0 0 20px">${h(text)}</p>
<p><a class="button" href="/">${h(env.text("web_err_home"))}</a>$log</p>$more</div>""")
    }

    /** The path being answered, for the header's current tab. */
    private val currentPath = ThreadLocal<String>()

    /** A service's mark, as the app shows it. */
    internal fun logo(id: String, size: Int = 32): String {
        val p = Providers.byId(id)
        val ring = com.xlollx.songport.data.AccountColors.hex(env.store.data.settings.connectorColors[p?.id ?: id])
        return Html.logo(p?.serviceId ?: id, p?.brandColor, p?.label(env) ?: id, size, ring)
    }

    private fun quit(r: Req, stop: () -> Unit) {
        send(r.ex, 200, page("Trackhop has stopped", """<p>Scheduled syncs wait until you open Trackhop again. You can close this tab.</p>"""))
        // After the answer has left: stopping closes this server.
        Thread { Thread.sleep(300); stop() }.apply { isDaemon = false }.start()
    }

    internal fun notice(r: Req): String =
        (r.query["ok"]?.let { """<div class="card ok">${h(it)}</div>""" } ?: "") +
            (r.query["err"]?.let {
                """<div class="card err">${h(it)}""" +
                    (if (r.query["fix"] == "google-test-users") """<p><a class="button" href="${h(com.xlollx.songport.providers.GoogleSignIn.chooseAccount(com.xlollx.songport.providers.GoogleSignIn.audienceUrl(r.query["project"]?.takeIf { p -> p.all(Char::isDigit) }?.let { p -> "$p-" })))}" target="_blank" rel="noopener">Open Google's Audience page</a></p>""" else "") + "</div>"
            } ?: "")

    internal fun q(s: String) = java.net.URLEncoder.encode(s, StandardCharsets.UTF_8)

    // ------------------------------------------------------------------ home: the syncs

    private fun home(r: Req) {
        val jobs = env.store.data.jobs
        val running = SyncState.running.value
        val connected = Providers.connectors().filter { it.isConnected(env) || !it.requiresAuth }
        val body = StringBuilder(notice(r))
        val lastRun = jobs.maxOfOrNull { it.lastRunEpoch } ?: 0
        // As the app counts them: a multi sync is one.
        val listedCount = com.xlollx.songport.shared.Nway.listedSyncs(env.store.data).size
        body.append(
            """<div class="hero"><h2>Your playlists, everywhere</h2><p class="muted">${listedCount} ${if (listedCount == 1) "sync" else "syncs"} · ${connected.size} ${if (connected.size == 1) "service" else "services"}${if (lastRun > 0) " · last sync ${Html.date(lastRun)}" else ""}</p>
<div class="actions">${if (jobs.any { it.enabled }) Html.postButton("/syncs/all", if (running.isNotEmpty()) "Syncing…" else "Sync all now") else ""} <a class="hero-link" href="/tools/stats">Your numbers ›</a>${com.xlollx.songport.sync.ToFix.count(env.store.data).takeIf { it > 0 }?.let { """ <a class="hero-link" href="/tofix">To fix ($it) ›</a>""" } ?: ""}</div></div>""",
        )
        if (connected.size < 1) {
            body.append("""<div class="card">Connect a service first: <a href="/connectors">Services</a>.</div>""")
        }
        val side = homeSide()
        body.append("""<div class="dash${if (side.isEmpty()) " no-side" else if (HomeSide.place(env) == HomeSide.RIGHT) " side-right" else ""}"><div class="dash-main">""")
        body.append("""<p class="actions"><a class="button" href="/syncs/new">New sync</a> ${if (edition == Html.Edition.DESKTOP && Providers.connectors().any { it.serviceId == com.xlollx.songport.providers.YandexMusicProvider.SERVICE && it.isConnected(env) }) """<a class="button secondary" href="/yandex-migrate">Yandex migration</a>""" else ""} ${if (env.may(Permissions.RADIO)) """<a class="button secondary" href="/syncs/radio">$RADIO_ICON New radio sync</a> """ else ""}<a class="button secondary" href="/syncs/shazam">$SHAZAM_ICON New Shazam sync</a></p>""")
        if (jobs.isEmpty()) body.append("""<p class="muted">No syncs yet.</p>""")
        // Many syncs reaching one service at once (issue #56): said once, until the group changes.
        body.append(crowdCard())
        body.append(interruptedCards("/"))
        // Find and filter as in the app: a search (genre:metal asks for exactly that tag) and chips for
        // the favourites, the labels and the tags. The starred syncs come first.
        val filter = homeFilter(r.query).pruned(jobs)
        body.append(finder(jobs, filter))
        // A multi sync is one card, standing on its source's sync; its other syncs are behind it (as the app's list).
        val anchors = com.xlollx.songport.shared.Nway.anchors(env.store.data)
        val listedIds = com.xlollx.songport.shared.Nway.listedSyncs(env.store.data).mapTo(HashSet()) { it.id }
        val listed = jobs.filter { it.id in listedIds }
        val shown = Labels.favoritesFirst(filter.select(listed, env.store.data.reports, running.keys, env.store.data.settings.labels) { label(it) })
        // "Up to date", checked in the background: the next load (or the refresh while syncing) shows it.
        FreshnessServer.refresh(env, shown)
        if (jobs.isNotEmpty() && shown.isEmpty()) body.append("""<p class="muted">No sync matches. <a href="/">Show them all</a></p>""")
        // Several syncs at once: "Select" ticks them (plain links and a form, no JavaScript needed).
        val selecting = r.query["select"] == "1"
        if (shown.isNotEmpty()) body.append(bulkSyncsBar(homeLink(filter), shown.size, selecting))
        val tickAll = selecting && r.query["all"] == "1"
        for (job in shown) body.append(anchors[job.id]?.let { multiCard(it) } ?: jobCard(job, running.containsKey(job.id), if (selecting) bulkSyncTick(job, tickAll) else ""))
        body.append("</div>").append(side).append("</div>")
        send(r.ex, 200, page("Syncs", body.toString(), refresh = if (running.isNotEmpty()) 5 else null, wide = side.isNotEmpty()))
    }

    internal fun label(id: String): String = Providers.byId(id)?.label(env) ?: id

    /** The home page's filter, from its address: ?q=words&fav=1&label=id,id&tag=key:value,key. */
    private fun homeFilter(query: Map<String, String>): SyncFilter {
        val tags = LinkedHashMap<String, Set<String>>()
        query["tag"].orEmpty().split(',').mapNotNull { Labels.parseTag(it) }.forEach { (k, v) -> tags[k] = tags[k].orEmpty() + listOfNotNull(v) }
        return SyncFilter(
            query = query["q"].orEmpty(), favorite = query["fav"] == "1",
            labels = query["label"].orEmpty().split(',').filter { it.isNotBlank() }.toSet(), tags = tags,
            // The crowded-schedule card's "Show them": those syncs only.
            ids = query["ids"].orEmpty().split(',').filter { it.isNotBlank() }.toSet(),
        )
    }

    private fun homeLink(f: SyncFilter): String {
        val parts = listOfNotNull(
            f.query.takeIf { it.isNotBlank() }?.let { "q=${q(it)}" },
            "fav=1".takeIf { f.favorite },
            f.labels.takeIf { it.isNotEmpty() }?.let { "label=${q(it.joinToString(","))}" },
            f.tags.takeIf { it.isNotEmpty() }?.let { t -> "tag=" + q(t.flatMap { (k, vs) -> if (vs.isEmpty()) listOf(k) else vs.map { "$k:$it" } }.joinToString(",")) },
            f.ids.takeIf { it.isNotEmpty() }?.let { "ids=${q(it.joinToString(","))}" },
        )
        return if (parts.isEmpty()) "/" else "/?" + parts.joinToString("&")
    }

    /** The search field and the chips; nothing until there is something to find or filter by. */
    private fun finder(jobs: List<SyncJob>, f: SyncFilter): String {
        val labels = env.store.data.settings.labels
        fun chip(text: String, on: Boolean, to: SyncFilter, dot: String? = null) =
            """<a class="chip${if (on) " on" else ""}" href="${h(homeLink(to))}"${if (on) " aria-current=\"true\"" else ""}>${dot?.let { """<span class="chip-dot" style="background:${h(it)}"></span>""" } ?: ""}${h(text)}</a>"""
        val chips = StringBuilder()
        if (jobs.any { it.favorite }) chips.append(chip("★ Favourites", f.favorite, f.toggleFavorite()))
        // A label with a name, worn by a sync: one chip each.
        Labels.inUse(jobs).mapNotNull { Labels.find(labels, it) }.filter { it.name.isNotBlank() }.forEach { l ->
            chips.append(chip(l.name, l.id in f.labels, f.toggleLabel(l.id), Html.JOB_COLORS[l.color]?.first ?: l.color))
        }
        // A tag key alone is one chip; with values, one per value.
        Labels.keysInUse(jobs).forEach { k ->
            val on = f.tags.keys.firstOrNull { Labels.fold(it) == Labels.fold(k) }
            val values = Labels.valuesInUse(jobs, k)
            if (values.isEmpty()) chips.append(chip(k, on != null, f.toggleTag(on ?: k)))
            values.forEach { v ->
                val chosen = on?.let { f.tags[it] }.orEmpty().firstOrNull { Labels.fold(it) == Labels.fold(v) }
                chips.append(chip("$k: $v", chosen != null, f.toggleTag(on ?: k, chosen ?: v)))
            }
        }
        if (jobs.size < 5 && chips.isEmpty() && !f.isActive) return ""
        val kept = listOfNotNull(
            "fav" to "1".takeIf { f.favorite },
            "label" to f.labels.joinToString(","),
            "tag" to f.tags.flatMap { (k, vs) -> if (vs.isEmpty()) listOf(k) else vs.map { "$k:$it" } }.joinToString(","),
            "ids" to f.ids.joinToString(","),
        ).filter { !it.second.isNullOrEmpty() }.joinToString("") { (n, v) -> """<input type="hidden" name="$n" value="${h(v!!)}">""" }
        return """<form method="get" action="/" class="finder" role="search">$kept<input type="search" name="q" value="${h(f.query)}" placeholder="Find a sync (genre:metal for a tag)" aria-label="Find a sync"> <button class="secondary">Find</button>${if (f.isActive) """ <a href="/">Clear</a>""" else ""}</form>""" +
            (if (chips.isNotEmpty()) """<p class="chips">$chips</p>""" else "")
    }

    /** The tags other syncs use, as a hint under the editor's field. */
    private fun usedTags(job: SyncJob): String {
        val others = env.store.data.jobs.filter { it.id != job.id }
        val used = Labels.keysInUse(others).joinToString(", ") { k -> Labels.valuesInUse(others, k).let { vs -> if (vs.isEmpty()) k else vs.joinToString(", ") { "$k=$it" } } }
        return if (used.isEmpty()) "" else " In use: ${h(used)}."
    }

    private fun jobCard(job: SyncJob, isRunning: Boolean, tick: String = ""): String {
        val last = job.lastReportId?.let { env.store.report(it) }
        val status = when {
            isRunning -> progressText(job.id)
            last == null -> """<span class="muted">Never run</span>"""
            // The connection's failure in plain words, calmly: it runs again by itself.
            last.error != null && last.netError != null -> """<span class="net">☁︎ ${h(last.error)}</span>"""
            last.error != null -> """<span class="err">${h(last.error)}</span>"""
            else -> """<span class="ok">+${last.added} −${last.removed}</span>""" + ratingsSet(last.ratingsSet) + FreshnessServer.badge(env, job) +
                (if (last.unmatched.isNotEmpty()) """ <span class="muted">· ${last.unmatched.size} not found</span>""" else "") +
                (if (last.sourceEmpty && job.radio == null) """ <span class="err">· the source is empty</span>""" else "") +
                (if (last.hasReview()) """ · <a href="/syncs/${q(job.id)}/review/${q(last.id)}">Review</a>""" else "") +
                // Removals the last run held back: seen and confirmed on their own page, for one run.
                (if (last.heldBack > 0) """ · <a href="/syncs/${q(job.id)}/removals">${last.heldBack} ${if (last.heldBack == 1) "removal" else "removals"} held back</a>""" else "")
        }
        val next = Runner.nextRun(job)?.let { " · next ${Html.date(it)}" } ?: ""
        val radio = job.radio
        val onAir = radio?.let { runner.radio.status[job.id] }?.let { st ->
            if (st.error != null) """<br><span class="err">${h(st.error)}</span>""" else """<br><span class="ok">On air: ${h(st.lastTitle ?: "listening…")}</span>"""
        } ?: ""
        // A playlist written to File: its CSV, a click away.
        val file = if (Providers.byId(job.target.provider) is LocalFilesProvider) csvFiles().firstOrNull { it.nameWithoutExtension == job.target.playlistId } else null
        val download = file?.let { """ <a class="button secondary" href="/files/${q(it.name)}" download>Download CSV</a>""" } ?: ""
        // Up and down in the list: the order Run all and the app's widgets follow.
        val all = Labels.favoritesFirst(env.store.data.jobs)
        val at = all.indexOfFirst { it.id == job.id }
        val groups = (listOf(Labels.name(job, env.store.data.settings.labels)) + job.tags.map { (k, v) -> if (v.isEmpty()) k else "$k: $v" }).filter { it.isNotEmpty() }
            .joinToString("") { """ <span class="badge">${h(it)}</span>""" }
        val moves = (if (at > 0) " " + Html.postButton("/syncs/${q(job.id)}/move", "↑", "secondary", mapOf("to" to "up")) else "") +
            (if (at in 0 until all.size - 1) " " + Html.postButton("/syncs/${q(job.id)}/move", "↓", "secondary", mapOf("to" to "down")) else "")
        return """<div class="card" id="sync-${h(job.id)}"${Html.jobStyle(job.color)}><div class="row"><div class="who">$tick<span class="pair">${logo(job.via ?: job.source.provider, 36)}${logo(job.target.provider, 36)}</span><div><a href="/syncs/${q(job.id)}">${if (radio != null) "$RADIO_ICON " else ""}${if (job.shazam) "$SHAZAM_ICON " else ""}${if (job.aiPrompt != null) "$AI_ICON " else ""}${if (job.favorite) """<span title="Favourite" aria-label="Favourite">★</span> """ else ""}<b>${h(job.name)}</b></a><br>
<span class="muted">${if (radio != null) "${h(job.via?.let { label(it) }?.takeIf { it != radio.station } ?: "Radio")}: ${h(radio.station)}" else "${h(label(job.source.provider))}: ${h(job.source.playlistName)}"} → ${h(label(job.target.provider))}: ${h(job.target.playlistName.ifBlank { "new playlist" })}</span></div></div></div>
<div>
<span class="badge">${h(if (radio != null) com.xlollx.songport.sync.RadioTitles.describe(radio) else com.xlollx.songport.sync.Timing.describe(job))}</span>${if (job.archive) " <span class=\"badge\">keeps every track</span>" else if (job.mirrorRemovals) " <span class=\"badge\">mirror</span>" else ""}${if (job.linkedJobId?.let { env.store.job(it) } != null) " <span class=\"badge\">two-way${if (job.twoWayRemovals) ", removals too" else ""}</span>" else ""}${if (!job.enabled) " <span class=\"badge\">${job.scheduledOn?.let { "off, scheduled on ${h(it)}" } ?: "off"}</span>" else ""}$groups
<span class="muted">Last run ${Html.date(job.lastRunEpoch)}$next</span>$onAir
<div class="row"><div>$status</div><div class="actions">${if (isRunning) Html.postButton("/syncs/${q(job.id)}/stop", "Stop", "secondary") else Html.postButton("/syncs/${q(job.id)}/run", if (env.marks.interrupted(RunMarks.SYNC, job.id) != null) "Retry" else "Run now")}${if (!isRunning && last?.targetShrunkFrom?.let { it > 0 } == true) " " + Html.postButton("/syncs/${q(job.id)}/run-anyway", if (last?.targetEmptied == true) "Rebuild" else "Sync anyway", "secondary") else ""}$download$moves</div></div></div></div>"""
    }

    private fun progressText(jobId: String): String {
        val p = SyncState.running.value[jobId] ?: return """<span class="muted">Starting…</span>"""
        // The connection, not the service's limit: said in words, the countdown with it.
        if (p.step == com.xlollx.songport.model.Progress.Step.NETWORK_RETRY) {
            return """<span>${h(env.text("progress_network_retry", p.label.orEmpty(), (p.total - p.done).coerceAtLeast(0), p.attempt, p.attempts))}</span>"""
        }
        val step = p.step.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
        val count = if (p.total > 0) " ${p.done}/${p.total}" else ""
        val paused = when (SyncState.run(jobId)) {
            SyncState.Run.PAUSING -> " (pausing after this step…)"
            SyncState.Run.PAUSED -> " (paused)"
            else -> ""
        }
        val bar = p.percent?.let { """<progress max="100" value="$it"></progress>""" } ?: ""
        return """<span>${h(step)}$count$paused${p.label?.let { " · " + h(it) } ?: ""}</span>$bar"""
    }

    /** The timing fields of a sync's form: how often, at what time, on which days (sync/Timing). */
    internal fun timingFields(job: SyncJob?): String {
        val current = job?.let { com.xlollx.songport.sync.Timing.interval(it) } ?: 1440
        val steps = com.xlollx.songport.sync.Timing.STEPS.joinToString("") { m ->
            """<option value="$m"${if (m == current) " selected" else ""}>${h(com.xlollx.songport.sync.Timing.stepName(m))}</option>"""
        }
        // A weekly sync from before days could be chosen shows the day it last ran on.
        val ticked = job?.days?.ifEmpty { listOfNotNull(job.let(::weeklyDay)) }.orEmpty()
        val days = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").mapIndexed { i, d ->
            """<label class="check" style="display:inline-flex;margin-right:10px"><input type="checkbox" name="day" value="${i + 1}"${if ((i + 1) in ticked) " checked" else ""}> $d</label>"""
        }.joinToString("")
        return """<label>Runs</label><select name="every">$steps</select>
<label>At (for daily or longer, or on the days below)</label><input type="time" name="at" value="${h(job?.at ?: "09:00")}">
<label>On these days (weekly: the day ticked, today if none; otherwise optional)</label><div>$days</div>"""
    }

    /** The day of the week a weekly sync without days runs on: the day of its last run; null when it never ran or isn't weekly. */
    private fun weeklyDay(job: SyncJob): Int? =
        if (job.days.isEmpty() && com.xlollx.songport.sync.Timing.interval(job) >= 10080 && job.lastRunEpoch > 0)
            java.time.Instant.ofEpochMilli(job.lastRunEpoch).atZone(java.time.ZoneId.systemDefault()).dayOfWeek.value else null

    /**
     * What the destination does when the source changes, as three choices: only add (the default),
     * copy the latest version (Mirror removals), or keep every track (an archive, for a Discover
     * Weekly, a daylist or a chart). "The source changes by itself" goes with the latest version.
     */
    internal fun changesFields(job: SyncJob?): String {
        val mode = when { job?.archive == true -> "archive"; job?.mirrorRemovals == true -> "mirror"; else -> "add" }
        fun choice(value: String, text: String) =
            """<label class="check"><input type="radio" name="changes" value="$value"${if (value == mode) " checked" else ""}> $text</label>"""
        return """<label>When the source changes</label>
${choice("add", "Only add new tracks: what the destination already has stays")}
${choice("mirror", "Copy the latest version (replace): tracks removed from the source are removed from the destination")}
${choice("archive", "Keep every track (archive): nothing is ever removed, only new tracks are added, at the end. For Discover Weekly, Release Radar, a daylist or a chart")}
<label class="check"><input type="checkbox" name="follows"${if (job?.followsChanges == true) " checked" else ""}> With the latest version: the source changes by itself (a daylist, Discover Weekly), big removals need no confirmation</label>"""
    }

    /**
     * Two-way on a sync's form, as the app's editor: the tick makes (or deletes) the "↔" half, and
     * removals can travel too. The "↔" half is unpaired from the other sync's page: here it only
     * says whose half it is. Nothing for a sync that cannot be two-way; [job] null for a new one.
     */
    internal fun pairFields(job: SyncJob?): String {
        val other = job?.linkedJobId?.let { env.store.job(it) }
        val removals = """<label class="check"><input type="checkbox" name="twoWayRemovals"${if (other != null && job.twoWayRemovals && other.twoWayRemovals) " checked" else ""}> ${if (other != null) "Two-way with ${h(other.name)}: removals" else "With two-way: removals"} too. A track you remove on one side is removed on the other. Starts after the next run</label>"""
        if (job != null && other != null && twinOriginal(job) != null) {
            return """
<p class="muted">The ↔ half of the two-way sync <a href="/syncs/${q(other.id)}">${h(other.name)}</a>: it follows that sync's settings, and two-way is turned off there.</p>
$removals"""
        }
        if (job != null && other == null) twoWayProblem(job, listed = false)?.let { return if (job.radio != null || job.shazam) "" else """
<p class="muted">${h(it)}</p>""" }
        return """
<input type="hidden" name="pair" value="1"><label class="check"><input type="checkbox" name="twoWay"${if (other != null) " checked" else ""}> Two-way: also ${if (other != null) "keeps" else "creates"} the reverse sync (marked ↔), so tracks added on either side reach the other.${if (other != null) " Unticked, the reverse sync is deleted (the playlists stay as they are)" else " For two existing playlists of yours"}</label>
$removals"""
    }

    /**
     * "Copy star ratings" on a sync's form, where the sync offers it ([RatingWriter.offered]: a
     * playlist file towards a server that takes ratings); nothing otherwise.
     */
    internal fun ratingsField(job: SyncJob?, src: MusicProvider?, dst: MusicProvider?): String =
        if (!RatingWriter.offered(src, dst)) "" else """
<input type="hidden" name="ratings" value="1"><label class="check"><input type="checkbox" name="copyRatings"${if (job?.copyRatings == true) " checked" else ""}> Copy star ratings <span class="muted">(songs and albums rated in iTunes)</span></label>"""

    /** [job] with "Copy star ratings" as its form says, when the form offered it ([ratingsField]). */
    internal fun withRatings(job: SyncJob, r: Req): SyncJob =
        if (r.form["ratings"] == "1") job.copy(copyRatings = r.form["copyRatings"] == "on") else job

    /** A run's ratings set, after its added and removed figures; nothing when none. */
    internal fun ratingsSet(n: Int): String = if (n > 0) """ <span class="muted">· ★ $n ${if (n == 1) "rating" else "ratings"} set</span>""" else ""

    /** A sync with the choice of [changesFields] read from its form; the older "mirror" and "archive" checkboxes still count. */
    internal fun withChanges(job: SyncJob, r: Req): SyncJob {
        val mode = r.form["changes"] ?: when { r.form["archive"] == "on" -> "archive"; r.form["mirror"] == "on" -> "mirror"; else -> "add" }
        val mirror = mode == "mirror"
        return job.copy(mirrorRemovals = mirror, followsChanges = mirror && r.form["follows"] == "on", archive = mode == "archive")
    }

    /** A sync with the timing read from its form. */
    internal fun withTiming(job: SyncJob, r: Req): SyncJob {
        val every = r.form["every"]?.toIntOrNull() ?: return job
        val ticked = r.rawForm.filter { it.first == "day" }.mapNotNull { it.second.toIntOrNull() }
        // Weekly runs on a day of the week ("every Saturday at 09:00"): the one ticked, else today.
        val days = if (every >= 10080 && ticked.isEmpty()) listOf(weeklyDay(job) ?: java.time.LocalDate.now().dayOfWeek.value) else ticked
        return com.xlollx.songport.sync.Timing.apply(job, every, r.form["at"], days)
    }

    internal fun scheduleName(s: Schedule) = when (s) {
        Schedule.MANUAL -> "manual"
        Schedule.HOURLY -> "hourly"
        Schedule.EVERY_6H -> "every 6 h"
        Schedule.DAILY -> "daily"
        Schedule.WEEKLY -> "weekly"
    }

    // ------------------------------------------------------------------ services

    private fun connectors(r: Req, rest: List<String>) {
        val store = env.store
        if (rest.isEmpty()) return connectorList(r)
        // "Which service?": the chooser, or one service's ways in.
        if (rest == listOf("add") && r.method == "GET") return serviceChooser(r)
        // A radio station (one service per station) is added with its station (RadioWeb.kt).
        if (rest == listOf("station")) return radioConnectorAdd(r)
        if (rest == listOf("add") && r.method == "POST") {
            val service = r.form["service"].orEmpty()
            // "jellyfin@new" (or another=on): one more account of a service already on the list.
            val another = service.endsWith(Accounts.ANOTHER) || r.form["another"] == "on"
            val serviceId = service.removeSuffix(Accounts.ANOTHER)
            // A radio: its station first. Shazam: one, added at once.
            if (serviceId == com.xlollx.songport.sync.RadioConnectors.SERVICE) return redirect(r.ex, "/connectors/station")
            if (serviceId == com.xlollx.songport.sync.RadioConnectors.SHAZAM) {
                store.updateSettings { com.xlollx.songport.sync.RadioConnectors.addShazam(it).copy(connectorsInit = true) }
                return redirect(r.ex, "/connectors/shazam")
            }
            if (!another) {
                // As it always was: the service's main connector, added once.
                if (Providers.byId(service) != null && service !in store.data.settings.connectors) {
                    store.updateSettings { it.copy(connectors = it.connectors + service, connectorsInit = true) }
                    r.form["name"]?.trim()?.takeIf { it.isNotEmpty() }?.let { n -> Providers.byId(service)?.let { Accounts.rename(store, it, n) } }
                }
                return redirect(r.ex, "/connectors/${q(service)}")
            }
            val id = Accounts.add(store, serviceId, another = true, name = r.form["name"])
                ?: return redirect(r.ex, "/connectors?err=${q("Unknown service.")}")
            return redirect(r.ex, "/connectors/${q(id)}")
        }
        val provider = Providers.byId(rest[0]) ?: return send(r.ex, 404, page("Unknown service", "<p><a href=\"/connectors\">Back</a></p>"))
        val back = "/connectors/${q(provider.id)}"
        // The Quick Connect code's page only shows what was asked for: the POST that asked changed things.
        if (rest.drop(1) == listOf("quickconnect") && r.method == "GET") return quickConnectPage(r, provider)
        if (rest.getOrNull(1) == "yandex-device" && provider is com.xlollx.songport.providers.YandexMusicProvider) return yandexDevice(r, provider, rest.drop(2))
        // Every action changes something: POST only, so a link or an image on another site can't.
        if (rest.size > 1 && r.method != "POST") return send(r.ex, 405, page("Not allowed", "<p><a href=\"$back\">Back</a></p>"))
        if (rest.size == 3 && rest[1] == "quickconnect" && rest[2] == "poll") return quickConnectPoll(r, provider)
        when (rest.getOrNull(1)) {
            null -> connectorPage(r, provider)
            // Test the connection (ConnectionTestWeb.kt): three calls, read only.
            "test" -> if (!provider.requiresAuth || provider.isConnected(env)) connectionTestPage(r, provider) else redirect(r.ex, back)
            "settings" -> {
                val id = provider.serviceId
                store.updateSettings { s ->
                    var n = s
                    r.form["clientId"]?.let { v -> n = n.copy(clientIds = if (v.isBlank()) n.clientIds - id else n.clientIds + (id to v.trim())) }
                    r.form["clientSecret"]?.let { v -> n = n.copy(clientSecrets = if (v.isBlank()) n.clientSecrets - id else n.clientSecrets + (id to v.trim())) }
                    r.form["redirect"]?.let { v -> n = n.copy(deezerRedirectUrl = v.trim()) }
                    n
                }
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            "connect" -> {
                if (provider is CookieConnector) {
                    val result = runCatching { runBlocking { provider.connect(env, r.form["cookies"].orEmpty(), r.form["userAgent"]) } }
                    result.exceptionOrNull()?.let { return redirect(r.ex, "$back?err=${q(it.message ?: it.javaClass.simpleName)}") }
                    env.log("auth", "${provider.id} connected (pasted session)")
                    // A Deezer Family account: the profile is chosen on the page it lands on (#82).
                    val family = provider is DeezerWebServerProvider && provider.isFamily(env) && runCatching { runBlocking { provider.profiles(env) }.none { it.selected && !it.holder } }.getOrDefault(false)
                    return redirect(r.ex, "$back?ok=${q(if (family) "Connected. This is a Deezer Family account: choose the profile below." else "Connected.")}")
                }
                if (provider is CredentialsProvider) {
                    // The API key form (OpenSubsonic) posts mode=apikey: the key, no user or password.
                    val byKey = r.form["mode"] == "apikey" && provider.loginForm.offersApiKey
                    val result = runCatching {
                        runBlocking {
                            if (provider.loginForm.needsUrl && provider.offersSecondAddress)
                                provider.loginWithAddresses(env, r.form["url"].orEmpty(), r.form["url2"], r.form["user"].orEmpty(), r.form["secret"].orEmpty(), apiKey = if (byKey) r.form["apiKey"].orEmpty() else null)
                            else if (byKey) provider.loginWithApiKey(env, r.form["url"].orEmpty(), r.form["apiKey"].orEmpty())
                            else provider.login(env, r.form["url"].orEmpty(), r.form["user"].orEmpty(), r.form["secret"].orEmpty())
                        }
                    }
                    result.exceptionOrNull()?.let { return redirect(r.ex, "$back?err=${q(it.message ?: it.javaClass.simpleName)}") }
                    env.log("auth", "${provider.id} connected")
                    return redirect(r.ex, "$back?ok=${q("Connected.")}")
                }
                val url = runCatching { auth.begin(provider) }.getOrElse { return redirect(r.ex, "$back?err=${q(it.message ?: "")}") }
                    ?: return redirect(r.ex, "$back?err=${q("This service can't sign in from the server.")}")
                redirect(r.ex, url)
            }
            "disconnect" -> { yandexSignIns.cancel(provider.id); provider.disconnect(env); redirect(r.ex, "$back?ok=${q("Disconnected.")}") }
            // Every saved match to this service (#95: its library imported anew, the ids changed).
            "forget-matches" -> {
                val n = com.xlollx.songport.sync.SavedMatches.forgetAllTo(store, com.xlollx.songport.data.FileStore.family(provider.id))
                env.log("matches", "every saved match to ${provider.id} forgotten ($n)")
                redirect(r.ex, "$back?ok=${q("$n saved ${if (n == 1) "match" else "matches"} forgotten: the next syncs search them again.")}")
            }
            // "Reconnect": the session renewed on its own; when it cannot be, signed out and straight to its sign-in.
            "reconnect" -> {
                val done = runBlocking { SessionsKeepAlive.reconnect(env, provider) }
                when {
                    done.renewed -> redirect(r.ex, "$back?ok=${q(done.message)}")
                    !done.signedOut -> redirect(r.ex, "$back?err=${q(done.message)}")
                    // A sign-in in the service's own page: there at once. A pasted session or a password: its form, on the service's page.
                    provider !is CookieConnector && provider !is CredentialsProvider ->
                        runCatching { auth.begin(provider) }.getOrNull()?.let { redirect(r.ex, it) } ?: redirect(r.ex, "$back?err=${q(done.message)}")
                    else -> redirect(r.ex, "$back?err=${q(done.message)}")
                }
            }
            // A personal server's second address, set or taken away on a connected account (2.2).
            "address" -> {
                val c = provider as? CredentialsProvider
                if (c == null || !c.offersSecondAddress || !c.isConnected(env)) return redirect(r.ex, "$back?err=${q("Only a connected personal server has a second address.")}")
                c.setAwayAddress(env, r.form["url2"])
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            // YouTube Music: the channel the account acts as (its own, or one of its brand accounts).
            "channel" -> {
                val ytm = provider as? YtmServerProvider ?: return send(r.ex, 404, errorPage(404))
                val id = r.form["channel"].orEmpty().trim()
                // The profile's name from Google's list, so the form needs no script to send it.
                val name = r.form["name"]?.takeIf { it.isNotBlank() }
                    ?: runCatching { runBlocking { ytm.channels(env) } }.getOrNull()?.firstOrNull { it.id == id }?.name
                ytmProfiles.remove(ytm.id)
                val result = runCatching { runBlocking { ytm.setChannel(env, id, name) } }
                result.exceptionOrNull()?.let { return redirect(r.ex, "$back?err=${q(it.message ?: it.javaClass.simpleName)}") }
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            // Deezer (web): the Family profile the account acts as (#82).
            "profile" -> {
                val dz = provider as? DeezerWebServerProvider ?: return send(r.ex, 404, errorPage(404))
                val result = runCatching { runBlocking { dz.setProfile(env, r.form["profile"].orEmpty()) } }
                result.exceptionOrNull()?.let { return redirect(r.ex, "$back?err=${q(it.message ?: it.javaClass.simpleName)}") }
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            // YouTube (Google API): the note on an empty channel, kept as it is.
            "youtube-empty-keep" -> { youtubeEmpty[provider.id + "\n" + provider.accountName(env).orEmpty()] = false; redirect(r.ex, back) }
            "quickconnect" -> quickConnectStart(r, provider)
            "rename" -> {
                Accounts.rename(store, provider, r.form["name"].orEmpty())
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            // The ring round the account's logo (AccountsWeb.accountCard): one of the seven colours, or none.
            "color" -> {
                if (!Accounts.setColor(store, provider, r.form["color"])) return redirect(r.ex, "$back?err=${q("Unknown colour.")}")
                redirect(r.ex, "$back?ok=${q("Saved.")}")
            }
            "remove" -> {
                // An extra account that a sync uses is kept, as in the app: its syncs would stop finding it.
                if (!Accounts.remove(env, provider)) return redirect(r.ex, "$back?err=${q(env.text("account_remove_blocked"))}")
                redirect(r.ex, "/connectors")
            }
            else -> send(r.ex, 404, errorPage(404))
        }
    }

    private fun connectorList(r: Req) {
        val added = Providers.connectors()
        val body = StringBuilder(notice(r))
        // Find and filter as the app's Accounts: a search and one chip at a time (ServicesFilter).
        val chip = ServicesFilter.chip(r.query["kind"]) ?: ServicesFilter.Chip.ALL
        val find = r.query["q"].orEmpty()
        body.append(servicesFinder(find, chip, added.size))
        val shown = ServicesFilter.shown(env, added, find, chip)
        if (added.isNotEmpty() && shown.isEmpty()) body.append("""<p class="muted">No service matches. <a href="/connectors">Show them all</a></p>""")
        for (p in shown) {
            val state = when {
                !p.requiresAuth -> """<span class="ok">ready</span>"""
                p.isConnected(env) -> """<span class="ok">connected</span>""" + (p.accountName(env)?.let { " · " + h(it) } ?: "")
                !p.isConfigured(env) -> """<span class="muted">needs your key</span>"""
                else -> """<span class="muted">not connected</span>"""
            }
            body.append("""<div class="card"><div class="who">${logo(p.id, 40)}<div><a href="/connectors/${q(p.id)}"><b>${h(p.label(env))}</b></a>${unofficialBadges(p)}<br>$state</div></div></div>""")
        }
        // Adding one: "Which service?", with search and categories, as in the app (ServiceChooserWeb).
        body.append("""<p><a class="button" href="/connectors/add">${h(env.text("connector_add"))}</a></p>""")
        send(r.ex, 200, page("Services", body.toString()))
    }

    /** The web connectors are not an official API: said next to their name wherever they are listed. */
    private fun unofficialBadges(p: MusicProvider): String = when {
        p is CookieConnector -> """ <span class="badge">unofficial</span>""" + if (p.alpha) """ <span class="alpha">alpha</span>""" else ""
        p.linkOnly && p !is com.xlollx.songport.providers.PlaylistUrlProvider -> """ <span class="badge">unofficial</span>"""
        else -> ""
    }

    /**
     * The saved matches to [p]'s service, with a way to forget every one at once: a personal server
     * whose library was scanned anew gives its songs new ids (#95). Null when none are saved.
     */
    private fun savedMatchesCard(p: MusicProvider): String? {
        val service = com.xlollx.songport.data.FileStore.family(p.id)
        val n = com.xlollx.songport.sync.SavedMatches.countTo(env.store.data, service)
        if (n == 0) return null
        val list = if (com.xlollx.songport.Features.v2) """ <a href="/tools/matches?to=${q(service)}">See them</a>""" else ""
        return """<div class="card"><h3>Saved matches</h3><p class="muted">$n songs of your syncs are matched to songs on ${h(p.displayName)}.$list""" +
            (if (p.losesIds) " After its library is scanned anew or imported again, they may point to songs it no longer has: syncs find that out and search again, or forget them all here." else "") +
            "</p><p>" + Html.postButton("/connectors/${q(p.id)}/forget-matches", "Forget every saved match to ${p.displayName}", "secondary",
                confirm = "Forget the $n saved matches to ${p.displayName}? The next syncs search those songs again. Songs ignored there stay ignored.") + "</p></div>"
    }

    private fun connectorPage(r: Req, p: MusicProvider) {
        val body = StringBuilder(notice(r))
        val migrationService = edition == Html.Edition.DESKTOP && p.serviceId in setOf(com.xlollx.songport.providers.YandexMusicProvider.SERVICE, SpotifyWebServerProvider.SERVICE, YtmServerProvider.SERVICE)
        if (migrationService) body.append("""<p><a class="button secondary" href="/yandex-migrate">Return to migration</a></p>""")
        if (p is CookieConnector) body.append(if (p is YtmServerProvider) ytmNote() else webPlayerNote(p))
        // The app's note for File points to its own screens ("Save as file", Tools): here the list below says it.
        else if (p !is LocalFilesProvider) {
            body.append("""<div class="card"><p>${h(env.text(p.noteName))}</p>""")
            if (p.beta) body.append("""<p><span class="badge">beta</span></p>""")
            body.append("</div>")
        }
        when {
            p is LocalFilesProvider -> body.append(fileList(r.query["sample"].orEmpty(), all = r.query["all"] == "1"))
            p is com.xlollx.songport.providers.RadioProvider -> body.append(radioConnectorCard(p))
            p === com.xlollx.songport.providers.ShazamProvider -> body.append("""<div class="card"><p>$SHAZAM_ICON ${com.xlollx.songport.sync.RadioConnectors.syncsOf(env.store.data.jobs, p.id).size} sync(s) from Shazam.</p><p><a class="button" href="/syncs/shazam">$SHAZAM_ICON New sync from Shazam</a></p></div>""")
            !p.requiresAuth -> Unit
            p.isConnected(env) -> {
                body.append(
                    """<div class="card row"><div><span class="ok">Connected</span>${p.accountName(env)?.let { " as <b>" + h(it) + "</b>" } ?: ""}</div><div class="actions">""" +
                        Html.postButton("/connectors/${q(p.id)}/test", "Test the connection", "secondary") + " " +
                        // Renewed on its own; when it cannot be, signed out and on to its sign-in.
                        Html.postButton("/connectors/${q(p.id)}/reconnect", h(env.text("account_reconnect")), "secondary") + " " +
                        Html.postButton("/connectors/${q(p.id)}/disconnect", "Disconnect", "secondary") + "</div></div>" + quotaCard(p),
                )
                if (p is CredentialsProvider && p.loginForm.needsUrl && p.offersSecondAddress) body.append(addressCard(p))
            }
            p is CookieConnector -> body.append(cookieForm(p))
            p is CredentialsProvider -> {
                val isYandexDesktop = p is com.xlollx.songport.providers.YandexMusicProvider && edition == Html.Edition.DESKTOP
                if (isYandexDesktop && p is com.xlollx.songport.providers.YandexMusicProvider) {
                    body.append(yandexBrowserForm(p))
                    body.append("""<details><summary>${h(env.text("yandex_advanced_login"))}</summary>""")
                    body.append(yandexDeviceForm(p))
                }
                val f = p.loginForm
                body.append("""<form method="post" action="/connectors/${q(p.id)}/connect" class="card">""")
                body.append("""<p class="muted">${h(env.text(f.hintName))}</p>""")
                if (f.needsUrl) body.append("""<label>${h(env.text("login_url"))}</label><input type="url" name="url" required>""")
                if (f.needsUrl && p.offersSecondAddress) body.append(awayField())
                if (f.needsUser) body.append("""<label>${h(env.text("login_user"))}</label><input type="text" name="user" autocomplete="off"${if (f.userOptional) "" else " required"}>""")
                if (f.needsSecret) body.append(
                    """<label>${h(env.text(f.secretLabelName))}</label><input type="password" name="secret" autocomplete="new-password"${if (f.secretOptional) "" else " required"}>""",
                )
                body.append("""<p><button>${h(env.text("login_submit"))}</button></p></form>""")
                // Jellyfin without a password (single sign-on): a code approved from a device already signed in.
                if (p is JellyfinProvider && p.supportsQuickConnect) body.append(quickConnectForm(p))
                if (isYandexDesktop) body.append("</details>")
                // OpenSubsonic: an API key in place of the user and password.
                if (f.offersApiKey) body.append(apiKeyForm(p))
            }
            p is OAuthProvider -> body.append(oauthSetup(p))
            else -> body.append("""<div class="card muted">This service can't sign in from the server.</div>""")
        }
        if (p is YtmServerProvider && p.isConnected(env)) body.append(ytmChannelCard(p))
        if (p is DeezerWebServerProvider && p.isConnected(env)) body.append(deezerProfileCard(p))
        if (p is YouTubeProvider && p.isConnected(env)) body.append(youtubeEmptyNote(p))
        // Last.fm read with the user name only: the password, once, makes Loved tracks a target (#51).
        if (p is LastFmProvider && p.isConnected(env) && !p.canLove(env)) body.append(
            """<form method="post" action="/connectors/${q(p.id)}/connect" class="card"><h3>${h(env.text("lastfm_love_title"))}</h3>
<p class="muted">${h(env.text("lastfm_needs_password"))} ${h(env.text("lastfm_password_note"))}</p>
<input type="hidden" name="user" value="${h(p.accountName(env).orEmpty())}">
<label>${h(env.text("login_password"))}</label><input type="password" name="secret" autocomplete="current-password" required>
<p><button class="secondary">${h(env.text("login_submit"))}</button></p></form>""",
        )
        savedMatchesCard(p)?.let(body::append)
        body.append(accountCard(p))
        body.append("""<p>${Html.postButton("/connectors/${q(p.id)}/remove", if (p.slot.isEmpty()) "Remove from the list" else env.text("account_remove"), "danger",
            confirm = if (p.slot.isEmpty()) "Remove this service from the list?" else "${env.text("account_remove")}?")}</p>""")
        send(r.ex, 200, page(p.label(env), body.toString()))
    }

    /** Each YouTube Music account's profiles with their counts, read at most every ten minutes (two reads per profile). */
    private val ytmProfiles = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<com.xlollx.songport.ytmbridge.ChannelDto>>>()

    /** YouTube (Google API), per account: whether its channel was found empty after sign-in (false once kept). */
    private val youtubeEmpty = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * The profile the YouTube Music account acts as: its own channel, or a brand account where the
     * playlists and liked songs may live (issue #41, and the Reddit case of likes on the wrong one).
     * Each with how much music it holds; when the one in use is empty and another is not, a warning.
     * Read from Google when the page opens; a refusal is said, not fatal. No script: the server
     * finds the chosen profile's name itself.
     */
    private fun ytmChannelCard(p: YtmServerProvider): String {
        val sb = StringBuilder("""<form method="post" action="/connectors/${q(p.id)}/channel" class="card"><h3>Profile</h3>
<p class="muted">Playlists and liked songs are read from and written to this profile. Pick the one you use in the YouTube Music app.</p>""")
        val cached = ytmProfiles[p.id]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.second
        val channels = if (cached != null) Result.success(cached)
            else runCatching { runBlocking { p.channels(env, library = true) } }.onSuccess { ytmProfiles[p.id] = System.currentTimeMillis() to it }
        channels.exceptionOrNull()?.let { e ->
            sb.append("""<p class="muted">The profiles could not be read: ${h(e.message ?: e.javaClass.simpleName)}</p>""")
            p.channelName(env)?.let { sb.append("""<p>Current: <b>${h(it)}</b></p>""") }
            return sb.append("</form>").toString()
        }
        val chosen = p.channel(env).orEmpty()
        val list = channels.getOrThrow().map { it.copy(selected = it.id == chosen) }
        val current = list.firstOrNull { it.selected } ?: list.firstOrNull { it.id.isEmpty() }
        val better = p.betterChannel(env, list)
        if (current != null && better != null) sb.append(
            """<p class="warn">Trackhop is using <b>${h(current.name)}</b>, which has no playlists or liked songs. Your music seems to be on <b>${h(better.name)}</b>.</p>""",
        )
        fun counts(c: com.xlollx.songport.ytmbridge.ChannelDto): String? {
            if (c.playlists < 0 && c.likedSongs < 0) return null
            if (c.playlists == 0 && c.likedSongs == 0) return "no playlists, no liked songs"
            return listOfNotNull(
                when { c.playlists < 0 -> null; c.playlists == 0 -> "no playlists"; c.playlists == 1 -> "1 playlist"; else -> "${c.playlists} playlists" },
                when { c.likedSongs < 0 -> null; c.likedSongs == 0 -> "no liked songs"; c.likedSongs == 1 -> "1 liked song"; else -> "${c.likedSongs} liked songs" },
            ).joinToString(" · ")
        }
        list.forEach { c ->
            val checked = if (c.id.isEmpty()) chosen.isEmpty() else c.selected
            sb.append("""<label class="row"><input type="radio" name="channel" value="${h(c.id)}"${if (checked) " checked" else ""}> ${h(c.name)}""")
            val sub = listOfNotNull(if (c.id.isEmpty()) "(the account's own channel)" else c.byline, counts(c)).joinToString(" · ")
            if (sub.isNotEmpty()) sb.append(""" <span class="muted">${h(sub)}</span>""")
            if (c.id == better?.id) sb.append(""" <span class="ok">Your music is here</span>""")
            sb.append("</label>")
        }
        if (list.none { it.id.isEmpty() }) sb.append("""<label class="row"><input type="radio" name="channel" value=""${if (chosen.isEmpty()) " checked" else ""}> The account's own channel</label>""")
        sb.append("""<p><button class="secondary">Use this profile</button></p></form>""")
        return sb.toString()
    }

    /**
     * The profile of a Deezer Family account the calls are made as (#82): its profiles with their
     * pictures, read from Deezer when the page opens; nothing for an account that is not a Family one.
     */
    private fun deezerProfileCard(p: DeezerWebServerProvider): String {
        val list = runCatching { runBlocking { p.profiles(env) } }
        list.exceptionOrNull()?.let { e ->
            return if (!p.isFamily(env)) "" else """<div class="card"><h3>Profile</h3><p class="muted">The profiles could not be read: ${h(e.message ?: e.javaClass.simpleName)}</p></div>"""
        }
        val profiles = list.getOrThrow()
        if (profiles.isEmpty()) return ""
        val sb = StringBuilder("""<form method="post" action="/connectors/${q(p.id)}/profile" class="card"><h3>Profile</h3>
<p class="muted">A Deezer Family account: playlists and favourites are read from and written to this profile. Without a choice the account holder's profile is used, as before.</p>""")
        profiles.forEach { pr ->
            val pic = pr.picture?.let { """<img src="${h(it)}" alt="" width="32" height="32" style="border-radius:50%;vertical-align:middle" loading="lazy" referrerpolicy="no-referrer">""" }
                ?: """<span style="display:inline-grid;place-items:center;width:32px;height:32px;border-radius:50%;background:#a238ff;color:#fff;font-weight:600;vertical-align:middle">${h(pr.name.trim().take(1).uppercase())}</span>"""
            sb.append("""<label class="row"><input type="radio" name="profile" value="${h(pr.id)}"${if (pr.selected) " checked" else ""}> $pic ${h(pr.name)}""")
            if (pr.holder) sb.append(""" <span class="muted">(account holder)</span>""")
            sb.append("</label>")
        }
        return sb.append("""<p><button class="secondary">Use this profile</button></p></form>""").toString()
    }

    /**
     * YouTube (Google API): a channel with neither playlists nor liked videos, said once per account
     * (two quota units). Only Google's chooser picks another profile, so the way out is a new sign-in.
     */
    private fun youtubeEmptyNote(p: YouTubeProvider): String {
        val key = p.id + "\n" + p.accountName(env).orEmpty()
        val empty = youtubeEmpty.getOrPut(key) { runBlocking { p.looksEmpty(env) } }
        if (!empty) return ""
        return """<div class="card"><p class="warn">This channel has no playlists or liked songs. If your music is on another profile (a brand account), sign in again and pick that profile in Google's list.</p>
<div class="row">${Html.postButton("/connectors/${q(p.id)}/youtube-empty-keep", "Keep it", "secondary")} ${Html.postButton("/connectors/${q(p.id)}/connect", "Sign in again")}</div></div>"""
    }

    private fun ytmNote(): String = """<div class="card"><p><span class="badge">unofficial</span> <span class="alpha">alpha</span></p>
<p>YouTube Music through the music.youtube.com web player, signed in with the cookies of a browser where you are signed in. Not an official API: Google can change it, or block it, at any time.</p>
<p class="muted">Without the app's hidden browser every call is plain HTTP, which Google's abuse detection stops sooner, above all from a datacenter address: a server at home works best. When Google blocks this network, open music.youtube.com in a browser on the same network as this server, pass Google's check, then paste fresh cookies here. Signing out in that browser ends these cookies too. <a href="https://trackhop.org/guide/docker#youtube-music-unofficial">How to copy them</a></p></div>"""

    /**
     * Spotify and Deezer without a key: the cookie that names the account is HttpOnly, so it is copied
     * from the developer tools' cookie list (or the Cookie header of a request) rather than from a script.
     */
    private fun webPlayerNote(p: CookieConnector): String {
        p.pasteHelp?.let { help ->
            return """<div class="card"><p><span class="badge">unofficial</span> <span class="alpha">alpha</span></p>
<p>${h(p.familyName)} through its own web player: no public API, no developer key. A free account syncs its presets, shown as the liked songs (add only); playlists of your own need its paid plan and are not handled yet. Not an official API: against ${h(p.familyName)}'s terms, it can stop working whenever the player changes.</p>
$help</div>"""
        }
        val (service, about, cookie) = when (p) {
            is SpotifyWebServerProvider -> Triple(
                "Spotify",
                "Spotify without a developer key, through the open.spotify.com web player. The official route with your own key stays available as “Spotify”.",
                "<code>sp_dc</code> (and <code>sp_key</code>, <code>sp_t</code> when listed)",
            )
            else -> Triple(
                "Deezer",
                "Deezer without an app id (Deezer no longer registers new ones), through the deezer.com web player.",
                "<code>arl</code>",
            )
        }
        return """<div class="card"><p><span class="badge">unofficial</span> <span class="alpha">alpha</span></p>
<p>${h(about)} Signed in with the cookies of a browser where you are signed in. Not an official API: against $service's terms, it can stop working whenever the player changes.</p>
<p class="muted">In a desktop browser signed in to ${h(p.cookieSite)}, open the developer tools (F12), then <b>Application</b> (<b>Storage</b> in Firefox) › <b>Cookies</b> › <code>https://${h(p.cookieSite)}</code>, and copy $cookie as <code>name=value; name=value</code>. The <code>cookie:</code> header of any request to the site, a cookies.txt or a cookie-editor JSON export work too. They are as good as your password; signing out in that browser ends them: paste fresh ones then. <a href="https://trackhop.org/guide/docker#spotify-and-deezer-without-a-key-unofficial">How to copy them</a></p></div>"""
    }

    /** The pasted cookies: a Cookie header, cookies.txt or a JSON export, and optionally the browser's user agent. */
    private fun cookieForm(p: CookieConnector): String =
        """<form method="post" action="/connectors/${q(p.id)}/connect" class="card">
<p><a class="button secondary" href="https://${h(p.cookieSite)}" target="_blank" rel="noopener">Open ${h(p.displayName)}</a></p>
<label>${h(p.pasteLabel)}</label>
<textarea name="cookies" rows="6" required autocomplete="off" spellcheck="false" placeholder="${h(p.cookieExample)}  (the Cookie header, cookies.txt or a JSON export)"></textarea>
<details><summary>Advanced options</summary><label>Your browser's user agent (optional)</label>
<input type="text" name="userAgent" autocomplete="off" placeholder="Mozilla/5.0 … Chrome/… Safari/537.36"></details>
<p class="muted">Stored only in this server's data folder, readable by its owner only, and never written to the log.</p>
<p><button>Connect</button></p></form>"""

    /** The way in that needs no key for [p] (Spotify without Premium: Spotify (web)), where this server offers it. */
    internal fun keylessRoute(p: MusicProvider): MusicProvider? =
        if (p.serviceId != com.xlollx.songport.providers.SpotifyProvider.SERVICE) null
        else Providers.services().firstOrNull { it.serviceId == SpotifyWebServerProvider.SERVICE }

    /** Your own key for an OAuth service: the setup steps of the app, with this server's redirect address. */
    private fun oauthSetup(p: OAuthProvider): String {
        val guide = p.setupGuide
        val sb = StringBuilder("""<form method="post" action="/connectors/${q(p.id)}/settings" class="card">""")
        // Spotify without Premium gets no key: its first step names Spotify (web), where this server has it.
        val route = keylessRoute(p)
        if (guide != null) {
            sb.append("""<p>${h(env.text(guide.whyName))}</p><ol>""")
            env.textArray(guide.stepsArrayName).forEachIndexed { i, step ->
                val link = guide.stepUrls.getOrNull(i)?.let { """ <a href="${h(com.xlollx.songport.providers.GoogleSignIn.chooseAccount(it))}" target="_blank" rel="noopener">open</a>""" } ?: ""
                val text = if (i == 0 && route != null) step + " " + env.text("setup_spotify_no_key_route", route.displayName) else step
                sb.append("<li>${h(text)}$link</li>")
            }
            sb.append("</ol>")
            // The way that worked before a quicker one (kept as a fallback; Docker opened from another computer needs it).
            guide.longStepsArrayName?.let { name ->
                sb.append("""<details><summary>${h(env.text("setup_long_way_show"))}</summary><ol>""")
                env.textArray(name).forEachIndexed { i, step ->
                    val link = guide.longStepUrls.getOrNull(i)?.let { """ <a href="${h(com.xlollx.songport.providers.GoogleSignIn.chooseAccount(it))}" target="_blank" rel="noopener">open</a>""" } ?: ""
                    sb.append("<li>${h(step)}$link</li>")
                }
                sb.append("</ol></details>")
            }
        }
        val redirect = if (guide?.needsRedirectUrl == true) env.store.data.settings.deezerRedirectUrl.ifBlank { env.redirectUri } else env.redirectUri
        sb.append("""<p>Redirect address for this server: <code>${h(redirect)}</code></p>""")
        val label = guide?.let { env.text(it.fieldLabelName) } ?: "Client ID"
        sb.append("""<label>${h(label)}</label><input type="text" name="clientId" value="${h(p.ownClientId(env).orEmpty())}" autocomplete="off">""")
        if (guide?.needsSecret == true) {
            sb.append("""<label>Client secret</label><input type="password" name="clientSecret" placeholder="${if (p.ownClientSecret(env) != null) "saved" else ""}" autocomplete="new-password">""")
        }
        if (guide?.needsRedirectUrl == true) {
            sb.append("""<label>Redirect URL (https)</label><input type="url" name="redirect" value="${h(env.store.data.settings.deezerRedirectUrl)}" placeholder="${h(env.redirectUri)}">""")
        }
        sb.append("""<p><button class="secondary">Save</button></p></form>""")
        if (route != null) sb.append("""<div class="card">${Html.postButton("/connectors/add", env.text("setup_use_route", route.displayName), "secondary", mapOf("service" to route.serviceId))}</div>""")
        sb.append(
            if (p.isConfigured(env)) """<div class="card">${Html.postButton("/connectors/${q(p.id)}/connect", "Connect")} <span class="muted">You'll sign in on ${h(p.authDomain ?: p.displayName)} and come back here.</span></div>"""
            else """<div class="card muted">Save your key first, then connect.</div>""",
        )
        return sb.toString()
    }

    /** "&project=<number>" from a Google client ID (its project's number), for the Audience page link. */
    private fun projectOf(clientId: String?): String =
        clientId?.trim()?.let { Regex("""^(\d{6,})-""").find(it)?.groupValues?.get(1) }?.let { "&project=$it" } ?: ""

    private fun callback(r: Req) {
        // Deezer puts the token in the fragment, which never reaches a server: the page moves it into the query.
        if (r.query.isEmpty()) {
            return send(
                r.ex, 200,
                page("Signing in…", """<p class="muted">One moment…</p><script>
if (location.hash.length > 1) location.replace('/callback?' + location.hash.substring(1)); else location.replace('/connectors?err=' + encodeURIComponent('Nothing came back from the service.'));
</script>"""),
            )
        }
        val result = runCatching { runBlocking { auth.complete(r.query) } }
        result.onSuccess { p ->
            env.log("auth", "${p.id} connected")
            redirect(r.ex, "/connectors/${q(p.id)}?ok=${q("Connected.")}")
        }.onFailure { e ->
            env.log("auth", "sign-in failed: ${e.message}")
            redirect(r.ex, "/connectors?err=${q(e.message ?: e.javaClass.simpleName)}" + if (e is GoogleTestUserNeeded) "&fix=google-test-users" + projectOf(env.store.data.settings.clientIds[com.xlollx.songport.providers.YouTubeProvider.SERVICE]) else "")
        }
    }

    // ------------------------------------------------------------------ syncs

    private fun syncs(r: Req, rest: List<String>) {
        when {
            rest == listOf("new") -> newSync(r)
            rest == listOf("radio") && !env.may(Permissions.RADIO) -> send(r.ex, 403, page("Radio sync", NOT_ALLOWED))
            rest == listOf("radio") -> if (r.method == "POST") radioCreate(r) else radioNew(r)
            rest == listOf("shazam") -> if (r.method == "POST") shazamCreate(r) else shazamNew(r)
            rest == listOf("crowd") || rest == listOf("spread") -> crowdPages(r, rest[0])
            rest == listOf("all") && r.method == "POST" -> {
                startSyncs(env.store.data.jobs.filter { it.enabled })
                redirect(r.ex, "/")
            }
            // The home page's Select: several syncs run, turned on or off, or deleted at once (BulkSyncs.kt).
            rest == listOf("bulk") -> if (r.method == "POST") bulkSyncs(r) else redirect(r.ex, "/?select=1")
            rest.isEmpty() && r.method == "POST" -> createSync(r)
            rest.isEmpty() -> redirect(r.ex, "/")
            else -> {
                val job = env.store.job(rest[0]) ?: return send(r.ex, 404, page("Unknown sync", "<p><a href=\"/\">Back</a></p>"))
                val back = "/syncs/${q(job.id)}"
                if (rest.getOrNull(1) == "review") return review(r, job, rest.drop(2))
                if (rest.getOrNull(1) == "removals") return heldRemovals(r, job)
                // A sync of a multi sync is shown, run and changed with its group.
                if (r.method != "POST") com.xlollx.songport.shared.SharedGroups.sharedSide(job)?.let { multiGroup(it) }?.let { return redirect(r.ex, "/multi/${q(it.id)}") }
                if (r.method != "POST") return syncPage(r, job)
                when (rest.getOrNull(1)) {
                    "run" -> { runner.start(job); redirect(r.ex, back) }
                    "preview" -> startPreview(r, job)
                    // After a run stopped by the target's size check: the user says the smaller target is real.
                    "run-anyway" -> { env.store.confirmTargetShrink(job.id); runner.start(job); redirect(r.ex, back) }
                    "stop" -> { SyncState.stop(job.id); redirect(r.ex, back) }
                    "pause" -> { SyncState.pause(job.id); redirect(r.ex, back) }
                    "resume" -> { SyncState.resume(job.id); redirect(r.ex, back) }
                    "toggle" -> { enablePair(job, !job.enabled); redirect(r.ex, back) }
                    "schedule" -> {
                        val s = runCatching { Schedule.valueOf(r.form["schedule"].orEmpty()) }.getOrDefault(job.schedule)
                        val name = r.form["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: job.name
                        // What the swatches hold: a ready colour, a saved label ("label:<id>"), a colour of one's own, or none.
                        val pick = r.form["color"]?.let { c ->
                            when {
                                c == "custom" -> Html.customColor(r.form["customColor"])
                                c.startsWith("label:") -> c.removePrefix("label:").takeIf { id -> env.store.data.settings.labels.any { it.id == id } }
                                else -> c.takeIf { k -> k in Html.JOB_COLORS }
                            }
                        }
                        // The page's own form also carries the star, the tags and the colour's name.
                        val grouped = r.form["groups"] == "1"
                        val tags = if (grouped) Labels.cleanTags(r.form["tags"].orEmpty().split(',').mapNotNull { Labels.parseTag(it) }.associate { it.first to it.second.orEmpty() }) else job.tags
                        val timed = withSavedSchedule(withTiming(job.copy(name = name, schedule = s, favorite = if (grouped) r.form["favorite"] != null else job.favorite, tags = tags), r), r.form)
                        // A radio sync's form has no choice about changes: its source only grows.
                        val changed = if (job.radio != null) timed else withMatching(withRatings(withChanges(timed, r), r), r.form)
                        // Two-way and its removals, where the form offers them (see pairFields).
                        val paired = job.linkedJobId?.let { env.store.job(it) } != null
                        val offered = r.form["pair"] == "1"
                        val saved = runCatching {
                            val twoWay = if (offered) r.form["twoWay"] == "on" else null
                            pairing(changed, twoWay, if (offered) twoWay == true && r.form["twoWayRemovals"] == "on" else if (paired) r.form["twoWayRemovals"] == "on" else null)
                        }.getOrElse { return redirect(r.ex, "$back?err=${q(it.message ?: "Error")}") }
                        val warning = conflictWarning(saved)
                        // The colour and its name as the app's "Style" saves them: a name makes or renames a
                        // label for every sync wearing it. A form without the name leaves the labels alone.
                        val labelName = if (grouped) r.form["labelName"].orEmpty() else Labels.find(env.store.data.settings.labels, pick)?.name.orEmpty()
                        env.store.update { d ->
                            Labels.styled(d.copy(jobs = d.jobs.map { if (it.id == saved.id) saved else it }), setOf(saved.id), pick, labelName)
                        }
                        env.store.job(saved.id)?.let { settlePair(job, it) }
                        redirect(r.ex, "$back?ok=${q("Saved." + (warning?.let { " $it" } ?: ""))}")
                    }
                    "radio" -> {
                        if (!env.may(Permissions.RADIO)) return send(r.ex, 403, page("Radio sync", NOT_ALLOWED))
                        val base = job.radio ?: return redirect(r.ex, back)
                        val (radio, problem) = radioWindow(r.form, base)
                        if (radio == null) return redirect(r.ex, "$back?err=${q(problem!!)}")
                        env.store.upsertJob(job.copy(radio = radio))
                        runner.radio.tick(java.time.LocalDateTime.now())
                        redirect(r.ex, "$back?ok=${q("Saved: ${com.xlollx.songport.sync.RadioTitles.describe(radio)}.")}")
                    }
                    "delete" -> { deletePair(job); redirect(r.ex, "/") }
                    // The order of the list, of Run all and of the app's widgets, as in the app's card menu.
                    "move" -> {
                        // Positions are those of the list as shown: the starred syncs first.
                        val all = env.store.data.jobs
                        val at = Labels.favoritesFirst(all).indexOfFirst { it.id == job.id }
                        val wanted = when (val to = r.form["to"]) {
                            "up" -> at - 1
                            "down" -> at + 1
                            "top" -> 0
                            // A position typed as a number, counted from 1.
                            else -> to?.trim()?.toIntOrNull()?.minus(1)
                        }
                        if (wanted != null) env.store.moveJob(job.id, Labels.storeIndex(all, job.id, wanted.coerceAtLeast(0)))
                        redirect(r.ex, "/#sync-${job.id}")
                    }
                    else -> send(r.ex, 404, errorPage(404))
                }
            }
        }
    }

    internal fun usable(p: MusicProvider) = !p.requiresAuth || p.isConnected(env)

    /** What a link to a playlist on [src] looks like, for the form's hint. */
    private fun linkHint(src: MusicProvider): String = when (src.serviceId) {
        com.xlollx.songport.sync.NeteasePublic.SERVICE -> "https://music.163.com/#/playlist?id=…"
        com.xlollx.songport.sync.AnghamiPublic.SERVICE -> "https://play.anghami.com/playlist/…"
        com.xlollx.songport.sync.QqMusicPublic.SERVICE -> "https://y.qq.com/n/ryqq/playlist/…"
        com.xlollx.songport.sync.JioSaavnPublic.SERVICE -> "https://www.jiosaavn.com/featured/…"
        com.xlollx.songport.sync.GaanaPublic.SERVICE -> "https://gaana.com/playlist/…"
        com.xlollx.songport.providers.PlaylistUrlProvider.SERVICE -> "https://example.org/my-playlist.xspf"
        else -> "https://soundcloud.com/user/sets/…"
    }

    /** The playlist a pasted link names on [src]: the link itself, or where a short link lands. */
    internal suspend fun linkedPlaylist(src: MusicProvider, text: String): String? {
        PlaylistLinks.parse(text)?.takeIf { it.providerId == src.serviceId }?.let { return it.playlistId }
        if (src.serviceId == SoundCloudPublic.SERVICE) return SoundCloudPublic.pathFromLink(text)
        val url = Regex("""https?://[^\s<>"']+""").find(text)?.value ?: return null
        val landing = runCatching { com.xlollx.songport.net.Http.follow(url) }.getOrNull() ?: return null
        return (PlaylistLinks.parse(landing.url) ?: PlaylistLinks.parseAll(landing.page).firstOrNull())
            ?.takeIf { it.providerId == src.serviceId }?.playlistId
    }

    private fun newSync(r: Req) {
        val connected = Providers.connectors().filter(::usable).filter { !com.xlollx.songport.sync.RadioConnectors.isRadio(it.id) || env.may(Permissions.RADIO) }
        // Link-only sources need nothing added or connected: they are always offered as a source.
        val list = (connected + Providers.services().filter { it.linkOnly }).distinctBy { it.id }
        val src = r.query["src"]?.let { Providers.byId(it) }
        val dst = r.query["dst"]?.let { Providers.byId(it) }
        // A radio station or Shazam as the source: their own page, with the station or Shazam's playlist chosen.
        if (src != null && dst != null && com.xlollx.songport.sync.RadioConnectors.isRadio(src.id)) return redirect(r.ex, "/syncs/radio?connector=${q(src.id)}&dst=${q(dst.id)}")
        if (src != null && dst != null && src.id == com.xlollx.songport.sync.RadioConnectors.SHAZAM) return redirect(r.ex, "/syncs/shazam?dst=${q(dst.id)}")
        // "Send to a service" from a File playlist: that file is the source, chosen beforehand.
        val srcPlaylist = r.query["srcPlaylist"].orEmpty()
        val body = StringBuilder(notice(r))
        if (connected.isEmpty()) {
            body.append("""<div class="card">Connect a service first: <a href="/connectors">Services</a>.</div>""")
            return send(r.ex, 200, page("New sync", body.toString()))
        }
        if (src == null || dst == null) {
            // A file sent to a service goes to a service, not back into File (nor to Last.fm's loved tracks).
            fun options(writable: Boolean) = list.filter { !writable || (it.canWrite && (src == null || it.id != src.id) && (srcPlaylist.isEmpty() || it.canCreatePlaylists)) }
                .joinToString("") { """<option value="${h(it.id)}"${if (!writable && it.id == src?.id) " selected" else ""}>${h(it.label(env))}</option>""" }
            body.append(
                """<form method="get" action="/syncs/new" class="card"><label>From</label><select name="src">${options(false)}</select>
${if (srcPlaylist.isNotEmpty()) """<input type="hidden" name="srcPlaylist" value="${h(srcPlaylist)}">""" else ""}
<label>To</label><select name="dst">${options(true)}</select><p><button>Next</button></p></form>""",
            )
            // The same source on several services at once (MultiWeb.kt), as the app's editor offers.
            if (srcPlaylist.isEmpty()) body.append(
                """<p class="actions"><b>One target</b> <a class="button secondary" href="/multi/new">Several targets</a> <span class="muted">One playlist kept on several services, each following its own way.</span></p>""",
            )
            return send(r.ex, 200, page("New sync", body.toString()))
        }
        val srcLists = runCatching { if (src.linkOnly) emptyList() else runBlocking { src.libraryEntries(env, false) + src.playlists(env) } }
        val dstLists = runCatching { runBlocking { dst.libraryEntries(env, true) + dst.playlists(env).filter { it.ownedByMe } } }
        srcLists.exceptionOrNull()?.let { body.append("""<div class="card err">${h(src.label(env))}: ${h(it.message)}</div>""") }
        dstLists.exceptionOrNull()?.let { body.append("""<div class="card err">${h(dst.label(env))}: ${h(it.message)}</div>""") }
        fun opts(ps: List<Playlist>, chosen: String = "") = ps.joinToString("") { p ->
            """<option value="${h(p.id)}"${if (chosen.isNotEmpty() && p.id == chosen) " selected" else ""}>${h(p.name)}${if (p.trackCount >= 0) " (${p.trackCount})" else ""}</option>"""
        }
        val schedules = Schedule.values().joinToString("") { """<option value="${it.name}"${if (it == Schedule.DAILY) " selected" else ""}>${h(scheduleName(it))}</option>""" }
        body.append(
            """<form method="post" action="/syncs" class="card">
<input type="hidden" name="src" value="${h(src.id)}"><input type="hidden" name="dst" value="${h(dst.id)}">
${if (src.linkOnly) """<label>Public link on ${h(src.label(env))}</label><input type="url" name="srcLink" required placeholder="${linkHint(src)}">"""
            else """<label>From ${h(src.label(env))}</label><select name="srcPlaylist" required>${opts(srcLists.getOrDefault(emptyList()), srcPlaylist)}</select>"""}
<label>To ${h(dst.label(env))}</label><select name="dstPlaylist">${if (dst.canCreatePlaylists) "<option value=\"\">A new playlist with the same name</option>" else ""}${opts(dstLists.getOrDefault(emptyList()))}</select>
<label>Name of the sync (optional)</label><input type="text" name="name">
${timingFields(null)}
${changesFields(null)}${ratingsField(null, src, dst)}${pairFields(null)}${matchingFields(null)}
<p><button>Create</button> <a class="button secondary" href="/syncs/new">Back</a></p></form>""",
        )
        send(r.ex, 200, page("New sync", body.toString()))
    }

    private fun createSync(r: Req) {
        val src = Providers.byId(r.form["src"].orEmpty()) ?: return redirect(r.ex, "/syncs/new?err=${q("Pick a source.")}")
        val dst = Providers.byId(r.form["dst"].orEmpty()) ?: return redirect(r.ex, "/syncs/new?err=${q("Pick a destination.")}")
        val back = "/syncs/new?src=${q(src.id)}&dst=${q(dst.id)}"
        // A link-only source (SoundCloud, NetEase, QQ Music): the pasted link, short links followed,
        // is the playlist, and reading its name now says at once whether it is public.
        val linked = if (src.linkOnly) {
            val path = runBlocking { linkedPlaylist(src, r.form["srcLink"].orEmpty()) }
                ?: return redirect(r.ex, "$back&err=${q("Not a link to a public playlist on ${src.label(env)}.")}")
            runCatching { runBlocking { src.playlistInfo(env, path) } }.getOrElse { return redirect(r.ex, "$back&err=${q(it.message ?: "Error")}") }
        } else null
        val srcId = linked?.id ?: r.form["srcPlaylist"].orEmpty().ifBlank { return redirect(r.ex, "$back&err=${q("Pick a playlist.")}") }
        val dstId = r.form["dstPlaylist"].orEmpty().ifBlank { null }
        // Only playlists the services list, as the form offered them: an id is also a path or a URL
        // part for some connectors (a CSV file name), never something typed in.
        val srcName = linked?.name ?: runCatching { runBlocking { (src.libraryEntries(env, false) + src.playlists(env)).firstOrNull { it.id == srcId }?.name } }
            .getOrElse { return redirect(r.ex, "$back&err=${q("${src.label(env)}: ${it.message}")}") }
            ?: return redirect(r.ex, "$back&err=${q("Pick a playlist.")}")
        if (dstId == null && !dst.canCreatePlaylists) return redirect(r.ex, "$back&err=${q("Pick a playlist.")}")
        // As in the app: two playlists of one account are fine (an archive of Discover Weekly), and so
        // are two accounts of one service (two Jellyfin servers); one playlist onto itself is not.
        if (src.id == dst.id && dstId == srcId) return redirect(r.ex, "$back&err=${q(env.text("error_same_playlist"))}")
        val dstName = dstId?.let { id ->
            runCatching { runBlocking { (dst.libraryEntries(env, true) + dst.playlists(env).filter { it.ownedByMe }).firstOrNull { it.id == id }?.name } }
                .getOrElse { return redirect(r.ex, "$back&err=${q("${dst.label(env)}: ${it.message}")}") }
                ?: return redirect(r.ex, "$back&err=${q("Pick a playlist.")}")
        } ?: srcName
        val job = SyncJob(
            id = UUID.randomUUID().toString(),
            name = r.form["name"].orEmpty().ifBlank { srcName },
            source = PlaylistRef(src.id, srcId, srcName),
            target = PlaylistRef(dst.id, dstId, dstName),
            schedule = runCatching { Schedule.valueOf(r.form["schedule"].orEmpty()) }.getOrDefault(Schedule.MANUAL),
        ).let { withMatching(withRatings(withChanges(withTiming(it, r), r), r), r.form) }
            .let { j -> runCatching { pairing(j, r.form["twoWay"] == "on", r.form["twoWay"] == "on" && r.form["twoWayRemovals"] == "on") }.getOrElse { return redirect(r.ex, "$back&err=${q(it.message ?: "Error")}") } }
        val warning = conflictWarning(job)
        env.store.upsertJob(job)
        env.store.job(job.id)?.let { settlePair(null, it) }
        redirect(r.ex, "/syncs/${q(job.id)}?ok=${q("Sync created. Run it now, or let the schedule start it." + (warning?.let { " $it" } ?: ""))}")
    }

    /** A sync that repeats another, or shares its target with one that mirrors removals: said once, saved all the same. */
    internal fun conflictWarning(job: SyncJob): String? = when (val c = JobConflicts.of(env.store.data.jobs, job)) {
        is JobConflicts.Conflict.Duplicate -> env.text("conflict_duplicate", c.other.name)
        is JobConflicts.Conflict.SharedTarget -> env.text("conflict_shared_target", c.others.joinToString(", ") { it.name })
        null -> null
    }

    private fun syncPage(r: Req, job: SyncJob) {
        val running = runner.isRunning(job.id)
        val body = StringBuilder(notice(r))
        body.append(jobCard(job, running))
        body.append(radioPanel(job))
        val id = q(job.id)
        body.append("""<div class="card actions">""")
        if (running) {
            body.append(if (SyncState.isPaused(job.id)) Html.postButton("/syncs/$id/resume", "Resume") else Html.postButton("/syncs/$id/pause", "Pause", "secondary"))
        }
        // What a run would do now, changing nothing (the app's Preview).
        if (job.radio == null && !running) body.append(Html.postButton("/syncs/$id/preview", "Preview", "secondary"))
        body.append(Html.postButton("/syncs/$id/toggle", if (job.enabled) "Turn off" else "Turn on", "secondary"))
        body.append(Html.postButton("/syncs/$id/delete", "Delete", "danger", confirm = if (halves(job).size > 1) "Delete this two-way sync and its other half? The playlists stay as they are." else "Delete this sync? The playlists stay as they are."))
        body.append("</div>")
        // Its place in the list, as a number: quicker than the arrows with many syncs.
        val all = Labels.favoritesFirst(env.store.data.jobs)
        if (all.size > 2) {
            val at = all.indexOfFirst { it.id == job.id } + 1
            body.append("""<form method="post" action="/syncs/$id/move" class="card row"><label for="pos">Position in the list (now $at of ${all.size})</label><input type="number" id="pos" name="to" min="1" max="${all.size}" value="$at" style="max-width:7em"> <button class="secondary">Move</button></form>""")
        }
        val labels = env.store.data.settings.labels
        val schedules = Schedule.values().joinToString("") { """<option value="${it.name}"${if (it == job.schedule) " selected" else ""}>${h(scheduleName(it))}</option>""" }
        body.append(
            """<form method="post" action="/syncs/$id/schedule" class="card"><label>Name</label><input type="text" name="name" value="${h(job.name)}">${if (job.radio != null) """<input type="hidden" name="schedule" value="MANUAL">""" else """${savedScheduleField(job)}${timingFields(job)}
${changesFields(job)}${ratingsField(job, Providers.byId(job.source.provider), Providers.byId(job.target.provider))}${pairFields(job)}${matchingFields(job)}"""}
<label>Colour</label><div class="swatches"><label title="None"><input type="radio" name="color" value=""${if (job.color == null) " checked" else ""} aria-label="None"><span class="dot none"></span></label>${Html.JOB_COLORS.entries.joinToString("") { (k, v) -> val n = h(labels.firstOrNull { it.id == k }?.name?.takeIf { it.isNotEmpty() } ?: k); """<label title="$n"><input type="radio" name="color" value="$k"${if (job.label == k) " checked" else ""} aria-label="$n"><span class="dot" style="background:${v.first}"></span></label>""" }}${labels.filter { !Labels.isBase(it.id) }.joinToString("") { l -> """<label title="${h(l.name)}"><input type="radio" name="color" value="label:${h(l.id)}"${if (job.label == l.id) " checked" else ""} aria-label="${h(l.name)}"><span class="dot" style="background:${h(l.color)}"></span></label>""" }}<label title="Your own colour"><input type="radio" name="color" value="custom"${if (job.label == null && Html.customColor(job.color) != null) " checked" else ""} aria-label="Your own colour"><input type="color" name="customColor" value="${h((Html.customColor(job.color) ?: "#0B84E8").lowercase())}" aria-label="Pick your own colour" onchange="this.previousElementSibling.checked=true"></label></div>
<input type="hidden" name="groups" value="1">
<label for="labelName">Label name</label><input type="text" id="labelName" name="labelName" maxlength="${Labels.MAX_NAME}" value="${h(Labels.name(job, labels))}"><p class="muted">Optional. Every sync with this colour shares the name: you can then search and filter by it. Your own colour with a name is kept among the ready colours.</p>
<label for="tags">Tags</label><input type="text" id="tags" name="tags" value="${h(job.tags.entries.joinToString(", ") { (k, v) -> if (v.isEmpty()) k else "$k=$v" })}" placeholder="genre=metal, mood=gym, kids"><p class="muted">Separated by commas; the value after = is optional.${usedTags(job)}</p>
<label><input type="checkbox" name="favorite"${if (job.favorite) " checked" else ""}> Favourite (shown first)</label>
<p><button class="secondary">Save</button></p></form>""",
        )
        val reports = env.store.data.reports.filter { it.jobId == job.id }.take(10)
        if (reports.isNotEmpty()) body.append("<h2>Last runs</h2>")
        for (rep in reports) {
            body.append("""<div class="card"><div class="row"><b>${Html.date(rep.startedEpoch)}</b><span class="muted">${rep.durationMs / 1000} s · source ${rep.sourceCount} · destination ${rep.targetCount}</span></div>""")
            body.append(if (rep.error != null) """<p class="${if (rep.netError != null) "net" else "err"}">${h(rep.error)}</p>""" else """<p class="ok">+${rep.added} added · −${rep.removed} removed${if (rep.ratingsSet > 0) " · ★ ${rep.ratingsSet} ${if (rep.ratingsSet == 1) "rating" else "ratings"} set" else ""}</p>""")
            rep.notes.forEach { body.append("""<p class="muted">${h(it)}</p>""") }
            if (rep.hasReview()) {
                val what = listOfNotNull(
                    rep.unmatchedTracks.size.takeIf { it > 0 }?.let { "$it not found" },
                    rep.reviewTracks.size.takeIf { it > 0 }?.let { "$it to check" },
                    rep.removedTracks.size.takeIf { it > 0 }?.let { "$it removed" },
                ).joinToString(", ")
                body.append("""<p><a class="button" href="/syncs/${q(job.id)}/review/${q(rep.id)}">Review ($what)</a></p>""")
            }
            if (rep.unmatched.isNotEmpty()) {
                body.append("""<details><summary>${rep.unmatched.size} not found</summary><ul>""")
                rep.unmatchedTracks.forEach { t -> body.append("<li>${h(t.artistLine)} — ${h(t.title)}</li>") }
                // After the tracks not found, the ones the destination refused (with its error).
                rep.unmatched.drop(rep.unmatchedTracks.size).forEach { body.append("<li>${h(it)}</li>") }
                body.append("</ul></details>")
            }
            body.append("</div>")
        }
        send(r.ex, 200, page(job.name, body.toString(), refresh = if (running) 5 else null))
    }

    // ------------------------------------------------------------------ log

    private fun log(r: Req) {
        val lines = Log.recent().takeLast(500).reversed()
        send(r.ex, 200, page("Log", """<div class="card row"><div><b>Something wrong?</b><br><span class="muted">Opens a report on GitHub with the version and the last lines of this log filled in. Read it before you send it: remove anything you would rather not share.</span></div><a class="button" href="${h(issueUrl())}" target="_blank" rel="noopener">Report an issue on GitHub</a></div>
<p class="muted">Newest first. The full log is <code>songport.log</code> in the data folder${if (edition == Html.Edition.SERVER) ", and <code>docker logs</code> shows it too" else ""}.</p><pre>${h(lines.joinToString("\n"))}</pre>"""))
    }

    /** A new GitHub issue with the version, the system and the log's last lines, short enough for a link. */
    internal fun issueUrl(): String {
        val head = "**${edition.product} $version**, ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, Java ${System.getProperty("java.version")}\n\n" +
            "What happened, and what you expected:\n\n\n<details><summary>Log (last lines)</summary>\n\n```\n"
        val tail = "\n```\n</details>\n"
        val lines = ArrayList<String>()
        var size = head.length + tail.length
        // Newest last, and no more than fits a link: GitHub refuses addresses past about 8 000 characters.
        for (line in Log.recent().asReversed()) {
            val cost = q(line).length + 3
            if (size + cost > 5_500 || lines.size >= 80) break
            lines.add(0, line); size += cost
        }
        val title = "${edition.product} ${version.substringBefore(' ')}: "
        return "https://github.com/xlollx/Trackhop/issues/new?title=${q(title)}&labels=${q("server")}&body=${q(head + lines.joinToString("\n") + tail)}"
    }
}
