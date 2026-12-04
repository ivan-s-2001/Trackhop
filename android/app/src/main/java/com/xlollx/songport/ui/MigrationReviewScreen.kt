package com.xlollx.songport.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xlollx.songport.R
import com.xlollx.songport.model.SyncJob
import com.xlollx.songport.model.SyncPlan
import com.xlollx.songport.platform.AndroidEnv
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.sync.MigrationSnapshot
import com.xlollx.songport.sync.Scheduler
import com.xlollx.songport.sync.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Android review of new additive jobs. Destructive replacement is not offered here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MigrationReviewScreen(jobs: List<SyncJob>, onClose: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val env = remember { AndroidEnv.of(ctx) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val srcId = jobs.firstOrNull()?.source?.provider.orEmpty()
    val dstId = jobs.firstOrNull()?.target?.provider.orEmpty()
    val source = Providers.byId(srcId)
    val target = Providers.byId(dstId)
    val sourceSession = remember(jobs) { env.tokens.get(srcId) }
    val targetSession = remember(jobs) { env.tokens.get(dstId) }
    fun unchanged() = sourceSession != null && targetSession != null &&
        env.tokens.get(srcId) == sourceSession && env.tokens.get(dstId) == targetSession
    var plans by remember(jobs) { mutableStateOf<List<Pair<SyncJob, SyncPlan>>>(emptyList()) }
    var progress by remember(jobs) { mutableStateOf("") }
    var error by remember(jobs) { mutableStateOf<String?>(null) }
    var backup by remember(jobs) { mutableStateOf<File?>(null) }
    var busy by remember(jobs) { mutableStateOf(true) }
    var attempt by remember(jobs) { mutableStateOf(0) }
    var confirmed by remember(jobs) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val saved = backup
        if (uri != null && saved != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = ctx.contentResolver.openOutputStream(uri) ?: error("Cannot open destination")
                    output.use { out -> saved.inputStream().use { it.copyTo(out) } }
                }
                snackbar.showSnackbar(ctx.getString(R.string.migration_backup_exported))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { snackbar.showSnackbar(ctx.getString(R.string.migration_backup_error)) }
        }
    }
    ScreenBackHandler(onClose)
    LaunchedEffect(jobs, attempt) {
        busy = true; error = null; plans = emptyList(); backup = null; confirmed = false
        try {
            require(jobs.isNotEmpty() && source != null && target != null && unchanged())
            require(jobs.all { !it.mirrorRemovals && it.schedule == com.xlollx.songport.model.Schedule.MANUAL && it.source.provider == srcId && it.target.provider == dstId })
            for ((index, job) in jobs.withIndex()) {
                progress = "${index + 1}/${jobs.size}: ${job.name}"
                val plan = withContext(Dispatchers.IO) { SyncEngine(env).plan(job, createTarget = false, interactive = true) }
                if (!unchanged()) error("Account session changed. Reopen the transfer.")
                if (plan.toRemove.isNotEmpty() || plan.searchInterrupted) error("Incomplete or unsafe preview: ${job.name}")
                plans = plans + (job to plan)
            }
            progress = ctx.getString(R.string.migration_backup_working)
            val saved = withContext(Dispatchers.IO) { MigrationSnapshot.capture(env, source, target) }
            if (!unchanged()) error("Account session changed. Reopen the transfer.")
            backup = saved
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: ctx.getString(R.string.migration_backup_error) }
        finally { busy = false }
    }
    val canRun = !busy && error == null && backup != null && plans.size == jobs.size && jobs.size <= 150
    val totals = plans.map { it.second }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.migration_preview_all)) },
            navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.nav_back)) } })
    }, snackbarHost = { SnackbarHost(snackbar) }, bottomBar = {
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (backup != null) OutlinedButton(onClick = { backup?.let { export.launch(it.name) } }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.migration_export_backup))
                }
                if (canRun) Row {
                    Checkbox(checked = confirmed, onCheckedChange = { confirmed = it })
                    Text(stringResource(R.string.migration_run_confirm), modifier = Modifier.padding(top = 12.dp))
                }
                if (jobs.size > 150) Text(stringResource(R.string.migration_batch_limit), color = MaterialTheme.colorScheme.error)
                Button(enabled = canRun && confirmed, modifier = Modifier.fillMaxWidth(), onClick = {
                    if (!unchanged() || env.store.data.jobs.any { old -> jobs.any { j ->
                            old.source.provider == srcId && old.target.provider == dstId && old.source.playlistId == j.source.playlistId
                        } }) {
                        error = ctx.getString(R.string.migration_changed)
                    } else {
                        // New manual additive jobs only; no confirmation for deletion is ever issued here.
                        env.store.update { d -> d.copy(jobs = d.jobs + jobs) }
                        env.store.flush()
                        Scheduler.runInSequence(ctx, jobs.map { it.id })
                        onDone()
                    }
                }) { Text(stringResource(R.string.migration_run_batch)) }
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(stringResource(R.string.migration_review_totals, totals.sumOf { it.toAdd.size }, totals.sumOf { it.alreadyPresent }, totals.sumOf { it.unmatched.size + it.uncertain.size }), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.migration_add_only), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    Text(progress)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error); TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.migration_retry)) } }
                if (backup != null) Text(stringResource(R.string.migration_backup_saved))
            }
            items(plans, key = { it.first.id }) { (job, plan) ->
                var expanded by remember { mutableStateOf(false) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(job.name, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.migration_review_totals, plan.toAdd.size, plan.alreadyPresent, plan.unmatched.size + plan.uncertain.size))
                        TextButton(onClick = { expanded = !expanded }) { Text(stringResource(if (expanded) R.string.migration_hide_details else R.string.migration_show_details)) }
                        if (expanded) {
                            (plan.unmatched + plan.uncertain.map { it.source }).take(100).forEach { track ->
                                Text("${track.artistLine} — ${track.title}", style = MaterialTheme.typography.bodySmall)
                            }
                            plan.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        }
    }
}
