package com.xlollx.songport.ui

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
import com.xlollx.songport.platform.AndroidEnv
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.sync.MigrationRestore
import com.xlollx.songport.sync.MigrationSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MigrationRestoreScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val env = remember { AndroidEnv.of(ctx) }
    val scope = rememberCoroutineScope()
    val files = remember { MigrationRestore.files(env) }
    var snapshot by remember { mutableStateOf<MigrationSnapshot.Snapshot?>(null) }
    var filename by remember { mutableStateOf("") }
    var targetId by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var plan by remember { mutableStateOf<MigrationRestore.Plan?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<List<String>?>(null) }
    val close: () -> Unit = { if (!busy) onClose() }
    ScreenBackHandler(close)

    fun open(file: File) {
        busy = true; failure = null; result = null; plan = null; confirmed = false; snapshot = null
        scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { MigrationRestore.read(file) }
                filename = file.name
                snapshot = value
                selected = value.destination.sections.map { it.playlist.id }.toSet()
                targetId = ""
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.message ?: ctx.getString(R.string.migration_backup_error) }
            finally { busy = false }
        }
    }
    val library = snapshot?.destination
    val targets = Providers.connectors().filter { p ->
        MigrationRestore.supports(p) && p.isConnected(env) && p.serviceId == library?.provider?.substringBefore('@')
    }
    val target = targets.firstOrNull { it.id == targetId }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.migration_restore)) },
            navigationIcon = { IconButton(enabled = !busy, onClick = close) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.nav_back))
            } })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(stringResource(R.string.migration_restore_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(progress) }
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            if (library == null) {
                if (files.isEmpty()) item { Text(stringResource(R.string.migration_restore_empty)) }
                items(files, key = { it.name }) { file ->
                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { open(file) }) { Text(file.name) }
                }
            } else {
                item {
                    Text(filename, style = MaterialTheme.typography.labelMedium)
                    Text(library.accountName ?: library.provider)
                    TextButton(enabled = !busy, onClick = { snapshot = null; plan = null; result = null; confirmed = false }) {
                        Text(stringResource(R.string.migration_restore_choose))
                    }
                }
                if (result != null) {
                    item { Text(stringResource(R.string.migration_restore_complete), style = MaterialTheme.typography.titleMedium) }
                    items(result.orEmpty()) { Text(it) }
                } else if (plan == null) {
                    item {
                        Text(stringResource(R.string.migration_restore_target), style = MaterialTheme.typography.titleMedium)
                        if (targets.isEmpty()) Text(stringResource(R.string.migration_restore_connect))
                    }
                    items(targets, key = { it.id }) { p ->
                        Row {
                            RadioButton(selected = p.id == targetId, enabled = !busy, onClick = { targetId = p.id })
                            Text(p.accountName(env) ?: p.displayName, Modifier.padding(top = 12.dp))
                        }
                    }
                    items(library.sections, key = { it.playlist.id }) { section ->
                        Row {
                            Checkbox(checked = section.playlist.id in selected, enabled = !busy, onCheckedChange = {
                                selected = if (it) selected + section.playlist.id else selected - section.playlist.id
                            })
                            Text("${section.playlist.name} · ${section.tracks.size}", Modifier.padding(top = 12.dp))
                        }
                    }
                    item {
                        Button(enabled = target != null && selected.isNotEmpty() && !busy, onClick = {
                            val chosen = target ?: return@Button
                            busy = true; failure = null; confirmed = false
                            progress = ctx.getString(R.string.migration_preview_all)
                            scope.launch {
                                try {
                                    plan = withContext(Dispatchers.IO) { MigrationRestore.prepare(env, library, chosen, selected) }
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { failure = e.message ?: ctx.getString(R.string.migration_backup_error) }
                                finally { busy = false }
                            }
                        }) { Text(stringResource(R.string.migration_preview_all)) }
                    }
                } else {
                    val reviewed = plan
                    if (reviewed != null) {
                        items(reviewed.entries, key = { it.section.playlist.id }) { entry ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(entry.section.playlist.name)
                                    Text(stringResource(R.string.migration_restore_count, entry.tracks.size),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (entry.createCopy) Text(stringResource(R.string.migration_restore_copy))
                                }
                            }
                        }
                        items(reviewed.skipped) { Text(stringResource(R.string.migration_restore_skipped, it), color = MaterialTheme.colorScheme.error) }
                        item {
                            Row {
                                Checkbox(checked = confirmed, enabled = !busy, onCheckedChange = { confirmed = it })
                                Text(stringResource(R.string.migration_restore_confirm), Modifier.padding(top = 12.dp))
                            }
                            Button(enabled = confirmed && !busy && reviewed.entries.isNotEmpty() && target != null, onClick = {
                                val chosen = target ?: return@Button
                                busy = true; confirmed = false; failure = null
                                // Consume the preview; a partial failure must be reviewed again.
                                plan = null
                                scope.launch {
                                    try {
                                        result = withContext(Dispatchers.IO) { MigrationRestore.apply(env, chosen, reviewed) { progress = it } }
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { failure = e.message ?: ctx.getString(R.string.migration_backup_error) }
                                    finally { busy = false }
                                }
                            }) { Text(stringResource(R.string.migration_restore)) }
                            TextButton(enabled = !busy, onClick = { plan = null; confirmed = false }) { Text(stringResource(R.string.migration_retry)) }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
