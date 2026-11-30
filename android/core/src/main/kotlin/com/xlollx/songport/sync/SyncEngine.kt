package com.xlollx.songport.sync

import com.xlollx.songport.Features
import com.xlollx.songport.providers.*
import com.xlollx.songport.data.FileStore
import com.xlollx.songport.data.LastWrites
import com.xlollx.songport.net.NetError
import com.xlollx.songport.platform.Env
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import com.xlollx.songport.model.MatchPolicy
import com.xlollx.songport.model.MatchReview
import com.xlollx.songport.model.Playlist
import com.xlollx.songport.model.Progress
import com.xlollx.songport.model.ProviderException
import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.model.SyncPlan
import com.xlollx.songport.model.SyncReport
import com.xlollx.songport.model.TargetSearch
import com.xlollx.songport.model.TwoWayPlan
import com.xlollx.songport.model.Track
import com.xlollx.songport.providers.LocalFilesProvider
import com.xlollx.songport.providers.MusicProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import com.xlollx.songport.providers.Providers
import java.util.UUID

/**
 * Esegue una sincronizzazione origine -> destinazione in due tempi:
 *
 *  **plan()** legge origine e destinazione, riconosce i brani gia' presenti (cache abbinamenti,
 *  ISRC, titolo+artista+durata), cerca i mancanti e decide cosa aggiungere e cosa togliere.
 *  Non scrive nulla: e' quello che mostra l'anteprima.
 *
 *  **apply()** esegue il piano: aggiunte a blocchi, rimozioni, cache, report.
 *
 * Ogni abbinamento riuscito finisce nella cache, cosi' le sync successive non ripetono le ricerche.
 * I brani che l'utente ha messo fra gli "ignorati" del job non vengono ne' cercati ne' segnalati.
 */
/**
 * Attese visibili quando il servizio limita le richieste: brevi e crescenti. Il contatore si azzera
 * dopo un tratto di ricerche riuscite, cosi' una playlist lunga con limiti intermittenti arriva in
 * fondo; solo una serie di rifiuti senza progressi fa fermare con quanto trovato.
 */
private val WAIT_SECONDS = intArrayOf(10, 20, 40, 60, 120)
/** Quante attese dichiarate dal servizio (blocco dell'indirizzo) si accettano prima di fermarsi con quanto fatto. */
private const val MAX_BLOCK_WAITS = 8
/** Longer than this, a declared pause stops the sync with its end time instead of waiting it out. */
private const val LONG_PAUSE_SECONDS = 1800
/** How long to suggest waiting after a long block with no declared end (Apple web: about an hour). */
private const val LONG_BLOCK_SECONDS = 3600L
/** The longest gap between two searches after a service refused them: long enough to get an answer. */
private const val MAX_SEARCH_SPACING_MS = 10_000L
/** Additions from which a slow, one-at-a-time target (see MusicProvider.addSpacingMs) is worth a note. */
private const val SLOW_ADD_NOTE_FROM = 60
/** How many added tracks a report keeps for its list: enough to read, small enough for a stored report. */
private const val MAX_LISTED = 500
/** How many of a sync's last runs count as "already asked" for an old match that now reads as live: a failed run in between does not make it news again. */
private const val RECENT_RUNS = 3
private const val RESET_AFTER_CHUNKS = 15
/** Punteggio fittizio di un "non trovato" preso dalla cache dei fallimenti, mai mostrato. */
private const val MISS_SCORE = -1.0
/** Searches with a MusicBrainz id in hand and no tagged file among the candidates, after which a server's library counts as untagged. */
private const val MBID_PROBE = 20
/**
 * Attese crescenti quando la rete non risponde. Una sync programmata parte spesso mentre il telefono
 * si sta svegliando: WorkManager la lancia appena il sistema dichiara la rete "connessa", ma il DNS
 * puo' arrivare qualche decina di secondi dopo. Quindici secondi di tentativi non bastavano.
 */
internal var NETWORK_RETRY_SECONDS = intArrayOf(5, 15, 30, 60, 120)

/** Tries of a call whose host does not resolve before the run ends as offline (see [NETWORK_RETRY_SECONDS]). */
internal const val DNS_ATTEMPTS = 2

/** Errori di trasporto che passano da soli: risoluzione del nome, connessione rifiutata o caduta, timeout. */
fun isTransientNetwork(msg: String?): Boolean {
    val m = msg ?: return false
    return m.contains("Unable to resolve host", true) || m.contains("unreachable", true) || m.contains("Failed to connect", true) ||
        m.contains("timeout", true) || m.contains("timed out", true) || m.contains("connection abort", true) || m.contains("reset by peer", true) ||
        // A TLS handshake cut short ("connection closed") or a reply cut off: the line dropped, as above.
        m.contains("connection closed", true) || m.contains("unexpected end of stream", true)
}

/** Below the match threshold but close enough to be worth proposing in the review. */
private const val HINT_THRESHOLD = 0.45
/** A scheduled run skips an unchanged source for a day at most: then it reads it whole once (see SyncEngine.skippable). */
private const val FULL_RUN_MS = 24L * 3_600_000
/** A run stopped by the target's size check ([SyncReport.targetShrunkFrom]): [expected] is what the last run left. */
class TargetShrunkException(message: String, val expected: Int, val emptied: Boolean = false) : Exception(message)

/** From this many tracks on the target, a listing under half of what the last run left is held suspect. */
private const val SHRINK_MIN = 20
/** Older than this when the additions start, the target's listing is checked again first (see apply). */
internal var rereadAfterMs = 120_000L
/** The pause before reading a suspect target again. */
internal var shrinkRereadMs = 3_000L

/**
 * Whether a source that counts [declared] tracks and listed [listed] answered short. Services count
 * entries the connector never lists (YouTube's private and deleted videos, Spotify's local files):
 * a gap of a couple of tracks, or 2%, is a normal playlist, not a page left out.
 */
internal fun answeredShort(declared: Int, listed: Int): Boolean = declared - listed > maxOf(2, declared / 50)
/** Above this many tracks the order step is skipped: too many single moves for one run. */
private const val MAX_REORDER = 1500
/** Hosts of the short links music apps put in their share text. */
private val SHORT_LINK_HOSTS = setOf("amzn.to", "amzn.eu", "a.co", "spotify.link", "spoti.fi", "apple.co", "deezer.page.link", "link.deezer.com", "tidal.link")

