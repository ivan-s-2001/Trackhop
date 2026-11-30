package com.xlollx.songport.ui

import android.content.Intent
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.xlollx.songport.R
import com.xlollx.songport.auth.ServerLoginActivity
import com.xlollx.songport.data.Store
import com.xlollx.songport.providers.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MigrationConnectScreen(onClose: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val store = remember { Store.get(ctx) }
    val services = listOf(YandexMusicProvider.SERVICE, "spotify_bridge", "ytm")
    var revision by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var accounts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val providers = services.mapNotNull { Providers.byId(it) }
    LifecycleResumeEffect(Unit) { revision++; onPauseOrDispose { } }
    LaunchedEffect(revision) {
        busy = true
        try {
            accounts = withContext(Dispatchers.IO) {
                Providers.connectors().filter { it.serviceId in services }.mapNotNull { p ->
                    runCatching { if (p.isConnected(ctx)) p.serviceId to (p.accountName(ctx) ?: p.displayName) else null }.getOrNull()
                }.toMap()
            }
        } finally { busy = false }
    }
    val ready = YandexMusicProvider.SERVICE in accounts && services.drop(1).any { it in accounts }
    ScreenBackHandler(onClose)
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.migration_connect_accounts)) },
            navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.nav_back)) } })
    }, bottomBar = {
        Surface(tonalElevation = 3.dp) {
            Button(enabled = ready && !busy, onClick = onDone, modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                Text(stringResource(R.string.migration_continue))
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(stringResource(R.string.migration_connect_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            items(providers, key = { it.id }) { provider ->
                val account = accounts[provider.serviceId]
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(provider.displayName, style = MaterialTheme.typography.titleMedium)
                        Text(if (account != null) stringResource(R.string.migration_connected_as, account) else stringResource(R.string.migration_not_connected),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (account == null) Button(enabled = !busy, onClick = {
                            store.updateSettings { s -> s.copy(connectors = (s.connectors + provider.id).distinct(), connectorsInit = true) }
                            store.flush()
                            if (provider is YandexMusicProvider) {
                                ctx.startActivity(Intent(ctx, ServerLoginActivity::class.java)
                                    .putExtra(ServerLoginActivity.EXTRA_PROVIDER, provider.id)
                                    .putExtra(ServerLoginActivity.EXTRA_RETURN_TO_CALLER, true))
                            } else provider.startAuth(ctx)
                        }) { Text(stringResource(R.string.migration_connect_now)) }
                    }
                }
            }
            item {
                TextButton(enabled = !busy, onClick = { revision++ }) { Text(stringResource(R.string.migration_refresh_accounts)) }
            }
        }
    }
}