class SyncEngine(
    private val env: Env,
    /** User-facing texts by their strings.xml name; replaced in tests, which check the names. */
    private val texts: (String, Array<out Any>) -> String = { name, args -> env.text(name, *args) },
) {
    private val store = env.store
    private fun str(name: String, vararg args: Any): String = texts(name, args)

    /** Best candidate under the threshold per source track searched in this run: the review's proposals. */
    private val hints = java.util.concurrent.ConcurrentHashMap<String, Track>()
    /** Source ids whose searches on the target returned nothing at all: not there, nothing to review. */
    private val absent: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Personal servers whose search results carried a MusicBrainz tag, and per server the searches that showed none: see [withMbids]. */
    private val mbidTagged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val mbidBlind = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** The tracks the last [run] put on the "Missing on my server" list for the first time (see [Wanted]): the server's webhook tells them. */
    @Volatile var wantedAdded: List<Wanted.Want> = emptyList()
        private set

    suspend fun run(job: SyncJob, unattended: Boolean = false, onProgress: (Progress) -> Unit = {}): SyncReport {
        val started = System.currentTimeMillis()
        val reportId = UUID.randomUUID().toString()
        // The source's version before anything is read: a change during the run is seen next time.
        val (src0, dst0) = runCatching { providers(job) }.getOrNull() ?: (null to null)
        val sourceVersion = job.source.playlistId?.let { id -> src0?.let { runCatching { it.playlistVersion(env, id) }.getOrNull() } }
        if (unattended && sourceVersion != null && sourceVersion == job.sourceVersion && skippable(job, started)) {
            // A target without a version: an add-only sync one way has nothing to do while its source is as it was.
            val targetVersion = if (job.targetVersion == null) null else job.target.playlistId?.let { id -> dst0?.let { runCatching { it.playlistVersion(env, id) }.getOrNull() } }
            if (if (job.targetVersion != null) targetVersion == job.targetVersion else addsOnly(job)) {
                env.log("engine", "${job.name}: unchanged ${if (job.targetVersion != null) "on both sides" else "source"}, skipped")
                val report = SyncReport(reportId, job.id, job.name, started, System.currentTimeMillis() - started, notes = listOf(str("note_unchanged")))
                store.addReport(report)
                return report
            }
        }
        // A two-way pair that follows removals runs one half at a time: both read the pair's common
        // state, and a half that planned on a listing the other was changing could add back what the
        // other had just removed.
        val partner = job.linkedJobId?.let { store.job(it) }
        if (partner != null && !(job.twoWayRemovals && partner.twoWayRemovals)) store.dropPairState(job)
        val pairLock = if (partner != null && job.twoWayRemovals) pairLocks.getOrPut(FileStore.pairKey(job.id, partner.id)) { kotlinx.coroutines.sync.Mutex() } else null
        if (pairLock?.isLocked == true) env.log("engine", "${job.name}: waiting for the other half of its two-way pair")
        return if (pairLock != null) pairLock.withLock { runLocked(job, partner, unattended, onProgress, started, reportId, sourceVersion, dst0) }
        else runLocked(job, partner, unattended, onProgress, started, reportId, sourceVersion, dst0)
    }

    /**
     * A scheduled run may skip an unchanged source: the last whole run was under this matching and
     * these rules (a new one searches the songs not found again) and less than [FULL_RUN_MS] ago (the songs not found
     * whose month is over are searched again, a deleted target is noticed).
     */
    private fun skippable(job: SyncJob, now: Long): Boolean =
        job.versionsKey == runKey(job) && now - job.fullRunEpoch in 0 until FULL_RUN_MS

    /** The matching's revision and what of [job] changes a run's outcome: another one, and an unchanged source is read anyway. */
    internal fun runKey(job: SyncJob): Int = listOf(
        Matcher.REVISION, job.policy, job.source.provider, job.source.playlistId, job.target.provider, job.target.playlistId,
        job.mirrorRemovals, job.archive, job.followsChanges, job.copyRatings, job.keepOrder, job.ignoredSourceIds.toSet(), job.linkedJobId,
    ).hashCode().let { if (it == 0) 1 else it }

    /**
     * Only adds, one way: no removals, not a half of a two-way pair, not a radio, and its last run
     * went through whole. Unchanged, its source has nothing to add, whatever the target holds now.
     */
    private fun addsOnly(job: SyncJob): Boolean {
        if (job.mirrorRemovals && !job.archive) return false
        if (job.linkedJobId != null || job.radio != null || job.copyRatings || job.keepOrder) return false
        val last = job.lastReportId?.let { store.report(it) } ?: return false
        return last.error == null && !last.partial
    }

    /** A run that did not write because another device ([holder]) was writing there: a note, no error; the next run tries again. */
    private fun skippedFor(job: SyncJob, holder: String, started: Long, reportId: String): SyncReport {
        env.log("engine", "${job.name}: running on $holder, skipped")
        return SyncReport(reportId, job.id, job.name, started, System.currentTimeMillis() - started, notes = listOf(str("note_running_elsewhere", holder)))
            .also { store.addReport(it) }
    }

    private suspend fun runLocked(
        job: SyncJob, partner: SyncJob?, unattended: Boolean, onProgress: (Progress) -> Unit,
        started: Long, reportId: String, sourceVersion: String?, dst0: MusicProvider?,
    ): SyncReport {
        // Two syncs writing to the same playlist run one after the other: at once they could both add
        // what is missing, twice. The second waits for the first. A half of a two-way pair holds the
        // other half's target too, which it reads. Another device writing there (a reservation on this
        // server, or on the server this app coordinates with): this run is skipped, without an error.
        val keys = TargetLocks.keys(job, partner)
        if (TargetLocks.busyHere(keys)) env.log("engine", "${job.name}: waiting for another sync writing to the same playlist")
        TargetLocks.lockRun(keys)?.let { return skippedFor(job, it.holder, started, reportId) }
        val report = try {
            val coordinator = env.targetCoordinator
            if (coordinator == null) runChecked(job, unattended, onProgress, started, reportId)
            else coordinator.holding(keys) { runChecked(job, unattended, onProgress, started, reportId) }
        } catch (e: TargetBusyException) {
            return skippedFor(job, e.holder, started, reportId)
        } finally {
            TargetLocks.unlockRun(keys)
        }
        store.addReport(report)
        // A run towards the user's own server: its not found join the shopping list, dated today when new.
        if (report.ok && Wanted.isServer(job.target.provider)) wantedAdded = runCatching { Wanted.refresh(store) { MusicBrainz.known(env, it) } }.getOrDefault(emptyList())
        if (report.error == null && dst0 != null) {
            // The target's version after our own writes: the next scheduled run compares against it.
            val latest = store.job(job.id) ?: job
            val targetVersion = latest.target.playlistId?.let { id -> runCatching { dst0.playlistVersion(env, id) }.getOrNull() }
            // What the review checks the entries this run read against: anything written since, by anyone, changes it.
            latest.target.playlistId?.let { TargetEntries.setVersion(entriesKey(dst0, it), targetVersion) }
            // A run that read the source whole: what the next scheduled ones compare against.
            val whole = report.ok && !report.partial
            if (sourceVersion != latest.sourceVersion || targetVersion != latest.targetVersion || (whole && sourceVersion != null))
                store.upsertJob(latest.copy(
                    sourceVersion = sourceVersion, targetVersion = targetVersion,
                    // Only the settings this run went by (with the target it made, when it had none): changed
                    // meanwhile (the matching rules, another target), nothing is certified and the next run goes whole.
                    versionsKey = if (whole) runKey(latest).takeIf { it == runKey(if (job.target.playlistId != null) job else job.copy(target = job.target.copy(playlistId = latest.target.playlistId))) } ?: 0 else latest.versionsKey,
                    fullRunEpoch = if (whole) report.startedEpoch else latest.fullRunEpoch,
                ))
        }
        return report
    }

    /** The run itself, with its failure as the report's error. */
    private suspend fun runChecked(job: SyncJob, unattended: Boolean, onProgress: (Progress) -> Unit, started: Long, reportId: String): SyncReport =
        try {
            // A playlist Spotify makes (daylist, Discover Weekly…) is only ever read: a sync writing to
            // it (one made before the editor knew, or the way back of a two-way) stops here, clearly.
            if (job.target.provider in SPOTIFY_IDS && com.xlollx.songport.providers.SpotifyMade.isSpotifyMade(job.target.playlistId)) {
                throw ProviderException(str("error_read_only", job.target.playlistName.ifBlank { job.target.playlistId.orEmpty() }))
            }
            val plan = plan(job, onProgress, unattended = unattended)
            env.log("engine", "${job.name}: plan ready in ${(System.currentTimeMillis() - started) / 1000}s: source ${plan.sourceCount}, " +
                "not found ${plan.unmatched.size}, to review ${plan.uncertain.size}, removals held back ${plan.heldBackRemovals}" +
                if (plan.searchInterrupted) ", search interrupted" else "")
            // La ricerca e' finita: i brani non trovati e gli abbinamenti incerti si possono gia'
            // sistemare mentre l'aggiunta procede. Un report provvisorio li rende raggiungibili.
            if (plan.unmatched.isNotEmpty() || plan.uncertain.isNotEmpty()) {
                store.addReport(
                    SyncReport(
                        reportId, job.id, job.name, started, System.currentTimeMillis() - started,
                        sourceCount = plan.sourceCount, unmatched = plan.unmatched.map { it.toString() }, unmatchedTracks = plan.unmatched,
                        ignored = plan.ignored, reviewTracks = plan.uncertain, notes = plan.notes, partial = true,
                        heldBack = plan.heldBackRemovals, searchInterrupted = plan.searchInterrupted,
                        suggestions = suggestionsFor(plan.unmatched), absent = plan.unmatched.filter { it.id in absent }.map { it.id },
                    ),
                )
            }
            apply(job, plan, started, reportId, onProgress)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Il sistema ha fermato il worker (cambio di rete, limiti): non e' un esito della sync e
            // WorkManager la fara' ripartire; gli abbinamenti fatti finora sono gia' in cache.
            throw e
        } catch (e: Exception) {
            env.log("engine", "${job.name}: ${describe(e)}")
            // The connection, not the service: said in plain words (the technical line is in the log
            // just above), and marked so the run is tried again once the connection is back.
            val net = NetError.kind(e)
            // A personal server at neither of its addresses: said with its name, and what to check.
            val bothDown = NetError.bothDown(e)?.let { str("server_both_down", it.server) }
            SyncReport(reportId, job.id, job.name, started, System.currentTimeMillis() - started,
                error = bothDown ?: netText(net) ?: e.message ?: e.javaClass.simpleName, targetShrunkFrom = (e as? TargetShrunkException)?.expected ?: 0,
                targetEmptied = (e as? TargetShrunkException)?.emptied == true,
                netError = net.takeIf { it != NetError.Kind.NONE }?.name)
        }

    /** What a run stopped by [kind] says; null when it is not the connection. */
    private fun netText(kind: NetError.Kind): String? = when (kind) {
        NetError.Kind.NONE -> null
        NetError.Kind.OFFLINE -> str(if (env.onServer) "report_stopped_offline_server" else "report_stopped_offline")
        else -> NetError.textName(kind, env.onServer)?.let { str(it) }
    }

    /**
     * The playlist is still in the user's library. Library slots (liked, albums…) and files always
     * are; a source that is not listed may be someone else's public playlist, so it passes when the
     * service still describes it. A target must be the user's own: listed, or gone. Answers how many
     * tracks the service says the playlist holds, -1 where it does not say.
     */
    private suspend fun checkStillThere(p: MusicProvider, playlistId: String, name: String, isSource: Boolean): Int {
        if (MusicProvider.isLibrary(playlistId) || !p.requiresAuth) return -1
        val lists = runCatching { p.playlists(env) }.getOrNull() ?: return -1
        lists.firstOrNull { it.id == playlistId }?.let { return it.trackCount }
        if (isSource && runCatching { p.playlistInfo(env, playlistId) }.isSuccess) return -1
        throw ProviderException(str(if (isSource) "error_source_gone" else "error_target_gone", name.ifBlank { playlistId }, p.label(env)))
    }

    /** [known] (see [checkStillThere]), asked of a service without sign-in (files) that was not asked yet. */
    private suspend fun declaredCount(p: MusicProvider, playlistId: String, known: Int): Int =
        if (known >= 0 || p.requiresAuth || MusicProvider.isLibrary(playlistId)) known
        else runCatching { p.playlists(env).firstOrNull { it.id == playlistId }?.trackCount }.getOrNull() ?: -1

    /**
     * An error for the log. A [ProviderException] is said by its message alone: its class name is
     * not ours to show, and in a release build R8 shortens it to a letter ("Liked songs: c: …").
     */
    /**
     * An error as the log says it. Our own exceptions carry a message written for people; a class
     * name helps only for the platform's own (IOException, SocketTimeoutException…), as a release
     * build shrinks the app's class names to letters ("h: Stopped by you").
     */
    private fun describe(e: Exception): String {
        val msg = e.message
        val platform = e.javaClass.name.let { it.startsWith("java.") || it.startsWith("javax.") || it.startsWith("kotlin.") || it.startsWith("android.") }
        return when {
            e is ProviderException -> msg ?: "error"
            platform -> "${e.javaClass.simpleName}: $msg"
            else -> msg ?: "error"
        }
    }

    /** A track as the log names it: artist and title, never an id alone (an untitled entry says so). */
    private fun named(tracks: Collection<Track>, max: Int = 20): String =
        tracks.take(max).joinToString("; ") { it.toString().ifBlank { "an entry listed without a title" } } + if (tracks.size > max) "; …" else ""

    private fun tracksWord(n: Int) = if (n == 1) "track" else "tracks"

    /** Below this many removals a scheduled run proceeds whatever the share of the target they are. */
    private val REMOVAL_CAP_MIN = 10

    /**
     * Source and target are the same connector (the same account): a source track's id is valid on
     * the target as it is, so it is neither searched nor matched by name. Files are left out: a file
     * playlist's ids are its own lines, not a catalogue's.
     */
    private fun sameAccount(job: SyncJob, src: MusicProvider, dst: MusicProvider): Boolean =
        (src.id == dst.id || sameCatalogue(src, dst)) && dst.serviceId != LocalFilesProvider.serviceId &&
            // Liked songs into saved albums asks for albums, not the same ids.
            MusicProvider.libraryKind(job.source.playlistId) == MusicProvider.libraryKind(job.target.playlistId)

    /**
     * Two accounts of one service whose ids are the service's own, the same for every account (a
     * Spotify track id, a YouTube video id): from one account to the other a track is its own match,
     * as on one account. Not a server of one's own (two Jellyfin servers number their tracks each
     * their own way), nor Apple Music, whose library ids belong to the account.
     */
    private fun sameCatalogue(src: MusicProvider, dst: MusicProvider): Boolean =
        src.serviceId == dst.serviceId && src.serviceId in GLOBAL_IDS

    private val GLOBAL_IDS = setOf("spotify", "spotify_bridge", "ytm", "youtube", "deezer", "deezer_bridge", "tidal", "qobuz_web")

    private fun providers(job: SyncJob): Pair<MusicProvider, MusicProvider> {
        val src = Providers.byId(job.source.provider) ?: throw ProviderException("Unknown service: ${job.source.provider}")
        val dst = Providers.byId(job.target.provider) ?: throw ProviderException("Unknown service: ${job.target.provider}")
        return src to dst
    }

    /** Calcola cosa farebbe la sync senza modificare nulla (a parte creare la destinazione se manca). */
    /**
     * [interactive]: the plan is for the preview, where the user sees every removal before applying it.
     * Any other run (scheduled or started with a tap) holds back removals that would take a large
     * part of the target: a source the service listed only partly looks exactly like a source that
     * lost most of its tracks, and only a person can tell the two apart. The person says so in the
     * preview ([FileStore.confirmRemovals]): the next run started by hand then removes them, provided
     * it removes nothing the user did not see. A scheduled run ([unattended]) never does.
     */
    /**
     * A source that renames itself (a Spotify daylist gets a new title every few hours, issue #32):
     * the target takes the new name when it still carries the source's old one, i.e. the user has
     * not given it a name of their own; so does the sync, when it is named after the source. A
     * target renamed by the user keeps its name. A new cover is copied too, where the target takes
     * covers ([MusicProvider.canSetCover]); a sync made before covers were followed only notes the current one, so a
     * cover the user chose is not replaced until the source changes its own. Never fails the run.
     */
    private val SYSTEMIC_ADD_FAILURES = 5
    /** Refusals in a row, one by one, once some tracks went in, that stop adding until the next run. */
    private val SYSTEMIC_REFUSALS_AFTER_ADDS = 20
    private val SELF_NAMING_WINDOW_MS = 3L * 24 * 3600 * 1000

    private suspend fun followSource(job: SyncJob, src: MusicProvider, srcId: String, dst: MusicProvider, targetId: String) {
        if (MusicProvider.isLibrary(srcId) || MusicProvider.isLibrary(targetId)) return
        val info = runCatching { src.playlistInfo(env, srcId) }.getOrNull() ?: return
        val latest = store.job(job.id) ?: job
        var updated = latest
        val old = latest.source.playlistName.trim()
        val now = info.name.trim().takeIf { it.isNotEmpty() && it != srcId }
        if (old.isNotEmpty() && now != null && now != old) {
            val at = System.currentTimeMillis()
            // Renamed again within days: a playlist that names itself, whose titles would rename the
            // sync several times a day. The sync keeps the name it has; the target still follows.
            val selfNaming = latest.sourceRenamedAt?.let { at - it < SELF_NAMING_WINDOW_MS } == true
            val takesName = latest.name.trim() == old && !selfNaming
            updated = updated.copy(source = updated.source.copy(playlistName = now), sourceRenamedAt = at)
            if (takesName) updated = updated.copy(name = now)
            env.log("engine", "${job.name}: the source playlist is now called \"$now\"" +
                when { takesName -> ", the sync takes its name"; selfNaming -> ", it renames itself often: the sync keeps its name"; else -> "" })
            var followed = false
            if (dst.canRenamePlaylists) {
                val current = runCatching { dst.playlistInfo(env, targetId).name.trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() && it != targetId } ?: latest.target.playlistName.trim()
                if (current == old) {
                    runCatching { dst.renamePlaylist(env, targetId, now) }
                        .onSuccess { followed = true; updated = updated.copy(target = updated.target.copy(playlistName = now)); env.log("engine", "${job.name}: the source is now \"$now\", the target follows") }
                        .onFailure { env.log("engine", "${job.name}: target not renamed: ${it.message?.take(120)}") }
                }
            }
            renamedForPartner(latest, targetId, old, now, followed, if (takesName) now else null)
        }
        val cover = info.imageUrl?.takeIf { it.isNotBlank() }
        if (cover != null && cover != latest.sourceCover) {
            if (latest.sourceCover == null || !com.xlollx.songport.Features.coversOn(dst)) updated = updated.copy(sourceCover = cover)
            else runCatching { Covers.fetchJpeg(env, cover)?.let { dst.setPlaylistCover(env, targetId, it) } ?: error("no image") }
                .onSuccess { updated = updated.copy(sourceCover = cover); env.log("engine", "${job.name}: new cover copied") }
                .onFailure { env.log("engine", "${job.name}: cover not copied: ${it.message?.take(120)}") }
        }
        if (updated != latest) store.upsertJob(updated)
    }

    /**
     * The other half of a two-way pair, after [job]'s source was renamed from [old] to [now]: that half
     * writes to this source and reads this target ([followed]: renamed to [now] too). Its stored names
     * are brought up to date at once, so its next run sees nothing renamed: it neither renames anything
     * back nor counts the change as its source renaming itself. Its name follows where it carried the
     * old one; the twin named after this sync ("Name ↔") follows [syncName], this sync's new name.
     * Only the half that is this sync's exact reverse; nothing else is touched.
     */
    private fun renamedForPartner(job: SyncJob, targetId: String, old: String, now: String, followed: Boolean, syncName: String?) {
        val p = job.linkedJobId?.let { store.job(it) } ?: return
        if (p.source.provider != job.target.provider || p.source.playlistId != targetId ||
            p.target.provider != job.source.provider || p.target.playlistId != job.source.playlistId) return
        var q = p.copy(target = p.target.copy(playlistName = now))
        if (followed && p.source.playlistName.trim() == old) q = q.copy(source = q.source.copy(playlistName = now))
        when {
            followed && p.name.trim() == old -> q = q.copy(name = now)
            syncName != null && p.twin && p.name == "${job.name} ↔" -> q = q.copy(name = "$syncName ↔")
        }
        if (q != p) store.upsertJob(q)
    }

    /** [onWait]: the sync whose read this one waits behind, on a connector that reads one playlist at a time; null once it is this one's turn. */
    suspend fun plan(
        job: SyncJob, onProgress: (Progress) -> Unit = {}, createTarget: Boolean = true, unattended: Boolean = false, interactive: Boolean = false,
        onWait: (ServiceReads.Reader?) -> Unit = {},
    ): SyncPlan {
        val (src, dst) = providers(job)
        val srcPlaylistId = job.source.playlistId ?: throw ProviderException("No source playlist selected")
        val strictYandexMirror = src.serviceId == YandexMusicProvider.SERVICE && job.mirrorRemovals && !job.archive
        // L'origine puo' essere una playlist pubblica leggibile senza login (catalogo Apple Music).
        if (!src.canRead(env, srcPlaylistId)) throw ProviderException(str("error_not_connected", src.displayName))
        if (!dst.isConnected(env)) throw ProviderException(str("error_not_connected", dst.displayName))

        // Source and target on the same account are fine (Discover Weekly kept in a playlist of the same
        // Spotify), as long as they are two playlists: one playlist synced onto itself has nothing to do.
        if (src.id == dst.id && job.target.playlistId == srcPlaylistId) throw ProviderException(str("error_same_playlist"))
        val notes = ArrayList<String>()

        onProgress(Progress(Progress.Step.FETCH_SOURCE))
        // A playlist deleted on the service (or unfollowed on Spotify, whose API keeps answering for
        // it) must stop the sync with its name, not feed a ghost. One list call per side, per run.
        val srcDeclared = checkStillThere(src, srcPlaylistId, job.source.playlistName, isSource = true)
        val dstDeclared = job.target.playlistId?.let { checkStillThere(dst, it, job.target.playlistName, isSource = false) } ?: -1
        var allSource = listing(job, src, interactive, onWait) { patient(onProgress, src) { src.tracks(env, srcPlaylistId) } }
        // A sync that removes (mirror): a source that answers well with fewer tracks than the service
        // itself counts for the playlist (a page it did not send) would have every track it left out
        // taken off the target. Read once more; still short, the removals of this run do not happen
        // (see where they are planned). Beside the other nets (an empty source, a quarter of the
        // target, the target's own size), not in their place.
        var sourceShortOf = 0
        if (job.mirrorRemovals && !job.archive) {
            val declared = declaredCount(src, srcPlaylistId, srcDeclared)
            if (answeredShort(declared, allSource.size)) {
                env.log("engine", "${job.name}: ${src.displayName} gave ${allSource.size} of the $declared tracks it counts: reading it again")
                kotlinx.coroutines.delay(shrinkRereadMs)
                val again = listing(job, src, interactive, onWait) { patient(onProgress, src) { src.tracks(env, srcPlaylistId) } }
                // The count may have changed meanwhile (a track taken out by the person): asked again too.
                val declaredNow = runCatching { src.playlists(env).firstOrNull { it.id == srcPlaylistId }?.trackCount }.getOrNull()?.takeIf { it >= 0 } ?: declared
                if (again.size >= allSource.size || again.size >= declaredNow) allSource = again
                if (answeredShort(declaredNow, allSource.size)) sourceShortOf = declaredNow
            }
        }
        // Ignored in this sync, or declared absent from this destination service by any sync.
        val ignoredIds = job.ignoredSourceIds.toHashSet()
        // Verso "album salvati" o "artisti seguiti" (anche da un file) si cercano album o artisti, non brani.
        val kind = MusicProvider.libraryKind(job.target.playlistId)
        // Matches, misses and ignored rows are kept per target kind: a song for a playlist, an album for the saved albums.
        val dstKey = side(dst.id, job)
        val srcTracks = allSource.filter { it.id !in ignoredIds && !store.isIgnored(src.id, it.id, dstKey) }
            .map { if (kind != null && it.kind.isEmpty()) it.copy(kind = kind) else it }
        val ignored = allSource.size - srcTracks.size

        var targetId = job.target.playlistId
        var targetCreated = false
        if (targetId == null) {
            if (!createTarget) {
                // Anteprima senza destinazione: tutto cio' che si abbina verrebbe aggiunto.
                return previewWithoutTarget(job, src, dst, srcTracks, ignored, notes, onProgress)
            }
            onProgress(Progress(Progress.Step.CREATE_TARGET))
            // The source's own name, description and cover travel with the playlist, where the source has them to give.
            val info = if (MusicProvider.isLibrary(srcPlaylistId)) null else runCatching { src.playlistInfo(env, srcPlaylistId) }.getOrNull()
            val srcName = job.source.playlistName.ifBlank { info?.name.orEmpty() }
            // No name given for the new playlist: the shared one's own name, read now (a link pasted
            // without a name resolves here), then whatever the sync is called.
            val name = job.target.playlistName.ifBlank { info?.name?.takeIf { it.isNotBlank() } ?: srcName.ifBlank { job.name } }
            val description = MusicProvider.plainDescription(info?.description)
            val created = createOnce(dst, name, description.ifBlank { MusicProvider.description(str("app_name")) }, onProgress)
            targetId = created.id
            targetCreated = true
            // From the stored job, not the one this run started with: whatever was changed meanwhile
            // (the card's colour, its schedule) stays; only what this step learnt is written.
            val stored = store.job(job.id) ?: job
            store.upsertJob(stored.copy(
                name = stored.name.ifBlank { name },
                source = stored.source.copy(playlistName = srcName),
                target = stored.target.copy(playlistId = created.id, playlistName = created.name),
                sourceCover = info?.imageUrl,
            ))
            // On the disk at once, not at the store's next write: a process closed right now would
            // forget the playlist it has just made, and the next run would make a second one.
            store.flush()
            // Covers on the services added in 1.18 wait for it (Features).
            val covers = com.xlollx.songport.Features.coversOn(dst)
            val cover = info?.imageUrl ?: (if (covers) runCatching { src.playlists(env).firstOrNull { it.id == srcPlaylistId }?.imageUrl }.getOrNull() else null)
            if (covers && cover != null) runCatching { Covers.fetchJpeg(env, cover)?.let { dst.setPlaylistCover(env, created.id, it) } }
                .onFailure { env.log("engine", "cover not set: ${it.message?.take(120)}") }
        }

        if (!targetCreated && createTarget && !interactive) followSource(job, src, srcPlaylistId, dst, targetId)

        if (dst.serviceId == LocalFilesProvider.serviceId) notes += str("note_file_target")

        onProgress(Progress(Progress.Step.FETCH_TARGET))
        // A playlist created a moment ago is empty: skip the fetch (saves quota, and YouTube's Data API
        // may not even know the playlist yet).
        val dstTracks = if (targetCreated) emptyList() else listing(job, dst, interactive, onWait) { readTarget(job, dst, targetId, onProgress, unattended, interactive, notes, dstDeclared) }
        if (!targetCreated) keepEntries(dst, targetId, dstTracks)
        val targetReadAt = if (targetCreated) 0L else System.currentTimeMillis()
        // Not where the server counts the entries it no longer lists (#95): those are repaired, not a page left out.
        val shrunkFrom = if (interactive && !targetCreated && !(dst.losesIds && dstDeclared > dstTracks.size)) shrunkFrom(job, targetId, dstTracks.size) else 0
        val targetEmptied = shrunkFrom > 0 && libraryChanged(dst, dstTracks.size)
        val dstById = dstTracks.associateBy { it.id }
        val index = Matcher.TrackIndex(dstTracks)
        val matchPolicy = job.policy.on(dst)

        // Half of a two-way pair that follows removals (the option is on both halves): the pair's
        // common state tells a track removed on one side from one added on the other.
        // So does a follower of an N-way group that keeps its additions, with no other half: its
        // state is what the group gave it, the only tracks a removal in the group takes from it.
        val pairOn = !targetCreated && !job.archive && job.twoWayRemovals &&
            (job.linkedJobId?.let { store.job(it) }?.twoWayRemovals == true || com.xlollx.songport.shared.Nway.keepsMine(env, job))
        val pair = (if (pairOn) store.pairState(job) else null)?.takeIf { st ->
            // A side that lists tracks, none of them known to the state: the service gave them new
            // ids (a personal server's library scanned again). The state says nothing any more and
            // this run notes a new one, as a first run does.
            val known = st.links.keys + st.links.values
            val renumbered = listOf(allSource, dstTracks).any { side -> side.isNotEmpty() && side.none { it.id in known } }
            if (renumbered && st.links.isNotEmpty()) env.log("engine", "${job.name}: one side lists none of the tracks of the last two-way state: starting from a new one")
            !renumbered || st.links.isEmpty()
        }
        // The state's links as this half reads them: the source's id on the left, the target's on the right.
        val links: List<Pair<String, String>> = when {
            pair == null -> emptyList()
            pair.a == FileStore.sideKey(job.source.provider, srcPlaylistId) -> pair.links.toList()
            else -> pair.links.map { (a, b) -> b to a }
        }
        val linkedFromSrc = links.groupBy({ it.first }, { it.second })
        val linkedFromDst = links.groupBy({ it.second }, { it.first })
        val allSourceIds = allSource.mapTo(HashSet()) { it.id }
        // Added after the state was written, the service says: new there, whatever the state holds.
        fun addedSince(t: Track) = pair != null && pair.at > 0 && t.addedAt > pair.at
        // A listing shorter than the service's own count hides entries (a page not sent, tracks it no
        // longer plays and leaves out): which ones cannot be told, so nothing is removed on this run.
        var listedShort: String? = null
        if (pairOn) {
            val counts = listOf(
                Triple(src, declaredCount(src, srcPlaylistId, srcDeclared), allSource.size),
                Triple(dst, declaredCount(dst, targetId, dstDeclared), dstTracks.size),
            )
            counts.firstOrNull { (_, declared, listed) -> declared > listed }?.let { (p, declared, listed) ->
                listedShort = str("note_two_way_listed_short", p.displayName, listed, declared)
                env.log("engine", "${job.name}: ${p.displayName} lists $listed of the $declared tracks it counts: two-way removals wait for a whole listing")
            }
        }
        val presentLinks = HashMap<String, String>()
        val addingLinks = HashMap<String, String>()
        // In the state and no longer on the target: removed there. Not added again; the other half
        // of the pair takes them off this side.
        val awaitingRemoval = ArrayList<Track>()

        val matchedDstIds = HashSet<String>()
        val newCache = HashMap<String, String>()
        val toSearch = ArrayList<Track>()
        // The same song twice in the source (common in long playlists) is searched once, and is one
        // entry of what was not found: the review lists each song once (issue #24).
        val queued = HashSet<String>()
        // A match the preview is unsure about is not remembered: the run searches it again and puts
        // it in its own review, unless the user settled it in the preview (which remembers it).
        val unsure = HashSet<String>()

        // A track the service said it holds although its listing leaves it out (Amazon Music's
        // DUPLICATE_TRACK): present, so it is not added, and so not counted as added, on every run.
        val listedId: String = targetId
        fun unlistedPresent(trackId: String) = !targetCreated && store.isPresentUnlisted(dst.id, listedId, trackId)
        // What this sync wrote on this target in its last run: an id it added then that the listing
        // still leaves out is on the target but not shown (YouTube's Liked music leaves out a liked
        // video); one it removed then that is listed again is one the service does not let go.
        val last = if (targetCreated) null else store.lastWrites(job.id)?.takeIf { it.targetId == listedId }
        val unlistedAfterAdd = LinkedHashMap<String, Track>()

        val direct = sameAccount(job, src, dst)
        // Matches remembered from before the rules knew a concert ("SING" found as "SING (iTunes
        // Festival '11)"): asked about in the review, where Change swaps it and OK keeps it for good.
        // Nothing leaves the target by itself.
        val liveSuspects = ArrayList<MatchReview>()
        // Matches the engine found under an older matching that the current one still finds good: noted under it.
        val checked = LinkedHashMap<String, String>()
        val uncertain = ArrayList<MatchReview>()
        // #94: the source track that holds each target song. Two different songs of the source never
        // share one (YouTube Music has a song as several videos, and both may find the same one): the
        // better match keeps it, a choice of the user always; the other takes the next best song
        // nobody holds, or goes to the review. The same song twice in the source shares it, as ever.
        val holders = HashMap<String, Track>()
        val contested = ArrayList<Pair<Track, Track>>()
        fun sameSong(a: Track, b: Track) = a.id == b.id || (a.isrcNorm != null && a.isrcNorm == b.isrcNorm) || Wanted.titleKey(a) == Wanted.titleKey(b)
        fun chosen(t: Track) = store.hasDecision(src.id, t.id, dstKey)
        /** What [t] was given so far, taken back: another source track holds its song now. */
        fun release(t: Track) {
            val key = FileStore.cacheKey(src.id, t.id, dstKey)
            newCache.remove(key); unsure.remove(key); checked.remove(key)
            presentLinks.remove(t.id); addingLinks.remove(t.id)
            liveSuspects.removeAll { it.source.id == t.id }; uncertain.removeAll { it.source.id == t.id }
        }
        /** [s] takes the target's [song]; false when another song of the source keeps it ([s] is then [contested]). */
        fun claim(s: Track, song: Track): Boolean {
            val holder = holders[song.id]
            if (holder == null || direct || sameSong(holder, s)) { holders.putIfAbsent(song.id, s); return true }
            val mine = chosen(s); val theirs = chosen(holder)
            if (mine && theirs) return true
            if (!mine && (theirs || Matcher.score(holder, song, matchPolicy) >= Matcher.score(s, song, matchPolicy))) { contested += s to song; return false }
            release(holder)
            contested += holder to song
            holders[song.id] = s
            return true
        }
        // 1) brani gia' presenti nella destinazione
        for (s in srcTracks) {
            val key = FileStore.cacheKey(src.id, s.id, dstKey)
            // A library target's key carries its kind since 2.0. A match under the old key (the bare
            // service) still counts when this target lists that very id: one chosen by hand is not found
            // again by a search, and a mirror would then unsave it. A song id is never in an album listing.
            val cachedId = store.cachedMatch(src.id, s.id, dstKey)
                ?: (if (dstKey != dst.id) store.cachedMatch(src.id, s.id, dst.id)?.takeIf { it in dstById } else null)
            if (cachedId != null && cachedId !in dstById && unlistedPresent(cachedId)) {
                matchedDstIds += cachedId
                newCache[key] = cachedId
                presentLinks[s.id] = cachedId
                continue
            }
            // On the same account a source track is already a target track: its own id, if the target has it.
            val found = cachedId?.let { dstById[it] } ?: (if (direct) dstById[s.id] else null) ?: index.best(s, policy = matchPolicy)
            // The other half of the pair matched these two and the target still lists its one: present.
            val linked = if (found == null) linkedFromSrc[s.id]?.firstOrNull { it in dstById } else null
            if (found != null && !claim(s, found)) continue
            if (found != null) {
                matchedDstIds += found.id
                newCache[key] = found.id
                presentLinks[s.id] = found.id
                if (cachedId == found.id && !store.hasDecision(src.id, s.id, dstKey)) {
                    // Found by an older matching: the current one checks it. One it no longer finds sure is
                    // asked about in the review, never removed by itself; the user's own choices are never asked.
                    val stale = store.autoRevision(key)?.let { it < Matcher.REVISION } == true
                    val score = if (stale || Matcher.liveInPlaceOf(s, found)) Matcher.score(s, found, matchPolicy) else null
                    if (score != null && (Matcher.liveInPlaceOf(s, found) || score < job.policy.reviewThreshold)) liveSuspects += MatchReview(s, found, score)
                    else if (stale) checked[key] = found.id
                }
            } else if (linked != null) {
                matchedDstIds += linked
                presentLinks[s.id] = linked
            } else if (s.id in linkedFromSrc && !addedSince(s)) {
                awaitingRemoval += s
            } else if (queued.add(s.id)) toSearch += s
        }
        if (awaitingRemoval.isNotEmpty()) {
            env.log("engine", "${job.name}: ${awaitingRemoval.size} ${tracksWord(awaitingRemoval.size)} removed on ${dst.displayName} since the last run, not added again: ${named(awaitingRemoval)}")
        }
        store.markChecked(checked)

        // #95: a personal server whose library was scanned anew gives its songs new ids. Entries it
        // counts and no longer lists lead to no song (Navidrome keeps them: the playlist shows nothing),
        // and the saved matches about to be added may point to songs it no longer has: checked
        // before use (a few once a day, every one when the target has such entries), the lost ones
        // forgotten and searched again in this run, and the target written anew with what it lists.
        val unlisted = if (!targetCreated && dst.losesIds && !MusicProvider.isLibrary(targetId) && dstDeclared > dstTracks.size) dstDeclared - dstTracks.size else 0
        val lostSaved = HashSet<String>()
        if (!direct && dst.losesIds) {
            val saved = toSearch.mapNotNull { s -> store.cachedMatch(src.id, s.id, dstKey)?.let { s.id to it } }
            LostMatches.check(env, dst, saved.map { it.second }, force = unlisted > 0)?.let { found ->
                LostMatches.forget(env, dst, found)
                saved.filter { found.reimported || it.second in found.lost }.mapTo(lostSaved) { it.first }
            }
        }
        if (lostSaved.isNotEmpty()) notes += str("note_lost_matches", dst.displayName, lostSaved.size)
        var refound = 0

        // The target's version as it was read, where the service has one, asked only when a search
        // (the slow part) follows: adding much later, one light call says whether anyone wrote to
        // the playlist meanwhile (see apply).
        val targetVersion = if (targetCreated || interactive || toSearch.isEmpty()) null else runCatching { dst.playlistVersion(env, targetId) }.getOrNull()

        // 2) ricerca dei mancanti
        val toAdd = LinkedHashMap<String, Track>()
        val unmatched = ArrayList<Track>()
        uncertain.addAll(liveSuspects)
        // A suspect one of this sync's last runs already listed and the user has not settled: listed
        // again, but it is no news (no "to review" message on every run).
        val reviewAsked = if (liveSuspects.isEmpty()) emptySet() else {
            val before = store.data.reports.filter { it.jobId == job.id && !it.partial }.sortedByDescending { it.startedEpoch }.take(RECENT_RUNS)
                .flatMapTo(HashSet()) { r -> r.reviewTracks.map { it.source.id } }
            liveSuspects.mapNotNullTo(HashSet()) { it.source.id.takeIf { id -> id in before } }
        }
        var searched = 0
        /**
         * [s] matched [found] (null: not found) with [score] (null: remembered); [contest]: unless another
         * song of the source holds it. [alike]: a target entry like [found] counts as it (not for the
         * other video a song takes because another song holds the first, #94).
         */
        fun take(s: Track, found: Track?, score: Double?, contest: Boolean = true, alike: Boolean = true) {
            if (found != null) {
                // The target may hold the same recording under another id (a remaster, the single
                // edition): by ISRC or by name it counts as present, and nothing is added twice.
                val present = dstById[found.id] ?: if (found.id in matchedDstIds || unlistedPresent(found.id)) found else if (alike) index.best(found) else null
                val target = present ?: found
                if (contest && !claim(s, target)) return
                // Added by the last run and still not listed: the service took it and shows it
                // elsewhere, or not at all. Present, not added again (and not counted) on every run.
                if (present == null) { if (last != null && found.id in last.added) unlistedAfterAdd[found.id] = found else toAdd[found.id] = found }
                if (found.id in toAdd) addingLinks[s.id] = found.id else presentLinks[s.id] = target.id
                matchedDstIds += target.id
                newCache[FileStore.cacheKey(src.id, s.id, dstKey)] = target.id
                if (s.id in lostSaved) refound++
                if (score != null && score < job.policy.reviewThreshold) {
                    uncertain += MatchReview(s, found, score)
                    if (interactive) unsure += FileStore.cacheKey(src.id, s.id, dstKey)
                }
                // Salvataggio progressivo: un errore a meta' strada non butta via le ricerche fatte.
                if (newCache.size % 100 == 0) store.putMatches(newCache - unsure, auto = true)
            } else unmatched += s
        }
        val interrupted = searchMissing(src, dst, targetId, toSearch, job.policy, onProgress, direct) { s, found, score ->
            searched++
            SyncState.item(
                job.id,
                SyncState.LiveItem(
                    source = listOfNotNull(s.artists.firstOrNull(), s.title).joinToString(" – "),
                    result = found?.let { listOfNotNull(it.artists.firstOrNull(), it.title).joinToString(" – ") },
                    outcome = when {
                        found == null -> SyncState.Outcome.NOT_FOUND
                        score == null -> SyncState.Outcome.CACHED
                        else -> SyncState.Outcome.FOUND
                    },
                    track = s,
                    uncertain = found != null && score != null && score < job.policy.reviewThreshold,
                ),
            )
            take(s, found, score)
        }
        // #94: a song of the source whose match another one holds: the next best song nobody holds,
        // searched once; none (or a search that stopped), it keeps that match as before and is asked
        // about in the review, so it is never left out without a word.
        val retried = HashSet<String>()
        var ci = 0
        while (ci < contested.size) {
            val (s, song) = contested[ci++]
            if (s.id in presentLinks || s.id in addingLinks) continue
            val alt = if (interrupted != null || !retried.add(s.id)) null else try {
                searchScored(dst, targetId, s, job.policy, exclude = holders.keys.toHashSet())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (alt != null) {
                env.log("engine", "${job.name}: \"$s\" found the same song as \"${holders[song.id] ?: "another track"}\" on ${dst.displayName}: took \"${alt.track}\" instead")
                take(s, alt.track, alt.score, alike = false)
            } else {
                take(s, song, null, contest = false)
                val key = FileStore.cacheKey(src.id, s.id, dstKey)
                uncertain.removeAll { it.source.id == s.id }
                uncertain += MatchReview(s, song, minOf(Matcher.score(s, song, matchPolicy), job.policy.reviewThreshold - 0.01))
                if (interactive) unsure += key
                env.log("engine", "${job.name}: \"$s\" found only the song \"${holders[song.id] ?: "another track"}\" holds on ${dst.displayName}: to review")
            }
        }
        // Il servizio ha smesso di rispondere (limiti, sessione): si applica quanto trovato finora e
        // la prossima esecuzione riparte dalla cache, senza rifare le ricerche.
        if (interrupted != null) notes += str("note_search_interrupted", searched, toSearch.size, interrupted)
        if (unlistedAfterAdd.isNotEmpty()) {
            // Remembered as the tracks the service refuses as duplicates are: for a month, then tried
            // once more, so one the user removed on the target in the meantime comes back.
            store.putPresentUnlisted(dst.id, listedId, unlistedAfterAdd.keys)
            env.log("engine", "${job.name}: ${unlistedAfterAdd.size} ${tracksWord(unlistedAfterAdd.size)} added before but not shown by ${dst.displayName}: ${named(unlistedAfterAdd.values)}")
        }

        // 3) rimozioni: solo cio' che nella destinazione non corrisponde a nulla dell'origine
        var toRemove: List<Track> = emptyList()
        var needsConfirmation = false
        var heldBack = 0
        // Half of a two-way pair: the other half copies back what was added on this target, and a
        // removal here could come first. Removals are never made in a pair.
        val paired = job.linkedJobId?.let { store.job(it) } != null
        // Another sync writes to this playlist too: what matches none of this source may be its.
        // Not in an N-way group: every main member's sync writes to the group's list, and a two-way
        // removal only ever takes what this member's own pair held (see shared/Nway).
        // The same for a shared playlist a member follows on several services (shared/Collections).
        val sharing = if (pairOn && job.target.provider == com.xlollx.songport.shared.SharedProvider.ID) emptyList() else JobConflicts.sharingTarget(store.data.syncs, job)
        // An archive keeps every track it was ever given: nothing goes, whatever the switches say.
        if ((job.mirrorRemovals || pairOn) && !job.archive) {
            // An entry the service lists by id alone cannot be told apart from one of the source's
            // under another id: it stays (see MusicProvider.listsUntitledEntries).
            val untitled = if (dst.listsUntitledEntries) dstTracks.count { it.id !in matchedDstIds && it.title.isBlank() } else 0
            if (untitled > 0) env.log("engine", "${job.name}: $untitled entries of the target listed without a title on ${dst.displayName}, matching no source track: not removed")
            val unmatchedOnTarget = dstTracks.filter { it.id !in matchedDstIds && !(dst.listsUntitledEntries && it.title.isBlank()) }
                // Two-way: only a track both sides held after the last complete run, whose own track
                // on the source is no longer listed there (ignored ones count as listed), and that the
                // target did not get again since. Anything else on the target is an addition.
                // Nor one the review matched since to a source track still listed (a match replaced by hand).
                .filter { d ->
                    !pairOn || (linkedFromDst[d.id]?.none { it in allSourceIds } == true && !addedSince(d) &&
                        store.cachedMatch(dst.id, d.id, FileStore.matchTarget(src.id, job.source.playlistId))?.let { it in allSourceIds } != true)
                }
            // Removed by the last run and listed again now: the service answered the removal without
            // taking the entry away (or it came back). Removing it again would only repeat that on every
            // run: it stays, said once, and is left alone for a month, like a track the service keeps
            // after a removal it reported ([MusicProvider.removeTracksReportingKept]).
            val keptBefore = unmatchedOnTarget.filter { store.isKeptOnRemoval(dst.id, listedId, it.id) }.map { it.id }.toHashSet()
            val back = unmatchedOnTarget.filter { last != null && it.id in last.removed && it.id !in keptBefore }
            if (back.isNotEmpty()) {
                store.putKeptOnRemoval(dst.id, listedId, back.map { it.id })
                env.log("engine", "${job.name}: ${dst.displayName} keeps ${back.size} ${tracksWord(back.size)} that removing does not take away: ${named(back)}")
            }
            val stays = keptBefore + back.map { it.id }
            val extra = unmatchedOnTarget.filter { it.id !in stays }
            // Un quarto o piu' della destinazione (playlist svuotata per sbaglio, account cambiato, o un
            // elenco letto a meta' dal servizio): solo una persona puo' dire se va tolto davvero.
            // Two-way: a quarter or more of what the two sides had in common, whatever the size.
            val large = (strictYandexMirror && extra.isNotEmpty()) || if (pairOn) extra.size > 1 && extra.size * 4 >= links.size else extra.size > REMOVAL_CAP_MIN && extra.size * 4 > dstTracks.size
            when {
                pairOn && extra.isEmpty() -> {}
                // A half of a pair that reads Liked songs where the service leaves some likes out (YouTube
                // Music's Liked music, without the liked videos): a song missing there may still be liked,
                // so nothing is removed from the other side on that listing. Additions go on as ever.
                pairOn && MusicProvider.hidesLikes(src, srcPlaylistId) -> {
                    notes += str("note_two_way_likes_hidden", src.displayName, extra.size)
                    env.log("engine", "${job.name}: ${src.displayName} does not list every liked song: ${extra.size} ${tracksWord(extra.size)} missing there not removed from ${dst.displayName}")
                }
                paired && !pairOn -> if (extra.isNotEmpty()) notes += str("note_two_way_no_removals", extra.size)
                sharing.isNotEmpty() -> if (extra.isNotEmpty()) notes += str("note_shared_target_no_removals", extra.size, sharing.joinToString(", ") { it.name })
                // Ricerca non completata: un brano della destinazione puo' corrispondere a uno
                // dell'origine non ancora cercato. Nulla si toglie finche' non si sa.
                interrupted != null -> if (extra.isNotEmpty()) notes += str("note_removals_deferred", extra.size)
                listedShort != null -> notes += listedShort!!
                !dst.canRemoveTracks -> if (extra.isNotEmpty()) notes += str("note_no_removals", dst.displayName, extra.size)
                // Origine vuota: quasi certamente un errore, non svuotiamo la destinazione.
                srcTracks.isEmpty() -> notes += str("error_source_empty")
                // The source answered with fewer tracks than it counts, twice: the ones it left out would
                // be removed. The preview says it and asks; a run stops here, before anything is written,
                // unless the person saw these removals in the preview and confirmed them.
                strictYandexMirror && extra.isNotEmpty() && (sourceShortOf > 0 || unmatched.isNotEmpty() || uncertain.isNotEmpty() || ignored > 0) -> {
                    notes += "Yandex migration: removals blocked until all source entries are matched and verified."
                    heldBack = extra.size
                }
                sourceShortOf > 0 && !pairOn && extra.isNotEmpty() -> {
                    val said = str("error_listed_short", src.displayName, allSource.size, sourceShortOf)
                    val confirmed = if (interactive || unattended) null else store.takeRemovalConfirmation(job.id)
                    when {
                        interactive -> { toRemove = extra; needsConfirmation = true; notes += said }
                        confirmed != null && extra.all { it.id in confirmed } -> {
                            toRemove = extra
                            env.log("engine", "${job.name}: ${src.displayName} gave ${allSource.size} of $sourceShortOf tracks; ${extra.size} removals confirmed in the preview")
                        }
                        else -> {
                            env.log("engine", "${job.name}: stopped, ${src.displayName} gave ${allSource.size} of the $sourceShortOf tracks it counts and ${extra.size} would be removed; nothing written")
                            throw ProviderException(said)
                        }
                    }
                }
                interactive -> { toRemove = extra; needsConfirmation = large && (strictYandexMirror || pairOn || !job.followsChanges) }
                !large || (job.followsChanges && !pairOn && !strictYandexMirror) -> toRemove = extra
                else -> {
                    // A confirmation serves one run started by hand, used or not; a scheduled run leaves it.
                    val confirmed = if (unattended) null else store.takeRemovalConfirmation(job.id)
                    if (confirmed != null && extra.all { it.id in confirmed }) {
                        toRemove = extra
                        env.log("engine", "${job.name}: ${extra.size} removals confirmed in the preview")
                    } else {
                        heldBack = extra.size
                        // Towards Liked songs a removal is an unlike: the note says so, as the preview does.
                        notes += if (pairOn) str("note_two_way_removals_held", extra.size, links.size)
                            else str(if (targetId == MusicProvider.LIKED_ID) "note_unlikes_capped" else "note_removals_capped", extra.size, dstTracks.size)
                        env.log("engine", "${job.name}: removals held back, ${extra.size} of ${if (pairOn) "the ${links.size} the pair had in common left the source" else "${dstTracks.size} in the target matched none of the ${srcTracks.size} source tracks"}" +
                            if (confirmed != null) "; the confirmation did not cover them" else "")
                    }
                }
            }
        }

        // 4) self-repair: a track the target lists twice and the source holds once (the same sync run
        // from two devices at once, each adding it). The later copy goes, only where the service can
        // take out one entry by its own id and the two copies have different ones; never when the
        // source has the track twice too, in an archive, or on a playlist another sync also fills; and
        // not in a run that removes other tracks (where entries are named by position, a removal moves them).
        // Only for a sync that may remove (mirror, or a two-way pair): an add-only one never deletes
        // anything, a second copy kept on purpose included.
        val duplicates = ArrayList<Track>()
        if (!strictYandexMirror && (job.mirrorRemovals || pairOn) && !interactive && !targetCreated && !job.archive && toRemove.isEmpty() && dst.canRemoveTracks && dst.removesSingleEntry && sharing.isEmpty() && interrupted == null && !MusicProvider.isLibrary(targetId)) {
            val sourceCopies = HashMap<String, Int>()
            for (s in srcTracks) presentLinks[s.id]?.let { sourceCopies.merge(it, 1, Int::plus) }
            for ((id, copies) in dstTracks.groupBy { it.id }) {
                val keep = copies.first()
                if (copies.size < 2 || sourceCopies[id] != 1 || keep.itemId == null) continue
                duplicates += copies.drop(1).filter { it.itemId != null && it.itemId != keep.itemId }.distinctBy { it.itemId }
            }
            // A target that is mostly "duplicates" is a listing gone wrong (a page sent twice), not a playlist to repair.
            if (duplicates.size > 1 && duplicates.size * 4 >= dstTracks.size) {
                env.log("engine", "${job.name}: ${duplicates.size} of the ${dstTracks.size} entries of the target look like duplicates: left alone")
                duplicates.clear()
            }
        }

        // Gli abbinamenti sono fatti, non intenzioni: salvarli ora evita di ripetere le ricerche
        // (e la quota YouTube) se l'utente esegue dopo l'anteprima.
        store.putMatches(newCache - unsure, auto = true)
        // A service that saves one track at a time to keep the order (Spotify's liked songs): a big
        // first sync takes a while, and the person should know it's expected.
        val spacing = if (job.keepOrder) dst.addSpacingMs(targetId) else 0
        if (spacing > 0 && toAdd.size >= SLOW_ADD_NOTE_FROM) {
            notes += str("note_slow_ordered_adds", dst.displayName, toAdd.size, ((toAdd.size * spacing + 59_999) / 60_000).toInt())
        }
        val twoWay = if (!pairOn) null else TwoWayPlan(
            present = presentLinks, adding = addingLinks,
            // Still open: one side lists its track. A track that came back since the state (see
            // addedSince) is no longer the pair's: it is an addition, and its old link goes.
            kept = links.filter { (s, d) ->
                val onSource = s in allSourceIds
                val onTarget = d in dstById
                (onSource && onTarget) || (onSource && !onTarget && !allSource.any { it.id == s && addedSince(it) }) ||
                    (onTarget && !onSource && !addedSince(dstById.getValue(d)))
            },
            // A target far smaller than the last run left it, run anyway: not a listing to trust either.
            complete = interrupted == null && listedShort == null && shrunkFrom(job, targetId, dstTracks.size) == 0,
            first = pair == null,
        )
        if (twoWay != null && twoWay.first && twoWay.complete) notes += str("note_two_way_started")
        // Copying ratings: each rated source song with the target track it matches, listed or about to be added.
        val rated = if (!job.copyRatings || RatingWriter.of(dst) == null) emptyList() else srcTracks.mapNotNull { s ->
            if (s.kind.isNotEmpty() || (s.rating <= 0 && s.albumRating <= 0)) return@mapNotNull null
            val id = presentLinks[s.id] ?: addingLinks[s.id] ?: return@mapNotNull null
            (dstById[id] ?: toAdd[id])?.let { s to it }
        }
        // The entries that lead nowhere go when this run found songs again for lost matches: a library
        // only out of reach for a while (a drive not mounted) finds nothing, and its entries are left.
        val repair = if (!strictYandexMirror && unlisted > 0 && refound > 0 && interrupted == null) unlisted else 0
        if (unlisted > 0 && repair == 0) env.log("engine", "${job.name}: the $unlisted entries of the target that lead to no song are left as they are: no song found again for them")
        val srcById = srcTracks.associateBy { it.id }
        return SyncPlan(
            unlistedToRepair = repair,
            addSources = addingLinks.entries.mapNotNull { (sid, tid) -> srcById[sid]?.let { tid to it } }.toMap(),
            rated = rated,
            twoWay = twoWay, targetReadAt = targetReadAt, targetVersion = targetVersion, duplicates = duplicates, reviewAsked = reviewAsked,
            targetPlaylistId = targetId,
            sourceCount = srcTracks.size,
            alreadyPresent = srcTracks.size - srcTracks.count { it.id in queued } - awaitingRemoval.size,
            toAdd = toAdd.values.toList(),
            toRemove = toRemove,
            unmatched = unmatched,
            ignored = ignored,
            uncertain = uncertain,
            notes = notes,
            newMatches = newCache - unsure,
            targetCreated = targetCreated,
            sourceOrder = srcTracks.map { it.id },
            targetCount = dstTracks.size,
            yandexTargetSnapshot = if (strictYandexMirror && toRemove.isNotEmpty()) dstTracks else null,
            removalsNeedConfirmation = needsConfirmation,
            heldBackRemovals = heldBack,
            searchInterrupted = interrupted != null,
            targetShrunkFrom = shrunkFrom,
            targetEmptied = targetEmptied,
        )
    }

    /**
     * How many tracks the last good run of [job] left on [targetId], when [now] is far below it (under
     * half, from [SHRINK_MIN] tracks up); 0 otherwise. A listing read in part (a page the service did
     * not send, an answer in a new layout) looks like an emptied playlist: every source track would
     * be added again, thousands of writes the service may hold against the account.
     */
    private fun shrunkFrom(job: SyncJob, targetId: String, now: Int): Int {
        val last = store.data.reports.firstOrNull { it.jobId == job.id && !it.partial && it.error == null && it.targetId == targetId } ?: return 0
        val expected = last.targetCount + last.added - last.removed
        return if (expected >= SHRINK_MIN && now * 2 < expected) expected else 0
    }

    /**
     * The target's tracks, read once more when the listing is far smaller than the last run left it
     * ([shrunkFrom]). Still that small, a run stops before writing anything, unless the user saw it in
     * the preview and ran anyway; the preview itself goes on and says it ([SyncPlan.targetShrunkFrom]).
     */
    private suspend fun readTarget(
        job: SyncJob, dst: MusicProvider, targetId: String, onProgress: (Progress) -> Unit,
        unattended: Boolean, interactive: Boolean, notes: MutableList<String>, declared: Int = -1,
    ): List<Track> {
        val first = patient(onProgress, dst) { dst.tracks(env, targetId) }
        val expected = shrunkFrom(job, targetId, first.size)
        if (expected == 0) return first
        env.log("engine", "${job.name}: ${dst.displayName} lists ${first.size} tracks, the last run left $expected: reading it again")
        kotlinx.coroutines.delay(shrinkRereadMs)
        val second = patient(onProgress, dst) { dst.tracks(env, targetId) }
        val best = if (second.size >= first.size) second else first
        if (shrunkFrom(job, targetId, best.size) == 0) return best
        // A server whose ids change (#95) counts entries that lead to no song since a rescan and lists
        // only the others: the listing is whole, the rest are entries to repair, not a page left out.
        if (dst.losesIds && declared > best.size) {
            env.log("engine", "${job.name}: ${dst.displayName} counts $declared entries and lists ${best.size}: the others lead to no song any more")
            return best
        }
        // Not a page left out: the server's library changed (files moved, imported anew) and the
        // playlist's entries went with the old ids. Said so; running anyway rebuilds it.
        val emptied = libraryChanged(dst, best.size)
        if (interactive) {
            notes += if (emptied) str("error_target_library_changed", dst.displayName) else str("note_target_shrunk", dst.displayName, best.size, expected)
            return best
        }
        if (!unattended && store.takeTargetShrinkConfirmation(job.id)) {
            env.log("engine", "${job.name}: ${best.size} tracks on ${dst.displayName} instead of $expected, run anyway as confirmed in the preview")
            return best
        }
        env.log("engine", "${job.name}: stopped, ${dst.displayName} lists ${best.size} tracks twice, the last run left $expected; nothing written")
        if (emptied) throw TargetShrunkException(str("error_target_library_changed", dst.displayName), expected, emptied = true)
        throw TargetShrunkException(str("error_target_shrunk", dst.displayName, best.size, expected), expected)
    }

    /** A personal server whose ids change lists nothing of a playlist that had songs: its library changed, the songs did not go. */
    private fun libraryChanged(dst: MusicProvider, listed: Int): Boolean = dst.losesIds && listed == 0

    /**
     * A whole listing on [p], noted in [ServiceReads] when its connector reads one playlist at a time:
     * a wait behind another sync's read is passed to [onWait] and logged once.
     */
    private suspend fun <T> listing(job: SyncJob, p: MusicProvider, interactive: Boolean, onWait: (ServiceReads.Reader?) -> Unit, block: suspend () -> T): T {
        var logged = false
        val me = ServiceReads.Reader(job.id, job.name, p.displayName, System.currentTimeMillis())
        return ServiceReads.reading(p.readGate, me, { r ->
            if (r != null && !logged) {
                logged = true
                val secs = (System.currentTimeMillis() - r.since) / 1000
                env.log("engine", "${if (interactive) "preview of " else ""}${job.name}: waiting for \"${r.jobName}\", reading ${r.service} for ${secs}s (one read at a time there)")
            }
            onWait(r)
        }, block)
    }

    /** Anteprima quando la destinazione non esiste ancora: si cerca tutto, non si crea niente. */
    private suspend fun previewWithoutTarget(
        job: SyncJob, src: MusicProvider, dst: MusicProvider, srcTracks: List<Track>,
        ignored: Int, notes: List<String>, onProgress: (Progress) -> Unit,
    ): SyncPlan {
        val toAdd = LinkedHashMap<String, Track>()
        val unmatched = ArrayList<Track>()
        val uncertain = ArrayList<MatchReview>()
        val newCache = HashMap<String, String>()
        // Kept as it goes and when the preview is left half way: the sync then starts from what was found.
        try {
            searchMissing(src, dst, null, srcTracks, job.policy, onProgress, sameAccount(job, src, dst)) { s, found, score ->
                if (found != null) {
                    toAdd[found.id] = found
                    // Unsure matches stay out of the cache: the run reviews them unless the preview settles them.
                    if (score != null && score < job.policy.reviewThreshold) uncertain += MatchReview(s, found, score)
                    else {
                        newCache[FileStore.cacheKey(src.id, s.id, dst.id)] = found.id
                        if (newCache.size % 25 == 0) store.putMatches(HashMap(newCache), auto = true)
                    }
                } else unmatched += s
            }
        } finally {
            store.putMatches(newCache, auto = true)
        }
        return SyncPlan(
            targetPlaylistId = "", sourceCount = srcTracks.size, alreadyPresent = 0,
            toAdd = toAdd.values.toList(), toRemove = emptyList(), unmatched = unmatched,
            ignored = ignored, uncertain = uncertain, notes = notes, newMatches = newCache, targetCreated = false,
        )
    }

    /**
     * Cerca sulla destinazione i brani mancanti, usando la cache quando c'e'. Le ricerche vanno in
     * parallelo dove il servizio lo tollera (vedi [MusicProvider.searchParallelism]); i risultati
     * sono consegnati nell'ordine di origine.
     *
     * @return null se ha finito, altrimenti il motivo per cui si e' fermata prima (errore sistemico:
     * limiti di richieste, sessione scaduta). I brani non cercati non vengono consegnati.
     */
    /** Un semaforo per servizio di destinazione, condiviso da tutte le istanze del motore nel processo. */
    private companion object {
        val SPOTIFY_IDS = setOf("spotify", "spotify_bridge")
        val searchSlots = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Semaphore>()
        /** One half at a time per two-way pair with removals ([FileStore.pairKey]). */
        val pairLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
        /** Target listings being read ahead for a review ([prefetchEntries]). */
        val prefetching: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }

    private suspend fun searchMissing(
        src: MusicProvider, dst: MusicProvider,
        /** Where the tracks go ([MusicProvider.searchFor]); null for a playlist still to be made. */
        targetId: String?,
        toSearch: List<Track>, policy: MatchPolicy,
        onProgress: (Progress) -> Unit,
        /** Source and target on the same account ([sameAccount]): each track is its own match. */
        direct: Boolean = false,
        onResult: (Track, Track?, Double?) -> Unit,
    ): String? {
        val parallel = dst.searchParallelism.coerceIn(1, 8)
        val dstKey = FileStore.matchTarget(dst.id, targetId)
        var consecutiveErrors = 0
        var errors = 0
        var searchedHere = 0
        var done = 0
        var waits = 0
        var blockWaits = 0
        var sinceWait = 0
        // The pace the service tolerates. A service that answers 429 gets its own pace: the wait
        // alone is not enough, because the next attempt at the same speed gets the same answer.
        // So the gap grows on every refusal and relaxes again as the service answers.
        val baseSpacing = dst.searchSpacingMs
        val spacing = java.util.concurrent.atomic.AtomicLong(baseSpacing)
        val chunks = toSearch.chunked(parallel)
        var ci = 0
        val startedAt = System.currentTimeMillis()
        var searched = 0
        var takenAsIs = 0
        // Ricerche finite senza esito in questa esecuzione: ricordate, cosi' una ripresa o il giro di
        // domani non le ripetono (le "non trovate" altrimenti si ricercavano ogni volta).
        val misses = ArrayList<String>()
        fun saveMisses() { store.putMisses(misses); misses.clear() }
        // A personal server that scanned its library since a song was missed there may have it now
        // (#103): asked once, only when something was missed before; a failure keeps the misses.
        val scannedAt = if (!direct && Wanted.isServer(dst.id) && toSearch.any { store.cachedMiss(src.id, it.id, dstKey) }) lastScan(dst) else 0L
        // How each track found its match, for one line of the log when the search ends or stops.
        val tally = MatchTally()
        fun logTally() { tally.line()?.let { env.log("engine", "${dst.displayName}: $it") } }
        while (ci < chunks.size) {
            val chunk = chunks[ci]
            // The phone says the internet is gone (the system, not a guess): no more searches that could
            // only fail one by one; nothing has been changed yet, the run stops as offline and starts again.
            if (NetError.knownOffline() && dst.serviceId != LocalFilesProvider.serviceId) {
                saveMisses()
                throw java.net.UnknownHostException("no internet connection")
            }
            // Cosa si sta cercando adesso: la scheda e la notifica lo mostrano, cosi' non sembra fermo.
            onProgress(Progress(Progress.Step.MATCHING, done, toSearch.size, chunk.first().let { listOfNotNull(it.artists.firstOrNull(), it.title).joinToString(" – ") }))
            // Esito per brano: (trovato, punteggio); punteggio null = preso dalla cache, mai "incerto".
            val results: List<Result<Pair<Track?, Double?>>> = coroutineScope {
                chunk.map { s ->
                    async {
                        val cached = store.cachedMatch(src.id, s.id, dstKey)
                        if (direct && s.id.isNotBlank()) {
                            // Source and target on the same account: the track is the source's own, nothing to search.
                            Result.success<Pair<Track?, Double?>>(s.copy(itemId = null) to null)
                        } else if (cached != null) {
                            // Abbinato in passato (o confermato a mano): lo aggiungiamo senza ripetere la ricerca.
                            Result.success<Pair<Track?, Double?>>(dst.rehydrate(s.copy(id = cached, uri = null, itemId = null)) to null)
                        } else if (store.cachedMiss(src.id, s.id, dstKey, scannedAt)) {
                            // Cercato da poco senza esito: resta "non trovato" senza interrogare il servizio.
                            Result.success<Pair<Track?, Double?>>(null to MISS_SCORE)
                        } else {
                            // Slot condivisi fra le sync in corso verso lo stesso servizio: due sync insieme
                            // non raddoppiano la pressione, se la dividono.
                            val slots = searchSlots.getOrPut(dst.id) { kotlinx.coroutines.sync.Semaphore(parallel) }
                            slots.withPermit {
                                runCatching { searchScored(dst, targetId, s, policy) }.map { it?.track to it?.score }
                                    .also { val gap = spacing.get(); if (gap > 0) kotlinx.coroutines.delay(gap) }
                            }
                        }
                    }
                }.awaitAll()
            }
            // Il servizio chiede una pausa (403/429 dopo molte ricerche): e' un limite suo, non un
            // guasto. Si aspetta in modo visibile, sempre piu' a lungo, e si riprova lo stesso gruppo.
            val throttled = results.firstNotNullOfOrNull { r -> (r.exceptionOrNull() as? ProviderException)?.takeIf { isThrottle(it.message) } }
            // Un blocco dichiarato dal servizio ("retry in N s") si rispetta alla lettera: e' l'unico
            // modo perche' scada. Le altre pause seguono la scala crescente.
            val asked = declaredWait(throttled?.message)
            // A pause of hours (Spotify on a first big sync): waiting it out in 30-minute rounds looked
            // stuck. The sync stops now and says until when; what was matched so far is kept.
            val askedRaw = declaredSeconds(throttled?.message)
            // Apple's web backend answers a long run of searches with 429 "Request is forbidden" and
            // keeps refusing for an hour or more (#46, #47): no short wait gets past it. Stop at once and
            // say it is the service's limit; what was matched so far is kept.
            if (throttled != null && isLongBlock(throttled.message)) {
                saveMisses()
                val until = java.time.LocalTime.now().plusSeconds(LONG_BLOCK_SECONDS).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                val msg = env.text("service_search_limit", dst.displayName, until)
                env.log("engine", "${dst.displayName} refuses searches for a while (${throttled.message?.take(120)}): sync stopped, try after $until")
                if (done <= 0) throw ProviderException(msg)
                return msg
            }
            if (throttled != null && askedRaw != null && askedRaw > LONG_PAUSE_SECONDS) {
                saveMisses()
                val until = java.time.LocalTime.now().plusSeconds(askedRaw.toLong()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                val msg = env.text("service_pause_until", dst.displayName, until)
                env.log("engine", "${dst.displayName} asks for a pause of ${askedRaw}s (until $until): sync stopped")
                if (done <= 0) throw ProviderException(msg)
                return msg
            }
            if (throttled != null && asked != null && blockWaits < MAX_BLOCK_WAITS) {
                blockWaits++
                env.log("engine", "${dst.displayName} is blocked: ${throttled.message?.take(200)}; waiting ${asked}s")
                waitVisible(asked, onProgress)
                continue
            }
            if (throttled != null && asked == null && waits < WAIT_SECONDS.size) {
                val seconds = WAIT_SECONDS[waits++]
                // The wait alone changes nothing: the same speed gets the same refusal. The gap
                // between the searches grows, so the next attempt asks less at once.
                val gap = minOf(MAX_SEARCH_SPACING_MS, maxOf(baseSpacing * 3, spacing.get() * 3, baseSpacing + 500))
                spacing.set(gap)
                env.log("engine", "${dst.displayName} is throttling: ${throttled.message?.take(200)}; waiting ${seconds}s, then ${gap} ms between searches")
                sinceWait = 0
                for (s in 1..seconds) {
                    onProgress(Progress(Progress.Step.WAITING, s, seconds))
                    kotlinx.coroutines.delay(1000)
                }
                continue
            }
            if (throttled == null) {
                // The service answers again: relax the pace, slowly, back to what it tolerates.
                val gap = spacing.get()
                if (gap > baseSpacing) spacing.set(maxOf(baseSpacing, gap * 3 / 4))
            }
            if (throttled == null && ++sinceWait >= RESET_AFTER_CHUNKS) { waits = 0; sinceWait = 0 }
            ci++
            chunk.forEachIndexed { i, s ->
                done++
                onProgress(Progress(Progress.Step.MATCHING, done, toSearch.size))
                val r = results[i]
                val e = r.exceptionOrNull()
                if (e != null) {
                    if (e !is ProviderException) throw e
                    consecutiveErrors++
                    errors++
                    val msg = e.message ?: ""
                    // Said in the log, the first few of a run: a search that fails is otherwise only a
                    // "not found", and a service refusing every search looked like a catalogue without the songs.
                    if (errors <= 5) env.log("engine", "${dst.displayName}: search failed for \"${listOfNotNull(s.artists.firstOrNull(), s.title).joinToString(" – ")}\": ${msg.take(200)}")
                    // Errori sistemici (quota, limiti, sessione scaduta): inutile insistere. Se non e'
                    // stato trovato ancora nulla l'errore e' dell'intera sync; altrimenti ci si ferma qui.
                    // Also when failures are a good share of the real searches, even if not in a row:
                    // songs remembered from earlier runs, answered in between, used to hide them.
                    // No internet (a connector that passes the line's text on, the Bridge): nothing more can be searched.
                    val offline = NetError.isOffline(e)
                    val systemic = consecutiveErrors >= 3 || (errors >= 10 && errors * 3 > searchedHere + errors) ||
                        msg.contains("quota", true) || msg.contains("reconnect", true) ||
                        msg.contains("sign in again", true) || isThrottle(msg) || offline
                    tally.failed()
                    if (systemic) {
                        saveMisses()
                        logTally()
                        env.log("engine", "${dst.displayName}: search stopped after $searchedHere searches and $errors failures: ${msg.take(200)}")
                        if (done - chunk.size + i <= 0) throw e
                        return if (offline) NetError.textName(NetError.Kind.OFFLINE, env.onServer)?.let { str(it) } ?: msg else msg
                    }
                    onResult(s, null, null)
                } else {
                    val (found, score) = r.getOrThrow()
                    // Only a search the service answered clears the run of failures: a song remembered
                    // from earlier runs (or a recent miss) asked nothing of it.
                    val remembered = (found != null && score == null) || score == MISS_SCORE
                    if (!remembered) { consecutiveErrors = 0; searchedHere++ }
                    // Same account or same catalogue: taken as it is, not a search (the log said "1328 searches in 0s").
                    if (direct && s.id.isNotBlank()) takenAsIs++
                    else if (score != MISS_SCORE && store.cachedMatch(src.id, s.id, dstKey) == null) searched++
                    when {
                        direct && s.id.isNotBlank() -> tally.direct()
                        score == MISS_SCORE -> tally.searchedBefore()
                        found != null && score == null -> tally.saved()
                        else -> tally.searched(s, found)
                    }
                    if (found == null && score != MISS_SCORE) misses += FileStore.cacheKey(src.id, s.id, dstKey)
                    if (misses.size >= 50) saveMisses()
                    onResult(s, found, if (score == MISS_SCORE) null else score)
                }
            }
        }
        saveMisses()
        logTally()
        if (takenAsIs > 0) env.log("engine", "${dst.displayName}: $takenAsIs ${tracksWord(takenAsIs)} taken as they are, no search")
        if (searched > 0) {
            val secs = (System.currentTimeMillis() - startedAt) / 1000
            env.log("engine", "${dst.displayName}: $searched searches in ${secs}s (${if (searched > 0) secs * 1000 / searched else 0} ms each), $waits waits" + if (errors > 0) ", $errors failed" else "")
        }
        return null
    }

    /**
     * Cerca [s] sulla destinazione e ne tiene il miglior candidato sopra soglia. La prima query e' quella
     * del servizio (artisti e titolo cosi' come sono); se non basta si riprova con il titolo pulito e il
     * primo artista, poi con il solo titolo: alcuni cataloghi rispondono meglio a query corte, e i
     * candidati sono comunque valutati contro l'artista originale, quindi un omonimo non passa.
     */
    /**
     * The target in the source's order: each source track maps to the target track the cache holds
     * for it, in source order; what the target has beyond the source stays at the end. One read of
     * the target, then the service's own moves. A failure is a note, never a failed sync.
     */
    private suspend fun alignOrder(src: MusicProvider, dst: MusicProvider, targetId: String, sourceOrder: List<String>, notes: MutableList<String>, onProgress: (Progress) -> Unit) {
        try {
            onProgress(Progress(Progress.Step.FETCH_TARGET))
            val current = dst.tracks(env, targetId)
            // Read after this run's additions: the review finds the tracks it added here.
            keepEntries(dst, targetId, current)
            if (current.size > MAX_REORDER) { notes += str("note_order_failed", "${current.size} > $MAX_REORDER"); return }
            val byId = current.groupBy { it.id }
            val seen = HashSet<String>()
            val wanted = ArrayList<Track>()
            for (sid in sourceOrder) {
                val tid = store.cachedMatch(src.id, sid, FileStore.matchTarget(dst.id, targetId)) ?: continue
                if (!seen.add(tid)) continue
                byId[tid]?.firstOrNull()?.let { wanted += it }
            }
            wanted += current.filter { it.id !in seen }
            if (wanted.size != current.size) return
            if (wanted.map { it.id } == current.map { it.id }) return
            // Inside OrderedAdds: the user asked for the source's order (TIDAL and YouTube move only then).
            kotlinx.coroutines.withContext(MusicProvider.OrderedAdds) { dst.reorderTracks(env, targetId, current, wanted) }
            notes += str("note_order_aligned")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Reorder.Skipped) {
            // The service left the order as it was (not enough quota, a refusal): as without the option.
            env.log("engine", "${dst.displayName}: order not kept: ${e.message}")
        } catch (e: Exception) {
            notes += str("note_order_failed", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * [s] with the MusicBrainz recordings of its ISRC, for a personal server whose files may be
     * tagged with them (see [MusicBrainz]); [s] as it is for every other target, without an ISRC, or
     * once the server's library has shown no tag at all in this engine's searches.
     */
    private suspend fun withMbids(dst: MusicProvider, s: Track): Track {
        if (!dst.matchesByMbid || s.kind.isNotEmpty() || s.mbids.isNotEmpty()) return s
        val isrc = s.isrcNorm ?: return s
        if (dst.id !in mbidTagged && (mbidBlind[dst.id]?.get() ?: 0) >= MBID_PROBE) return s
        val ids = MusicBrainz.recordings(env, isrc)
        return if (ids.isEmpty()) s else s.copy(mbids = ids)
    }

    /** [dst]'s last library scan ([MusicProvider.lastScan]), 0 when it cannot tell or the call fails. */
    private suspend fun lastScan(dst: MusicProvider): Long = try {
        dst.lastScan(env)?.also { env.log("engine", "${dst.displayName}: library last scanned ${java.time.Instant.ofEpochMilli(it)}") } ?: 0L
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        env.log("engine", "${dst.displayName}: last library scan not read (${e.message?.take(120)}): songs missed before stay missed")
        0L
    }

    /** [this] for matching on [dst]: a personal server's titles may be its files' names ([MatchPolicy.fileNames]). */
    private fun MatchPolicy.on(dst: MusicProvider): MatchPolicy = if (Wanted.isServer(dst.id)) copy(fileNames = true) else this

    private suspend fun searchScored(dst: MusicProvider, targetId: String?, source: Track, given: MatchPolicy, exclude: Set<String> = emptySet()): Matcher.Scored? {
        val policy = given.on(dst)
        // A show known by its feed (an OPML file) gets its publisher from Apple's directory: the target's shows of one name tell apart by it.
        val s = withMbids(dst, if (source.kind == Track.KIND_PODCAST && dst.serviceId != LocalFilesProvider.serviceId) Podcasts.enrich(env, source) else source)
        var runnerUp: Matcher.Scored? = null
        var sawCandidates = false
        var sawTags = false
        fun consider(all: List<Track>, against: Track = s): Matcher.Scored? {
            // Songs another track of the source took already (#94): the next best one, if any.
            val found = if (exclude.isEmpty()) all else all.filter { it.id !in exclude }
            if (found.isNotEmpty()) sawCandidates = true
            if (found.any { it.mbids.isNotEmpty() }) sawTags = true
            val best = Matcher.bestScored(against, found, 0.0, policy) ?: return null
            if (best.score >= policy.acceptThreshold) return best
            if (best.score > (runnerUp?.score ?: 0.0)) runnerUp = best
            return null
        }
        try {
            // No ISRC on the source (web routes, files) but a target that searches by it: ask the
            // catalogue oracle once, and the first search asks for the exact recording.
            val withIsrc = if (s.isrc == null && s.kind.isEmpty() && dst.searchesByIsrc && dst.serviceId != "deezer" && store.data.settings.isrcLookup)
                IsrcOracle.find(env, s)?.let { s.copy(isrc = it) } ?: s else s
            // An artist written in another script than Latin, or met so in what comes back: their other
            // names from MusicBrainz, so 周杰倫 and Jay Chou are one artist (#81). Once per artist.
            suspend fun learned(found: List<Track>): List<Track> { if (Features.v2) ArtistAliases.learnFor(env, s, found); return found }
            if (Features.v2) ArtistAliases.learnFor(env, s)
            consider(learned(dst.searchFor(env, withIsrc, targetId)))?.let { return it }
            // A server that searches by title alone asked every form of the title already: another
            // artist would only repeat those requests.
            fun key(t: Track) = if (dst.searchesTitleOnly) t.kind + "|" + Matcher.searchTitle(t.title) else query(t)
            val tried = hashSetOf(key(s))
            val title = Matcher.searchTitle(s.title)
            val first = s.artists.firstOrNull()?.let { Matcher.searchArtist(it) }?.takeIf { it.isNotBlank() }
            // "Calvin Harris, Dua Lipa" in one artist field: the first name alone, before the title alone.
            val primary = s.artists.firstOrNull()?.let { Matcher.primaryArtist(it) }?.let { Matcher.searchArtist(it) }?.takeIf { it.isNotBlank() }
            // The artist's name in Latin letters, from MusicBrainz, for a catalogue that lists it so (Jay Chou for 周杰倫).
            val alias = s.artists.firstOrNull()?.takeIf { Translit.foreign(it) }?.let { a -> ArtistAliases.namesOf(a).firstOrNull { !Translit.foreign(it) } }
            // Title and album, without the artist, when names in another script may be written otherwise there (#81).
            val album = Matcher.normalizeAlbum(s.album).takeIf { it.isNotBlank() && s.kind.isEmpty() && Features.v2 && !dst.searchesTitleOnly && (Translit.foreign(s.title) || s.artists.any { Translit.foreign(it) }) }
            val variants = listOfNotNull(
                s.copy(title = title, artists = listOfNotNull(first), isrc = null),
                primary?.let { s.copy(title = title, artists = listOf(it), isrc = null) },
                alias?.let { s.copy(title = title, artists = listOf(Matcher.searchArtist(it)), isrc = null) },
                s.copy(title = title, artists = emptyList(), isrc = null),
                album?.let { s.copy(title = "$title $it", artists = emptyList(), isrc = null) },
                // A title in another script, in Latin letters: for a catalogue that lists it so and does
                // not find it by the original. What comes back is scored against the source as ever.
                Translit.latin(s.title)?.takeIf { Features.v2 && Translit.foreign(s.title) && !Translit.abjad(s.title) }?.let { t ->
                    s.copy(title = Matcher.searchTitle(t), artists = listOfNotNull(s.artists.firstOrNull()?.let { Translit.latin(it) }?.let { Matcher.searchArtist(it) }), isrc = null)
                },
                // By title only from here: the search by MusicBrainz id was the first one.
            ).map { it.copy(mbids = emptyList()) }
            for (v in variants) {
                if (!tried.add(key(v))) continue
                consider(learned(dst.searchFor(env, v, targetId)))?.let { return it }
            }
            // The piece under another of its names, on a personal server: the source lists it in another
            // language than the library ("Chants Magnetiques, Pt. 4 - Live" for "Magnetic Fields, Part 4",
            // #57). Asked of MusicBrainz by the ISRC, each name keeps the source's subtitle ("- Live").
            // Stricter than a search by the source's own title, never instead of it: only after every one
            // of those found nothing; a name must say the same part as the source; the file must be by
            // the same artist and, where both lengths are known, within a fifth of it; and what comes
            // close but not enough is not offered either.
            val isrc = s.isrcNorm
            if (s.kind.isEmpty() && dst.matchesByMbid && isrc != null) {
                val own = Matcher.normalizeTitle(s.title)
                val sub = Matcher.subtitleOf(s.title)
                val part = Matcher.partNumber(s.title)
                val names = MusicBrainz.otherTitles(env, isrc)
                    .filter { Matcher.normalizeTitle(it) != own && Matcher.partNumber(it) == part }.take(4)
                for (name in names) {
                    val other = s.copy(title = name + sub, isrc = null, mbids = emptyList())
                    if (!tried.add(key(other))) continue
                    val found = dst.searchFor(env, other, targetId).filter { it.id !in exclude }
                    if (found.isNotEmpty()) sawCandidates = true
                    val best = Matcher.bestScored(other.copy(isrc = s.isrc, mbids = s.mbids), found, 0.0, policy) ?: continue
                    val sameArtist = Matcher.artistScore(s.artists, best.track.artists) >= 0.9
                    val sameLength = s.durationMs <= 0 || best.track.durationMs <= 0 ||
                        kotlin.math.abs(s.durationMs - best.track.durationMs) * 5 <= maxOf(s.durationMs, best.track.durationMs)
                    if (best.score >= policy.acceptThreshold && sameArtist && sameLength) return best
                }
            }
            // Last resort, where the service has one: a wider catalogue (YouTube videos for YouTube Music).
            if (s.kind.isEmpty()) consider(dst.searchWide(env, s))?.let { return it }
            return null
        } finally {
            // Not found, but something came close: the review offers it as a one-tap proposal.
            runnerUp?.takeIf { it.score >= HINT_THRESHOLD }?.let { hints[s.id] = it.track }
            if (!sawCandidates) absent += s.id else absent -= s.id
            // A library whose files show no MusicBrainz tag search after search: asking MusicBrainz
            // (a second per track) would only slow the sync down, so it stops after a few.
            if (s.mbids.isNotEmpty() && sawCandidates) {
                if (sawTags) mbidTagged += dst.id
                else mbidBlind.getOrPut(dst.id) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
            }
        }
    }

    private fun suggestionsFor(unmatched: List<Track>): Map<String, Track> =
        unmatched.mapNotNull { t -> hints[t.id]?.let { t.id to it } }.toMap()

    private fun query(t: Track): String = (t.artists.take(2) + t.title).joinToString(" ").lowercase().trim()

    /**
     * Esegue una chiamata al servizio rispettando i blocchi che dichiara ("Retry in N s"): aspetta il
     * tempo detto, visibilmente, e riprova, fino al limite; ogni altro errore passa oltre subito.
     */
    private suspend fun <T> patient(onProgress: (Progress) -> Unit, service: MusicProvider? = null, block: suspend () -> T): T {
        var blockWaits = 0
        var networkRetries = 0
        // A name that does not resolve is rarely a blip: after a few tries the run ends as offline, and
        // the queue (the app's, WorkManager's, the server's retry) starts it again with the connection.
        // So does a personal server that answers at neither of its addresses (off, or the VPN not on).
        var dnsFailures = 0
        while (true) {
            try {
                return block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val asked = declaredWait(e.message)
                when {
                    asked != null && blockWaits < MAX_BLOCK_WAITS -> {
                        blockWaits++
                        env.log("engine", "blocked: ${e.message?.take(160)}; waiting ${asked}s")
                        waitVisible(asked, onProgress)
                    }
                    // Rete assente per un attimo (risveglio programmato, cambio Wi-Fi/dati): non e' il
                    // servizio, si riprova con attese crescenti.
                    // Not when the device knows it is offline: the run stops at once, and starts again
                    // when the connection is back (the app's queue, WorkManager's or the server's retry).
                    (isTransientNetwork(e.message) || NetError.isNetwork(e)) && networkRetries < NETWORK_RETRY_SECONDS.size && !NetError.knownOffline() &&
                        (!givesUpSoon(e) || ++dnsFailures < DNS_ATTEMPTS) -> {
                        val seconds = NETWORK_RETRY_SECONDS[networkRetries++]
                        val attempts = if (givesUpSoon(e)) maxOf(DNS_ATTEMPTS, networkRetries + 1) else NETWORK_RETRY_SECONDS.size + 1
                        env.log("engine", "network hiccup: ${e.message?.take(120)}; retrying in ${seconds}s (attempt ${networkRetries + 1} of $attempts)")
                        val name = service?.displayName.orEmpty()
                        for (s in 1..seconds) {
                            onProgress(Progress(Progress.Step.NETWORK_RETRY, s, seconds, name, networkRetries + 1, attempts))
                            kotlinx.coroutines.delay(1000)
                        }
                    }
                    else -> throw e
                }
            }
        }
    }

    /**
     * Makes the playlist [name] on [dst], once. Making one cannot be asked twice without harm: a
     * reply lost after the service had made it (a timeout) and tried again would leave two. So the
     * playlists there are read first, and before trying again they are read anew: one that was not
     * there, with this name and nothing in it, is the one this run made, and is taken as it is.
     * Where the list cannot be read beforehand the creation is tried again as any other call.
     */
    private suspend fun createOnce(dst: MusicProvider, name: String, description: String, onProgress: (Progress) -> Unit): Playlist {
        val before = try {
            patient(onProgress, dst) { dst.playlists(env) }.mapTo(HashSet()) { it.id }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            env.log("engine", "playlists not read before making one: ${e.message?.take(120)}")
            null
        }
        var asked = false
        return patient(onProgress, dst) {
            if (asked && before != null) {
                dst.playlists(env).firstOrNull { it.id !in before && it.name.trim() == name.trim() && it.trackCount <= 0 }?.let {
                    env.log("engine", "the playlist was made before the reply was lost: taken, not made again")
                    return@patient it
                }
            }
            asked = true
            dst.createPlaylist(env, name, description)
        }
    }

    /** "Artista – Titolo", come nella vista dal vivo della fase di ricerca. */
    private fun Track.live(): String = listOfNotNull(artists.firstOrNull(), title).joinToString(" – ")

    /** The wait the service declared ("retry in N s"), as it is; null if it says none. */
    private fun declaredSeconds(msg: String?): Int? =
        Regex("retry in (\\d+) s", RegexOption.IGNORE_CASE).find(msg ?: "")?.groupValues?.get(1)?.toIntOrNull()

    /** Secondi di attesa dichiarati dal servizio ("Retry in N s"), entro limiti ragionevoli; null se non li dichiara. */
    private fun declaredWait(msg: String?): Int? =
        Regex("retry in (\\d+) s", RegexOption.IGNORE_CASE).find(msg ?: "")?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(5, 1800)

    /** A failure tried again only [DNS_ATTEMPTS] times: a name that does not resolve, a server that answers at neither address. */
    private fun givesUpSoon(e: Throwable): Boolean = isUnresolved(e) || NetError.bothDown(e) != null

    /** The service's name did not resolve (no DNS: the connection is not there yet, or gone). */
    private fun isUnresolved(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth++ < 8) {
            if (t is java.net.UnknownHostException) return true
            val m = t.message.orEmpty()
            if (m.contains("Unable to resolve host", true) || m.contains("UnknownHostException", true) ||
                m.contains("No address associated with hostname", true) || m.contains("Temporary failure in name resolution", true)) return true
            if (t.cause === t) break
            t = t.cause
        }
        return false
    }

    /** Attesa mostrata all'utente secondo per secondo; lo stop la interrompe, la pausa no. */
    private suspend fun waitVisible(seconds: Int, onProgress: (Progress) -> Unit) {
        for (s in 1..seconds) {
            onProgress(Progress(Progress.Step.WAITING, s, seconds))
            kotlinx.coroutines.delay(1000)
        }
    }

    /** A refusal that lasts an hour or more (Apple's web backend: 429 "Request is forbidden"). */
    private fun isLongBlock(msg: String?): Boolean = msg?.contains("Request is forbidden", ignoreCase = true) == true

    /**
     * An add the service refused for the pace of the requests, not for the track: a 429, a quota,
     * "too many requests", "slow down". A 403 alone is not one: on adding it is most often a closed
     * path or a missing scope (issue #34), which stops the run with its answer.
     */
    private fun isAddLimit(e: Exception): Boolean {
        if (e is com.xlollx.songport.model.AddsLimited) return true
        val m = e.message ?: return false
        return m.contains("429") || m.contains("too many", true) || m.contains("rate limit", true) ||
            m.contains("quota", true) || m.contains("slow down", true)
    }

    /** Il servizio sta limitando le richieste (non un errore dell'app). */
    private fun isThrottle(msg: String?): Boolean {
        val m = msg ?: return false
        return m.contains("403") || m.contains("429") || m.contains("too many", true) || m.contains("rate limit", true) ||
            m.contains("refused the request", true)
    }

    /** Applica un piano: aggiunte, rimozioni, cache e report. */
    suspend fun apply(job: SyncJob, plan: SyncPlan, started: Long, reportId: String, onProgress: (Progress) -> Unit = {}): SyncReport {
        val (src, dst) = providers(job)
        val targetId = plan.targetPlaylistId.ifEmpty { throw ProviderException("No target playlist") }
        val unmatched = ArrayList(plan.unmatched)
        val failed = ArrayList<String>()
        val notes = ArrayList(plan.notes)
        val strictYandexMirror = src.serviceId == YandexMusicProvider.SERVICE && job.mirrorRemovals && !job.archive
        if (strictYandexMirror && plan.toRemove.isNotEmpty()) {
            if (plan.searchInterrupted || plan.unmatched.isNotEmpty() || plan.uncertain.isNotEmpty() || plan.ignored > 0 || plan.sourceCount == 0) {
                throw ProviderException("Yandex migration: resolve all source entries before removal")
            }
            // Re-read both lists before any write; never delete based on a stale preview.
            val sourceId = job.source.playlistId ?: throw ProviderException("Missing source")
            val freshSource = withContext(MusicProvider.FreshRead) { src.tracks(env, sourceId) }
            val freshTarget = withContext(MusicProvider.FreshRead) { dst.tracks(env, targetId) }
            if (freshSource.map { it.id } != plan.sourceOrder || freshTarget != plan.yandexTargetSnapshot) {
                throw ProviderException("Yandex migration: library changed; create a new preview")
            }
            onProgress(Progress(Progress.Step.BACKUP))
            val protected = LocalFilesProvider.protectedIds(env)
            LocalFilesProvider.writeBackup(env, src.id, sourceId, freshSource, protected)
            LocalFilesProvider.writeBackup(env, dst.id, targetId, freshTarget, protected)
            notes += "Yandex migration: source and target backed up before removal."
        }

        var added = 0
        val addedList = ArrayList<Track>()
        // Refused by the service as already in the playlist (its listing left them out): present, not added.
        val alreadyThere = ArrayList<Track>()
        // Every addition refused, one by one, from the start (a path the service closed, a scope the
        // sign-in lacks): the service, not the tracks. Adding stops and the run fails with its answer,
        // instead of listing every track as not found (issue #34).
        var addStopped: String? = null
        var singleFails = 0
        // The service limited the requests part way (Deezer's likes: a quota, "too many requests"):
        // adding stops cleanly, the service's reason is logged, and what is left is "not added this
        // time", for the next run. Matched tracks: never counted as not found (2.1.4).
        var limitedWhy: String? = null
        val notAdded = ArrayList<Track>()
        // The internet went away while writing: the run stops where it is. What was added stays; nothing
        // more is written (no removals, no repairs, no reordering) until a run that can read and write again.
        var offline = false
        // Read long ago (a long search in between): another device running the same sync may have
        // added the same tracks meanwhile. One look before writing, only when there is something to
        // add: the service's version where it has one, the whole listing when that changed or is unknown.
        var toAdd = plan.toAdd
        // #95: entries the target's server counts and no longer lists (see plan) go first, the target
        // written anew with what it lists, in its order; this run's additions then follow as ever.
        if (plan.unlistedToRepair > 0) repairUnlisted(job, dst, targetId, plan.unlistedToRepair, notes, onProgress)
        if (toAdd.isNotEmpty() && plan.targetReadAt > 0 && System.currentTimeMillis() - plan.targetReadAt > rereadAfterMs) {
            val unchanged = plan.targetVersion != null && runCatching { dst.playlistVersion(env, targetId) }.getOrNull() == plan.targetVersion
            if (!unchanged) {
                onProgress(Progress(Progress.Step.FETCH_TARGET))
                runCatching { patient(onProgress, dst) { dst.tracks(env, targetId) } }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; env.log("engine", "${job.name}: target not read again before adding: ${it.message?.take(120)}") }
                    .onSuccess { fresh ->
                        keepEntries(dst, targetId, fresh)
                        val ids = fresh.mapTo(HashSet()) { it.id }
                        val index = Matcher.TrackIndex(fresh)
                        val (there, missing) = toAdd.partition { it.id in ids || index.best(it) != null }
                        if (there.isNotEmpty()) {
                            env.log("engine", "${job.name}: ${there.size} ${tracksWord(there.size)} reached ${dst.displayName} while this run was searching (the same sync on another device?), not added again: ${named(there)}")
                            toAdd = missing
                        }
                    }
            }
        }
        if (toAdd.isNotEmpty()) {
            onProgress(Progress(Progress.Step.ADDING, 0, toAdd.size))
            // Verso una playlist un blocco di 50 e' una chiamata sola. Verso i "brani preferiti" ogni
            // brano e' una chiamata a parte: blocchi piccoli, cosi' l'avanzamento si muove ogni pochi
            // brani invece di restare fermo per minuti.
            val chunkSize = if (MusicProvider.isLibrary(targetId) && job.keepOrder) 10 else 50
            var blockWaits = 0
            // I "brani preferiti" mostrano per primo l'ultimo aggiunto: si aggiunge dall'ultimo al primo,
            // cosi' l'ordine dell'origine (il piu' recente in cima) si ritrova uguale nella destinazione.
            val additions = if (MusicProvider.isLibrary(targetId)) toAdd.asReversed() else toAdd
            // Keeping the order, a service that orders by the second of saving (Spotify's liked songs)
            // saves one track at a time; without it, in batches at full speed (MusicProvider.addsInOrder).
            kotlinx.coroutines.withContext(if (job.keepOrder) MusicProvider.OrderedAdds else kotlin.coroutines.EmptyCoroutineContext) {
            for (chunk in additions.chunked(chunkSize)) {
                // Stopped or limited: the rest waits for the next run, not one more request now.
                if (addStopped != null || limitedWhy != null) { notAdded += chunk; continue }
                if (offline) break
                // The internet gone, known to the phone: stop here; what was added stays, nothing is removed.
                if (NetError.knownOffline() && dst.serviceId != LocalFilesProvider.serviceId) { offline = true; break }
                // Cosa si sta aggiungendo adesso, in scheda e nella vista dal vivo, come per la ricerca.
                onProgress(Progress(Progress.Step.ADDING, added + alreadyThere.size, toAdd.size, chunk.first().live()))
                while (true) {
                    try {
                        val present = dst.addTracksReportingPresent(env, targetId, chunk)
                        val (there, fresh) = chunk.partition { it.id in present }
                        added += fresh.size
                        addedList += fresh
                        alreadyThere += there
                        fresh.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), null, SyncState.Outcome.ADDED)) }
                        there.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), it.live(), SyncState.Outcome.CACHED)) }
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Stopped by the system (the worker's time is up, the app closed), not refused by
                        // the service: the run ends here and starts again later. Taken for a failed block
                        // it would be tried track by track, each one listed as not added.
                        throw e
                    } catch (e: com.xlollx.songport.model.TracksRefused) {
                        // The service took the block but for some tracks, which it named: those are not
                        // added, the rest are. Nothing is tried again (the added would go in twice).
                        val (refused, rest) = chunk.partition { it.id in e.refused }
                        val (there, fresh) = rest.partition { it.id in e.present }
                        added += fresh.size
                        addedList += fresh
                        alreadyThere += there
                        fresh.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), null, SyncState.Outcome.ADDED)) }
                        there.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), it.live(), SyncState.Outcome.CACHED)) }
                        refused.forEach { t ->
                            val why = e.refused[t.id].orEmpty()
                            failed += "$t ($why)"
                            SyncState.item(job.id, SyncState.LiveItem(t.live(), why.take(80), SyncState.Outcome.ADD_FAILED))
                        }
                        env.log("engine", "${job.name}: ${dst.displayName} refused ${refused.size} of ${chunk.size} tracks and took the rest")
                        break
                    } catch (e: com.xlollx.songport.model.AddsLimited) {
                        // The service took part of the block and stopped (its limit): what it took is
                        // added, the rest is left for the next run, and nothing more is asked now.
                        val (left, rest) = chunk.partition { it.id in e.notAdded }
                        val (there, fresh) = rest.partition { it.id in e.present }
                        added += fresh.size
                        addedList += fresh
                        alreadyThere += there
                        fresh.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), null, SyncState.Outcome.ADDED)) }
                        there.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), it.live(), SyncState.Outcome.CACHED)) }
                        notAdded += left
                        limitedWhy = e.why
                        break
                    } catch (e: Exception) {
                        // Il servizio ha bloccato l'indirizzo e dice quanto aspettare: si aspetta, come
                        // nella ricerca, invece di dare per falliti brani che sono solo in attesa.
                        val asked = declaredWait(e.message)
                        if (asked != null && blockWaits < MAX_BLOCK_WAITS) {
                            blockWaits++
                            env.log("engine", "${dst.displayName} is blocked while adding: ${e.message?.take(160)}; waiting ${asked}s")
                            waitVisible(asked, onProgress)
                            continue
                        }
                        // No internet: not the tracks' fault, and trying them one by one would only list
                        // each as failed. The run stops here.
                        if (NetError.isOffline(e)) {
                            offline = true
                            env.log("engine", "${job.name}: connection lost while adding to ${dst.displayName} (${describe(e)}): stopped, $added added so far")
                            break
                        }
                        // The service limits the requests (an older connector says so as an error): trying
                        // the block track by track would only hammer it and list each as failed. Stop here.
                        if (isAddLimit(e)) {
                            notAdded += chunk
                            limitedWhy = e.message ?: e.javaClass.simpleName
                            break
                        }
                        // Un blocco fallito (id non piu' valido, ecc.): riprova brano per brano.
                        for ((i, t) in chunk.withIndex()) {
                            if (addStopped != null || offline) break
                            if (limitedWhy != null) { notAdded += chunk.subList(i, chunk.size); break }
                            try {
                                if (t.id in dst.addTracksReportingPresent(env, targetId, listOf(t))) {
                                    alreadyThere += t
                                    SyncState.item(job.id, SyncState.LiveItem(t.live(), t.live(), SyncState.Outcome.CACHED))
                                } else {
                                    added++; addedList += t
                                    SyncState.item(job.id, SyncState.LiveItem(t.live(), null, SyncState.Outcome.ADDED))
                                }
                                singleFails = 0
                            } catch (e2: kotlinx.coroutines.CancellationException) {
                                throw e2
                            } catch (e2: Exception) {
                                if (NetError.isOffline(e2)) {
                                    offline = true
                                    env.log("engine", "${job.name}: connection lost while adding to ${dst.displayName} (${describe(e2)}): stopped, $added added so far")
                                    break
                                }
                                if (e2 is com.xlollx.songport.model.AddsLimited || isAddLimit(e2)) {
                                    notAdded += chunk.subList(i, chunk.size)
                                    limitedWhy = (e2 as? com.xlollx.songport.model.AddsLimited)?.why ?: e2.message ?: e2.javaClass.simpleName
                                    break
                                }
                                failed += "$t (${e2.message})"
                                SyncState.item(job.id, SyncState.LiveItem(t.live(), e2.message?.take(80), SyncState.Outcome.ADD_FAILED))
                                singleFails++
                                if (singleFails >= SYSTEMIC_ADD_FAILURES && added == 0 && alreadyThere.isEmpty()) {
                                    addStopped = e2.message ?: e2.javaClass.simpleName
                                    env.log("engine", "${job.name}: adding stopped, ${dst.displayName} refused the first $singleFails tracks one by one: ${addStopped?.take(300)}")
                                } else if (singleFails >= SYSTEMIC_REFUSALS_AFTER_ADDS) {
                                    // Refused one after another after some went in: the service, not the tracks
                                    // (a session gone mid-run; a few bad ids in a row are not that many). Adding
                                    // stops with its answer as the run's error; what was not tried is left over.
                                    addStopped = e2.message ?: e2.javaClass.simpleName
                                    notAdded += chunk.subList(i + 1, chunk.size)
                                    env.log("engine", "${job.name}: adding stopped, ${dst.displayName} refused $singleFails tracks in a row: ${addStopped?.take(300)}")
                                }
                            }
                        }
                        break
                    }
                }
                onProgress(Progress(Progress.Step.ADDING, added + alreadyThere.size, toAdd.size))
            }
            }
        }
        // #95: what this run added and the target does not show is an id its server no longer has (a
        // saved match from before a rescan, taken by the server as an entry that leads nowhere).
        var newMatches = plan.newMatches
        if (dst.losesIds && addedList.isNotEmpty() && !offline && !MusicProvider.isLibrary(targetId)) {
            val checked = checkAdded(job, src, dst, targetId, addedList, plan.addSources, notes, onProgress)
            if (checked != null) {
                val (lost, refound) = checked
                addedList.removeAll { it.id in lost }
                addedList += refound.values
                added += refound.size - lost.size
                val lostKeys = newMatches.filterValues { it in lost }.keys
                newMatches = newMatches - lostKeys + refound.map { (s, t) -> FileStore.cacheKey(src.id, s.id, side(dst.id, job)) to t.id }
                val foundFor = refound.keys.mapTo(HashSet()) { it.id }
                unmatched += plan.addSources.filterKeys { it in lost }.values.filter { it.id !in foundFor }.distinctBy { it.id }
            }
        }
        if (limitedWhy != null) {
            env.log("engine", "${job.name}: adding stopped, ${dst.displayName} limited the requests: ${limitedWhy?.take(300)}; " +
                "$added added, ${notAdded.size} ${tracksWord(notAdded.size)} left for the next run")
        }
        if (limitedWhy != null && notAdded.isNotEmpty()) notes += str("note_not_added_limited", notAdded.size, dst.displayName)
        if (alreadyThere.isNotEmpty()) {
            store.putPresentUnlisted(dst.id, targetId, alreadyThere.map { it.id })
            env.log("engine", "${job.name}: ${alreadyThere.size} tracks already on ${dst.displayName} but missing from its playlist listing: " +
                alreadyThere.take(20).joinToString("; ") + if (alreadyThere.size > 20) "; …" else "")
        }

        var removed = 0
        var removedList: List<Track> = emptyList()
        var kept: Set<String> = emptySet()
        var removalsAllowed = !strictYandexMirror || (failed.isEmpty() && unmatched.isEmpty() && notAdded.isEmpty() && addStopped == null && limitedWhy == null && addedList.size + alreadyThere.size == toAdd.size)
        if (strictYandexMirror && removalsAllowed && !offline && plan.toRemove.isNotEmpty()) {
            // Successful HTTP responses do not prove the tracks appeared in the account.
            // Re-read the target after adding. If anything is missing or changed outside this run,
            // keep all existing entries and let the user inspect a fresh preview.
            val checked = try {
                val current = withContext(MusicProvider.FreshRead) { dst.tracks(env, targetId) }
                val currentSource = withContext(MusicProvider.FreshRead) {
                    src.tracks(env, job.source.playlistId ?: throw ProviderException("Missing source"))
                }
                currentSource.map { it.id } == plan.sourceOrder &&
                    YandexRemovalSafety.targetVerified(plan.yandexTargetSnapshot.orEmpty(), addedList + alreadyThere, current)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { false }
            removalsAllowed = checked
        }
        if (!removalsAllowed && plan.toRemove.isNotEmpty()) notes += "Yandex migration: removals blocked because additions or the final library check did not complete successfully."
        if (plan.toRemove.isNotEmpty() && !offline && removalsAllowed) {
            onProgress(Progress(Progress.Step.REMOVING, 0, plan.toRemove.size, plan.toRemove.first().live()))
            var blockWaits = 0
            while (true) {
                try {
                    kept = dst.removeTracksReportingKept(env, targetId, plan.toRemove)
                    break
                }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    val asked = declaredWait(e.message)
                    if (asked != null && blockWaits < MAX_BLOCK_WAITS) { blockWaits++; waitVisible(asked, onProgress); continue }
                    // The internet went away: the run stops with what it added, said as such, instead of
                    // failing as a whole. The removals are planned again by the next run, on fresh listings.
                    if (NetError.isOffline(e)) {
                        offline = true
                        env.log("engine", "${job.name}: connection lost while removing from ${dst.displayName} (${describe(e)}): stopped")
                        break
                    }
                    throw e
                }
            }
        }
        if (plan.toRemove.isNotEmpty() && !offline && removalsAllowed) {
            val (stayed, gone) = plan.toRemove.partition { it.id in kept }
            gone.forEach { SyncState.item(job.id, SyncState.LiveItem(it.live(), null, SyncState.Outcome.REMOVED)) }
            removedList = gone
            removed = gone.size
            TargetEntries.drop(entriesKey(dst, targetId), gone, dst.removesSingleEntry)
            if (gone.isNotEmpty()) env.log("engine", "${job.name}: ${gone.size} ${tracksWord(gone.size)} removed from ${dst.displayName}: ${named(gone)}")
            if (stayed.isNotEmpty()) {
                // Still listed after a removal the service answered: counted as nothing removed, and left alone for a while.
                store.putKeptOnRemoval(dst.id, targetId, stayed.map { it.id })
                env.log("engine", "${job.name}: ${dst.displayName} keeps ${stayed.size} ${tracksWord(stayed.size)} that removing does not take away: ${named(stayed)}")
            }
        }
        // The extra copies of tracks the source holds once (see plan): never a reason to fail the run.
        if (plan.duplicates.isNotEmpty() && !offline) {
            try {
                dst.removeTracks(env, targetId, plan.duplicates)
                TargetEntries.drop(entriesKey(dst, targetId), plan.duplicates, dst.removesSingleEntry)
                notes += str("note_duplicates_repaired", plan.duplicates.size)
                env.log("engine", "${job.name}: ${plan.duplicates.size} duplicate ${if (plan.duplicates.size == 1) "copy" else "copies"} removed from ${dst.displayName}: ${named(plan.duplicates)}")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                env.log("engine", "${job.name}: duplicates not removed from ${dst.displayName}: ${e.message?.take(120)}")
            }
        }
        // What this run wrote, for the next one to check against the target's listing.
        store.putLastWrites(job.id, LastWrites(targetId, addedList.map { it.id }.toSet(), removedList.map { it.id }.toSet(), System.currentTimeMillis()))

        // The pair's common state, written again only by a run that read both sides whole, finished
        // its search and was not stopped while adding: anything less leaves the last one in place.
        plan.twoWay?.takeIf { it.complete && addStopped == null && !offline }?.let { tw ->
            val onTarget = addedList.mapTo(HashSet()) { it.id } + alreadyThere.map { it.id }
            val gone = removedList.mapTo(HashSet()) { it.id }
            val now = tw.kept.filter { it.second !in gone } + tw.present.toList() + tw.adding.filterValues { it in onTarget }.toList()
            val srcSide = FileStore.sideKey(job.source.provider, job.source.playlistId)
            val dstSide = FileStore.sideKey(job.target.provider, targetId)
            // Kept in the order the pair first wrote it, whichever half writes now.
            val flipped = store.pairState(job)?.a == dstSide
            val links = if (flipped) now.associate { (s, d) -> d to s } else now.toMap()
            store.putPairState(job, com.xlollx.songport.data.PairState(
                a = if (flipped) dstSide else srcSide, b = if (flipped) srcSide else dstSide, links = links, at = System.currentTimeMillis(),
            ))
            env.log("engine", "${job.name}: two-way state ${if (tw.first) "noted" else "updated"}, ${links.size} ${tracksWord(links.size)} on both sides")
        }

        store.putMatches(newMatches, auto = true)
        // Quanto l'utente ha gia' sistemato dal report provvisorio non deve ricomparire.
        val provisional = store.report(reportId)?.takeIf { it.partial }
        if (provisional != null) {
            val stillOpen = provisional.unmatchedTracks.map { it.id }.toHashSet()
            unmatched.retainAll { it.id in stillOpen }
        }
        // The source's star ratings, on the tracks now on the target: never a reason to fail the run.
        val writer = RatingWriter.of(dst)
        var ratingsSet = 0
        if (job.copyRatings && writer != null && !offline && plan.rated.isNotEmpty()) {
            val adding = plan.toAdd.mapTo(HashSet()) { it.id }
            val onTarget = addedList.mapTo(HashSet()) { it.id } + alreadyThere.map { it.id }
            ratingsSet = copyRatings(job, writer, dst, plan.rated.filter { (_, d) -> d.id !in adding || d.id in onTarget }, notes, onProgress)
        }
        if (!offline && job.keepOrder && !job.archive && com.xlollx.songport.Features.reorderOn(dst) && !MusicProvider.isLibrary(targetId) && plan.sourceOrder.isNotEmpty()) {
            alignOrder(src, dst, targetId, plan.sourceOrder, notes, onProgress)
        }
        val reviews = provisional?.reviewTracks ?: plan.uncertain
        return SyncReport(
            id = reportId, jobId = job.id, jobName = job.name, startedEpoch = started,
            durationMs = System.currentTimeMillis() - started,
            sourceCount = plan.sourceCount, targetCount = plan.targetCount, targetId = plan.targetPlaylistId, added = added, removed = removed,
            // Songs the service refused one by one stay listed here, as they always were; those it
            // limited, or never asked once adding stopped, have their own list (notAdded).
            unmatched = unmatched.map { it.toString() } + failed,
            unmatchedTracks = unmatched,
            ignored = plan.ignored,
            reviewTracks = reviews,
            reviewAsked = reviews.map { it.source.id }.filter { it in plan.reviewAsked },
            removedTracks = removedList,
            // Favourites are added last-first: listed back in the source's order.
            addedTracks = (if (MusicProvider.isLibrary(targetId)) addedList.asReversed() else addedList).take(MAX_LISTED),
            notes = notes,
            error = if (offline) netText(NetError.Kind.OFFLINE) else addStopped?.let { "${dst.displayName}: $it" },
            netError = if (offline) NetError.Kind.OFFLINE.name else null,
            suggestions = suggestionsFor(unmatched),
            absent = unmatched.filter { it.id in absent }.map { it.id },
            heldBack = plan.heldBackRemovals,
            searchInterrupted = plan.searchInterrupted,
            sourceEmpty = plan.sourceCount == 0 && plan.ignored == 0,
            notAdded = notAdded.map { it.toString() },
            ratingsSet = ratingsSet,
        )
    }

    /**
     * Writes [targetId] anew with the entries its server lists (#95): those it counts and no longer
     * lists lead to no song and go. Never a reason to fail the run.
     */
    private suspend fun repairUnlisted(job: SyncJob, dst: MusicProvider, targetId: String, unlisted: Int, notes: MutableList<String>, onProgress: (Progress) -> Unit) {
        try {
            onProgress(Progress(Progress.Step.FETCH_TARGET))
            val listed = patient(onProgress, dst) { dst.tracks(env, targetId) }
            if (!dst.replaceTracks(env, targetId, listed)) return
            keepEntries(dst, targetId, listed)
            notes += str("note_unlisted_repaired", unlisted, dst.displayName)
            env.log("engine", "${job.name}: $unlisted ${if (unlisted == 1) "entry" else "entries"} that led to no song taken out of the target on ${dst.displayName}, ${listed.size} kept")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            env.log("engine", "${job.name}: entries that lead to no song not taken out on ${dst.displayName}: ${e.message?.take(160)}")
        }
    }

    /**
     * The target read again after adding (#95): an added id it does not list is a song its server no
     * longer has. Each such id is forgotten and its source track searched once more; what is found is
     * written with the target's listing in one go (the entries that lead nowhere go), where the
     * server can, else added. Null when every addition is listed; otherwise the lost ids and the
     * tracks found again, by source track. Never a reason to fail the run.
     */
    private suspend fun checkAdded(
        job: SyncJob, src: MusicProvider, dst: MusicProvider, targetId: String, added: List<Track>, sources: Map<String, Track>,
        notes: MutableList<String>, onProgress: (Progress) -> Unit,
    ): Pair<Set<String>, Map<Track, Track>>? {
        try {
            onProgress(Progress(Progress.Step.FETCH_TARGET))
            val listed = patient(onProgress, dst) { dst.tracks(env, targetId) }
            val ids = listed.mapTo(HashSet()) { it.id }
            val unlisted = added.map { it.id }.filterTo(LinkedHashSet()) { it !in ids }
            if (unlisted.isEmpty()) return null
            // Each searched once more: found again under the same id, the song is there (a listing behind
            // the write), not lost; under another id, that one replaces it.
            val lost = LinkedHashSet<String>()
            val refound = LinkedHashMap<Track, Track>()
            for (id in unlisted) {
                val s = sources[id]
                val found = if (s == null) null else runCatching { searchScored(dst, targetId, s, job.policy)?.track }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                if (found?.id == id) continue
                lost += id
                if (s != null && found != null && found.id !in unlisted && found.id !in ids) refound[s] = found
            }
            if (lost.isEmpty()) return null
            env.log("engine", "${job.name}: ${dst.displayName} does not show ${lost.size} of the ${added.size} tracks just added: ids it no longer has (its library was rescanned); searched again")
            store.forgetMatchesTo(dst.id, lost)
            val wrote = refound.isNotEmpty() && (dst.replaceTracks(env, targetId, listed + refound.values) ||
                run { dst.addTracks(env, targetId, refound.values.toList()); true })
            if (wrote) keepEntries(dst, targetId, listed + refound.values)
            notes += str("note_lost_matches", dst.displayName, lost.size)
            env.log("engine", "${job.name}: ${refound.size} of the ${lost.size} found again on ${dst.displayName}" + if (wrote) ", the target written anew" else "")
            return lost to refound
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            env.log("engine", "${job.name}: additions not checked on ${dst.displayName}: ${e.message?.take(160)}")
            return null
        }
    }

    /**
     * [SyncJob.copyRatings]: the source's stars on the target tracks they match ([SyncPlan.rated]). A
     * song's rating is set where it differs from the one the target listed; an album's (the first
     * album rating among the source's songs on it) where it differs from the one the service gives,
     * read once per album. Unrated songs and albums are never touched. A rating the service refuses
     * is noted, never the run's failure; refused from the start several times, the rest is left.
     * Returns how many ratings were set.
     */
    private suspend fun copyRatings(
        job: SyncJob, writer: RatingWriter, dst: MusicProvider, rated: List<Pair<Track, Track>>,
        notes: MutableList<String>, onProgress: (Progress) -> Unit,
    ): Int {
        var set = 0
        var failures = 0
        var why: String? = null
        suspend fun attempt(block: suspend () -> Unit): Boolean {
            if (failures >= SYSTEMIC_ADD_FAILURES && set == 0) { failures++; return false }
            return try {
                patient(onProgress, dst) { block() }
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (why == null) why = e.message ?: e.javaClass.simpleName
                false
            }
        }
        // A target track known only by id (a saved match, not listed or searched this run) has no album
        // id nor rating: asked once, so its album's stars are set now rather than on the next run.
        val asked = HashMap<String, Track?>()
        val rated = rated.map { (s, d) ->
            if (d.albumId != null || (s.rating <= 0 && s.albumRating <= 0)) return@map s to d
            val now = asked.getOrPut(d.id) {
                try { patient(onProgress, dst) { writer.song(env, d.id) } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            }
            s to (now?.let { d.copy(albumId = it.albumId, rating = it.rating) } ?: d)
        }
        val songs = HashSet<String>()
        for ((s, d) in rated) {
            if (s.rating <= 0 || !songs.add(d.id) || s.rating == d.rating) continue
            if (attempt { writer.setSongRating(env, d.id, s.rating) }) set++
        }
        val albums = LinkedHashMap<String, Int>()
        for ((s, d) in rated) if (s.albumRating > 0) d.albumId?.let { albums.putIfAbsent(it, s.albumRating) }
        for ((albumId, stars) in albums) {
            var current = 0
            if (!attempt { current = writer.albumRating(env, albumId) } || current == stars) continue
            if (attempt { writer.setAlbumRating(env, albumId, stars) }) set++
        }
        if (set > 0) env.log("engine", "${job.name}: $set star ${if (set == 1) "rating" else "ratings"} set on ${dst.displayName}")
        if (failures > 0) {
            notes += str("note_ratings_failed", failures, dst.displayName)
            env.log("engine", "${job.name}: $failures star ${if (failures == 1) "rating" else "ratings"} not set on ${dst.displayName}: ${why?.take(200)}")
        }
        return set
    }

    // ------------------------------------------------------------------ revisione abbinamenti

    /** L'abbinamento incerto va bene: resta in cache, sparisce dalla lista da rivedere. */
    fun confirmMatch(reportId: String, review: MatchReview) = confirmMatches(reportId, listOf(review))

    /** [confirmMatch] for several uncertain matches at once. */
    fun confirmMatches(reportId: String, reviews: Collection<MatchReview>) {
        if (reviews.isEmpty()) return
        store.report(reportId)?.let { store.job(it.jobId) }?.let { job ->
            decided(job.source.provider, side(job.target.provider, job), reviews.associate { it.source.id to ReviewDecision(DecisionKind.KEEP, it.chosen.id, System.currentTimeMillis()) })
        }
        dropReviews(reportId, reviews)
    }

    /** Out of the run's to-check list, without saying the match was right. */
    private fun dropReviews(reportId: String, reviews: Collection<MatchReview>) {
        val ids = reviews.map { it.source.id }.toHashSet()
        if (ids.isEmpty()) return
        store.updateReport(reportId) { r -> r.copy(reviewTracks = r.reviewTracks.filter { it.source.id !in ids }) }
    }

    /** The target side of [job]'s cache keys ([FileStore.matchTarget]): the service, with the kind of a library target. */
    private fun side(dstId: String, job: SyncJob) = FileStore.matchTarget(dstId, job.target.playlistId)

    /** The review's choices, by source track id, kept with their time for the user's own server (ReviewDecisions). */
    private fun decided(srcProvider: String, dstProvider: String, choices: Map<String, ReviewDecision>) =
        store.recordDecisions(choices.mapKeys { FileStore.cacheKey(srcProvider, it.key, dstProvider) })

    /**
     * Uncertain matches that are wrong, with no replacement wanted: the chosen tracks leave the
     * target (where its API allows removals) and the source tracks stay out of every future sync
     * to that service, as "Ignore" does for a track that was not found. A target track that another
     * source track still matches stays. Returns how many tracks were taken off the target.
     */
    suspend fun discardMatches(job: SyncJob, reportId: String?, reviews: Collection<MatchReview>): Int {
        if (reviews.isEmpty()) return 0
        val (src, dst) = providers(job)
        val targetId = job.target.playlistId ?: throw ProviderException("No target playlist")
        val leaving = reviews.map { it.source.id }.toHashSet()
        var removed = 0
        if (dst.canRemoveTracks) {
            val wrong = reviews.map { it.chosen.id }.filter { id ->
                store.sourcesMatchedTo(src.id, side(dst.id, job), id).all { it in leaving }
            }.toHashSet()
            if (wrong.isNotEmpty()) removed = removeEntries(dst, targetId, reviews.map { it.chosen }.filter { it.id in wrong }.distinctBy { it.id }).size
        }
        ignoreAll(job, src.id, dst.id, leaving)
        if (reportId != null) dropReviews(reportId, reviews)
        return removed
    }

    /**
     * L'abbinamento era sbagliato: toglie il brano errato dalla destinazione (dove l'API lo
     * permette), aggiunge quello scelto e corregge la cache per le sync future.
     */
    suspend fun replaceMatch(job: SyncJob, reportId: String?, review: MatchReview, chosen: Track) {
        val (src, dst) = providers(job)
        val targetId = job.target.playlistId ?: throw ProviderException("No target playlist")
        if (dst.canRemoveTracks) removeEntries(dst, targetId, listOf(review.chosen))
        dst.addTracks(env, targetId, listOf(chosen))
        wroteTo(dst, targetId)
        store.putMatches(mapOf(FileStore.cacheKey(src.id, review.source.id, side(dst.id, job)) to chosen.id))
        decided(src.id, side(dst.id, job), mapOf(review.source.id to ReviewDecision(DecisionKind.MATCH, chosen.id, System.currentTimeMillis())))
        if (reportId != null) dropReviews(reportId, listOf(review))
    }

    /**
     * The To fix list's "Accept" and "Use this" ([ToFix]): [chosen] is the song for [item], in every
     * sync that lists it. The saved match is written first, in one write, with the track out of
     * those syncs' lists: stopped after that, nothing is lost, each sync adds the song at its next
     * run. Then each target playlist gets it now, once (two syncs writing to one playlist add it
     * once; a playlist that holds it as its uncertain match is left alone, another uncertain match
     * leaves it). A playlist that fails is named in the outcome, never retried here: the next run
     * of its sync compares with what the playlist holds, so nothing is added twice.
     */
    suspend fun fixEverywhere(item: ToFix.Item, chosen: Track): ToFix.Outcome {
        val places = ToFix.settle(store, item, chosen.id)
        return applied(places) { job, dst, targetId, place ->
            if (place.chosen?.id == chosen.id) return@applied
            // The old match leaves the playlist only when no other source track is matched to it (as in ignoreEverywhere).
            val old = place.chosen
            if (old != null && dst.canRemoveTracks && store.sourcesMatchedTo(job.source.provider, side(dst.id, job), old.id).isEmpty()) removeEntries(dst, targetId, listOf(old))
            dst.addTracks(env, targetId, listOf(chosen))
            wroteTo(dst, targetId)
        }
    }

    /**
     * The To fix list's "Ignore this track": [item] is not on the target service, for every sync
     * (written first, as in [fixEverywhere]). An uncertain match then leaves the playlists that
     * hold it, where the service allows removals and no other source track matches it.
     */
    suspend fun ignoreEverywhere(item: ToFix.Item): ToFix.Outcome {
        val places = ToFix.settle(store, item, null)
        return applied(places) { job, dst, targetId, place ->
            val wrong = place.chosen ?: return@applied
            if (!dst.canRemoveTracks || store.sourcesMatchedTo(job.source.provider, side(dst.id, job), wrong.id).isNotEmpty()) return@applied
            removeEntries(dst, targetId, listOf(wrong))
        }
    }

    /** [write] once per target playlist of [places]; the syncs whose playlist could not be written are named. */
    private suspend fun applied(places: List<ToFix.Place>, write: suspend (SyncJob, MusicProvider, String, ToFix.Place) -> Unit): ToFix.Outcome {
        val failed = ArrayList<String>()
        val seen = HashSet<String>()
        for (place in places) {
            val job = store.job(place.jobId) ?: continue
            try {
                val (_, dst) = providers(job)
                val targetId = job.target.playlistId ?: throw ProviderException("No target playlist")
                if (!seen.add(dst.id + "|" + targetId)) continue
                write(job, dst, targetId, place)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                env.log("engine", "${job.name}: to fix, not written now (${e.message?.take(160)}): left to its next run")
                failed += job.name
            }
        }
        return ToFix.Outcome(places.map { it.jobName }.distinct(), failed)
    }

    private fun entriesKey(dst: MusicProvider, targetId: String) = TargetEntries.key(env.dataDir.path, dst.id, targetId)

    /** A listing of the target just read, kept a few minutes for the review ([TargetEntries]). */
    private fun keepEntries(dst: MusicProvider, targetId: String, entries: List<Track>) {
        if (dst.keepsEntryIds && !MusicProvider.isLibrary(targetId)) TargetEntries.put(entriesKey(dst, targetId), entries)
    }

    /**
     * Takes [wanted] off the target, one entry each (the first one listed), where the target holds
     * it; answers the entries removed. A search result has no entry id: the entries the last sync
     * read come first, while the playlist's version says nothing changed since; the others are
     * looked for on the service ([MusicProvider.findEntries]). A kept entry the service refuses (gone
     * meanwhile) means reading the playlist again.
     */
    private suspend fun removeEntries(dst: MusicProvider, targetId: String, wanted: List<Track>): List<Track> {
        val key = entriesKey(dst, targetId)
        val kept = if (dst.keepsEntryIds) validEntries(dst, targetId, key) else null
        val fromKept = wanted.mapNotNull { w -> kept?.firstOrNull { it.id == w.id } }
        val rest = wanted.filter { w -> fromKept.none { it.id == w.id } }
        val present = fromKept + if (rest.isEmpty()) emptyList() else findEntries(dst, targetId, rest, key)
        if (present.isEmpty()) return emptyList()
        if (fromKept.isNotEmpty()) env.log("engine", "${dst.displayName}: ${fromKept.size} of ${wanted.size} entries to remove known from the last read")
        val removed = try {
            dst.removeTracks(env, targetId, present)
            present
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (fromKept.isEmpty()) throw e
            env.log("engine", "${dst.displayName}: removal with the entries read before refused (${e.message?.take(120)}): reading the playlist again")
            TargetEntries.forget(key)
            val again = findEntries(dst, targetId, wanted, key)
            if (again.isNotEmpty()) dst.removeTracks(env, targetId, again)
            again
        }
        TargetEntries.drop(key, removed, dst.removesSingleEntry)
        wroteTo(dst, targetId)
        return removed
    }

    /**
     * While the review is open: reads the target's entries into the few minutes' memory the removals
     * use first, so taking a wrong match off is instant even for a track the run added after its own
     * read. Only for services whose entries keep their id, only when what is kept lacks one of
     * [tracks], one read at a time per playlist. Cancelled with the screen; a failure is only logged.
     */
    suspend fun prefetchEntries(job: SyncJob, tracks: List<Track>) {
        val dst = runCatching { providers(job).second }.getOrNull() ?: return
        val targetId = job.target.playlistId ?: return
        if (tracks.isEmpty() || !dst.keepsEntryIds || !dst.canRemoveTracks || MusicProvider.isLibrary(targetId)) return
        val key = entriesKey(dst, targetId)
        val kept = TargetEntries.get(key)?.first
        if (kept != null && tracks.all { t -> kept.any { it.id == t.id } }) return
        if (!prefetching.add(key)) return
        try {
            val since = TargetEntries.mark(key)
            val version = runCatching { dst.playlistVersion(env, targetId) }.getOrNull()
            val listing = dst.tracks(env, targetId)
            if (TargetEntries.put(key, listing, since)) TargetEntries.setVersion(key, version)
            env.log("engine", "${job.name}: ${listing.size} entries of ${dst.displayName} read ahead for the review")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            env.log("engine", "${job.name}: entries not read ahead for the review: ${e.message?.take(120)}")
        } finally {
            prefetching.remove(key)
        }
    }

    /** The first entry of each of [tracks] the service lists; what it reads on the way is kept. */
    private suspend fun findEntries(dst: MusicProvider, targetId: String, tracks: List<Track>, key: String): List<Track> {
        val ids = tracks.mapTo(HashSet()) { it.id }
        val keep = dst.keepsEntryIds && !MusicProvider.isLibrary(targetId)
        return dst.findEntries(env, targetId, tracks) { if (keep) TargetEntries.merge(key, it) }.filter { it.id in ids }.distinctBy { it.id }
    }

    /** The kept entries, while the playlist's version (where the service has one) is still the one they go with. */
    private suspend fun validEntries(dst: MusicProvider, targetId: String, key: String): List<Track>? {
        val (entries, version) = TargetEntries.get(key) ?: return null
        if (version == null) return entries
        val now = runCatching { dst.playlistVersion(env, targetId) }.getOrNull()
        if (now == version) return entries
        env.log("engine", "${dst.displayName}: the playlist changed since it was read, reading it again")
        TargetEntries.forget(key)
        return null
    }

    /** After the review wrote to the target: the kept entries go with its new version. */
    private suspend fun wroteTo(dst: MusicProvider, targetId: String) {
        val key = entriesKey(dst, targetId)
        val (_, version) = TargetEntries.get(key) ?: return
        if (version == null) return
        val now = runCatching { dst.playlistVersion(env, targetId) }.getOrNull()
        if (now == null) TargetEntries.forget(key) else TargetEntries.setVersion(key, now)
    }

    /** In anteprima non e' stato ancora scritto nulla: basta correggere la cache. */
    fun rematchInPlan(job: SyncJob, review: MatchReview, chosen: Track) {
        val (src, dst) = providers(job)
        store.putMatches(mapOf(FileStore.cacheKey(src.id, review.source.id, side(dst.id, job)) to chosen.id))
    }

    /** Rimette nella destinazione i brani tolti da una sync a specchio. */
    suspend fun restoreRemoved(job: SyncJob, report: SyncReport) {
        val (_, dst) = providers(job)
        val targetId = job.target.playlistId ?: throw ProviderException("No target playlist")
        if (report.removedTracks.isEmpty()) return
        dst.addTracks(env, targetId, report.removedTracks)
        // Put back by the user: not a track the service kept after a removal (see plan()).
        val back = report.removedTracks.map { it.id }.toSet()
        store.lastWrites(job.id)?.let { w -> if (w.removed.any { it in back }) store.putLastWrites(job.id, w.copy(removed = w.removed - back)) }
        store.updateReport(report.id) { r ->
            r.copy(removedTracks = emptyList(), notes = r.notes + str("restored_note", report.removedTracks.size))
        }
    }

    // ------------------------------------------------------------------ risoluzione manuale

    /**
     * Ricerca manuale sulla destinazione per una query libera ("Artista - Titolo", solo titolo, o un link).
     * Con il brano d'origine [source] ogni risultato ha un punteggio di somiglianza (titolo, artista,
     * durata) e una provenienza: il catalogo dei brani, l'album del brano d'origine (una seconda
     * ricerca "artista album", quando l'album e' noto), o il catalogo largo (i video di YouTube), che
     * si interroga solo se i brani non hanno dato nulla di convincente. Le edizioni ripetute di uno
     * stesso brano compaiono una volta sola.
     */
    suspend fun searchOnTarget(job: SyncJob, query: String, source: Track? = null): TargetSearch {
        val (_, dst) = providers(job)
        return searchOn(dst, job.target.playlistId, job.policy, query, source)
    }

    /** The same search on any service [dst], for a playlist [playlistId] (its kind decides what is searched) under [policy]. */
    suspend fun searchOn(dst: MusicProvider, playlistId: String?, policy: MatchPolicy, query: String, source: Track? = null): TargetSearch {
        fun hit(t: Track, kind: TargetSearch.Kind) = TargetSearch.Hit(t, if (source != null) Matcher.score(source, t, policy) else 0.0, kind)
        // A Shazam share names the song but lives on no service: search for what it names.
        if (ShazamShare.isShazam(query)) ShazamShare.track(query)?.let { return searchOn(dst, playlistId, policy, ShazamShare.query(it), source) }
        // A TikTok video: the song its page names. The creator's own sound names none.
        if (TikTokShare.isTikTok(query)) {
            return when (val sound = TikTokShare.sound(query)) {
                is TikTokShare.Sound.Song -> searchOn(dst, playlistId, policy, TikTokShare.query(sound.track), source ?: sound.track)
                is TikTokShare.Sound.Original -> throw ProviderException(str("tiktok_original_sound"))
                TikTokShare.Sound.Unknown -> throw ProviderException(str("tiktok_unreadable"))
            }
        }
        // Il link del brano incollato: si aggiunge quello, letto dal servizio quando possibile. I link
        // brevi delle app (amzn.eu, spotify.link...) si seguono fino all'indirizzo vero.
        val kind = source?.kind?.ifEmpty { null } ?: MusicProvider.libraryKind(playlistId).orEmpty()
        (TrackLinks.parse(query) ?: resolveShortLink(query)?.let { TrackLinks.parse(it) })?.let { ref0 ->
            // A song's link on an album or artist row (saved albums, followed artists): the song is
            // not what goes there, its album or its artist is. They are looked up by name on the
            // target; adding the song's own id as an album failed on the service (YouTube Music: 400).
            if (kind == Track.KIND_ALBUM || kind == Track.KIND_ARTIST) {
                val song = (if (TrackLinks.matches(ref0.service, dst.serviceId)) runCatching { dst.track(env, ref0.trackId) }.getOrNull() else null)
                    ?: TrackLookup.describe(ref0, query)
                    ?: throw ProviderException(str("link_song_not_album", dst.label(env)))
                val wanted = if (kind == Track.KIND_ARTIST) Track(id = "", title = song.artists.firstOrNull().orEmpty(), kind = kind)
                    else Track(id = "", title = song.album.ifBlank { song.title }, artists = song.artists.take(1), kind = kind)
                if (wanted.title.isBlank()) throw ProviderException(str("link_song_not_album", dst.label(env)))
                val found = runCatching { dst.searchFor(env, wanted, playlistId) }.getOrDefault(emptyList())
                if (found.isEmpty()) throw ProviderException(str("link_song_not_album", dst.label(env)))
                return TargetSearch(dedupe(found).map { hit(it, TargetSearch.Kind.SONG) })
            }
            // A link from another service: song.link knows the same recording on the target service.
            val ref = if (TrackLinks.matches(ref0.service, dst.serviceId)) ref0
                else TrackLinks.viaOdesli(query, dst.serviceId)
                    ?: throw ProviderException(str("link_other_service", dst.label(env)))
            val t = runCatching { dst.track(env, ref.trackId) }.getOrNull()
            return TargetSearch(listOf(hit(t ?: dst.rehydrate(Track(id = ref.trackId, title = str("link_track_unknown"), album = ref.trackId)), TargetSearch.Kind.SONG)))
        }
        // An artist is searched by name alone: "Artist - Title" splitting would cut a name with a dash.
        val (artists, title) = if (kind == Track.KIND_ARTIST) emptyList<String>() to query.trim() else PlaylistFiles.splitArtistTitle(query)
        var songs = dst.searchFor(env, Track(id = "", title = title, artists = artists, kind = kind), playlistId)
        // "Artista - Titolo" senza un candidato convincente: il solo titolo a volte lo trova.
        fun convincing() = source == null || Matcher.bestScored(source, songs, policy = policy) != null
        if (artists.isNotEmpty() && (songs.isEmpty() || !convincing())) {
            songs = (songs + dst.searchFor(env, Track(id = "", title = title, kind = kind), playlistId)).distinctBy { it.id }
        }
        val hits = ArrayList<TargetSearch.Hit>()
        val seen = HashSet<String>()
        fun add(tracks: List<Track>, kind: TargetSearch.Kind) = dedupe(tracks).filter { seen.add(it.id) }.forEach { hits += hit(it, kind) }
        var album: String? = null
        var albumFound: Boolean? = null
        if (source != null && kind.isEmpty()) {
            source.album.trim().takeIf { it.isNotEmpty() }?.let { name ->
                val byAlbum = runCatching { dst.searchFor(env, Track(id = "", title = name, artists = source.artists.take(1)), playlistId) }.getOrDefault(emptyList())
                // Un servizio che non riporta l'album nei risultati non permette di dire se il disco c'e'.
                if ((byAlbum + songs).any { it.album.isNotBlank() }) {
                    val wanted = Matcher.normalizeTitle(name)
                    val ofAlbum = (byAlbum + songs).filter {
                        it.album.isNotBlank() && Matcher.similarity(Matcher.normalizeTitle(it.album), wanted) >= 0.8 &&
                            (source.artists.isEmpty() || Matcher.artistScore(source.artists, it.artists) >= 0.7)
                    }
                    album = name
                    albumFound = ofAlbum.isNotEmpty()
                    add(ofAlbum, TargetSearch.Kind.ALBUM)
                }
            }
        }
        add(songs, TargetSearch.Kind.SONG)
        if (source != null && kind.isEmpty() && !convincing()) {
            val wide = runCatching { dst.searchWide(env, source.copy(title = title, artists = artists.ifEmpty { source.artists })) }.getOrDefault(emptyList())
            add(wide, TargetSearch.Kind.VIDEO)
        }
        return TargetSearch(if (source != null) hits.sortedByDescending { it.score } else hits, album, albumFound)
    }

    /** Segue i redirect di un link breve condiviso da un'app musicale; null se non e' uno di quelli. */
    private suspend fun resolveShortLink(text: String): String? {
        val url = Regex("""https?://\S+""").find(text)?.value ?: return null
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return null
        if (host !in SHORT_LINK_HOSTS) return null
        return withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                // The app says what it is ("Trackhop/<version>"), never a browser.
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", com.xlollx.songport.ai.ArtistMixSource.userAgent).build()
                com.xlollx.songport.net.Http.client.newCall(req).execute().use { it.request.url.toString() }
            }.getOrNull()
        }
    }

    /** Una riga per titolo e artisti: le edizioni ripetute di uno stesso brano non aiutano a scegliere. */
    private fun dedupe(tracks: List<Track>): List<Track> {
        val seen = HashSet<String>()
        return tracks.filter { seen.add(Matcher.normalizeTitle(it.title) + "|" + it.artists.map { a -> Matcher.normalizeArtist(a) }.sorted().joinToString(",")) }
    }

    /**
     * L'utente ha scelto a mano il brano giusto: lo aggiunge alla destinazione, lo mette in cache
     * (cosi' le sync future lo riconoscono) e lo toglie dai non trovati del report.
     */
    suspend fun resolveManually(job: SyncJob, reportId: String, sourceTrack: Track, chosen: Track) {
        val (src, dst) = providers(job)
        val targetId = job.target.playlistId ?: throw ProviderException("No target playlist")
        dst.addTracks(env, targetId, listOf(chosen))
        store.putMatches(mapOf(FileStore.cacheKey(src.id, sourceTrack.id, side(dst.id, job)) to chosen.id))
        decided(src.id, side(dst.id, job), mapOf(sourceTrack.id to ReviewDecision(DecisionKind.MATCH, chosen.id, System.currentTimeMillis())))
        dropUnmatched(reportId, sourceTrack)
    }

    /**
     * L'utente non vuole piu' vedere questo brano: e' assente dalla destinazione, e lo resta per ogni
     * sync verso quel servizio, non solo per questa (come gli abbinamenti scelti a mano).
     */
    fun ignore(job: SyncJob, reportId: String, sourceTrack: Track) = ignore(job, reportId, listOf(sourceTrack))

    /** [ignore] for several tracks that were not found, at once. */
    fun ignore(job: SyncJob, reportId: String, sourceTracks: Collection<Track>) {
        if (sourceTracks.isEmpty()) return
        val ids = sourceTracks.map { it.id }.toHashSet()
        val (src, dst) = runCatching { providers(job) }.getOrNull() ?: (null to null)
        ignoreAll(job, src?.id, dst?.id, ids)
        dropUnmatched(reportId, sourceTracks)
    }

    /** Out of every future sync of [job] (and, with the services known, of every sync between them). */
    private fun ignoreAll(job: SyncJob, srcId: String?, dstId: String?, ids: Set<String>) {
        // The job as stored now: the caller's copy may be older than another change.
        val current = store.job(job.id) ?: job
        store.upsertJob(current.copy(ignoredSourceIds = (current.ignoredSourceIds + ids).distinct()))
        if (srcId != null && dstId != null) store.putIgnored(srcId, ids, side(dstId, job))
        val now = System.currentTimeMillis()
        decided(srcId ?: job.source.provider, side(dstId ?: job.target.provider, job), ids.associateWith { ReviewDecision(DecisionKind.IGNORE, null, now) })
    }

    private fun dropUnmatched(reportId: String, tracks: Collection<Track>) {
        val ids = tracks.map { it.id }.toHashSet()
        val names = tracks.map { it.toString() }.toHashSet()
        store.updateReport(reportId) { r ->
            r.copy(
                unmatchedTracks = r.unmatchedTracks.filter { it.id !in ids },
                unmatched = r.unmatched.filter { it !in names },
                suggestions = r.suggestions - ids,
            )
        }
    }

    private fun dropUnmatched(reportId: String, track: Track) = dropUnmatched(reportId, listOf(track))
}
