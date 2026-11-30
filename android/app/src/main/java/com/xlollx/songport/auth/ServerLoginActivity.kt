package com.xlollx.songport.auth

import com.xlollx.songport.ui.userMessage
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.xlollx.songport.providers.*
import android.content.Intent
import com.xlollx.songport.ui.FitDialog
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.xlollx.songport.MainActivity
import com.xlollx.songport.R
import com.xlollx.songport.providers.CredentialsProvider
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.ui.AppTheme
import kotlinx.coroutines.launch

/**
 * Accesso ai servizi "a credenziali": server personali (indirizzo + utente + password o token)
 * e sorgenti che chiedono solo il nome utente. Le credenziali vengono verificate con una
 * chiamata reale prima di essere salvate, cifrate, nel telefono.
 */
class ServerLoginActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.xlollx.songport.ui.AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val provider = intent.getStringExtra(EXTRA_PROVIDER)?.let { Providers.byId(it) as? CredentialsProvider }
        if (provider == null) { finish(); return }
        setContent { AppTheme { LoginForm(provider) { message -> finishWith(message) } } }
    }

    private fun finishWith(message: String) {
        if (intent.getBooleanExtra(EXTRA_RETURN_TO_CALLER, false)) {
            com.xlollx.songport.ui.Connections.invalidate()
            if (message.isNotBlank()) AuthEvents.post(message)
            finish()
            return
        }
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                // Back without signing in says nothing (an empty message showed as an empty banner).
                if (message.isNotBlank()) putExtra(MainActivity.EXTRA_MESSAGE, message)
                putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_ACCOUNTS)
            }
        )
        finish()
    }

    companion object {
        const val EXTRA_PROVIDER = "provider"
        const val EXTRA_RETURN_TO_CALLER = "return_to_caller"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoginForm(provider: CredentialsProvider, onDone: (String) -> Unit) {
    val form = provider.loginForm
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // What was typed survives a rotation; the password in memory only, never in the saved state.
    var url by rememberSaveable { mutableStateOf("") }
    // A second address, used when the first does not answer (2.2): home and away from home.
    var away by rememberSaveable { mutableStateOf(runCatching { provider.awayAddress(com.xlollx.songport.platform.AndroidEnv.of(ctx)) }.getOrNull().orEmpty()) }
    var user by rememberSaveable { mutableStateOf("") }
    var secret by com.xlollx.songport.ui.rememberUnsavedSecret("login:" + provider.id) { "" }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Jellyfin Quick Connect (#45): the code to approve on a signed-in device, while waiting.
    var qcCode by remember { mutableStateOf<String?>(null) }
    var qcJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val jellyfin = (provider as? JellyfinProvider)?.takeIf { it.supportsQuickConnect }
    val yandex = provider as? YandexMusicProvider
    val yandexEnv = remember(ctx) { com.xlollx.songport.platform.AndroidEnv.of(ctx) }
    var configuredYandex by remember(yandex, yandexEnv) { mutableStateOf(yandex?.configuredDeviceClient(yandexEnv)) }
    var rememberYandexClient by rememberSaveable { mutableStateOf(true) }
    var yandexAdvanced by rememberSaveable { mutableStateOf(false) }
    var yandexBrowser by remember { mutableStateOf(false) }
    var yaClient by rememberSaveable { mutableStateOf("") }
    var yaSecret by com.xlollx.songport.ui.rememberUnsavedSecret("yandex-client:" + provider.id) { "" }
    var yaCode by remember { mutableStateOf<String?>(null) }
    var yaVerificationUrl by remember { mutableStateOf(YandexMusicProvider.DEVICE_URL) }
    var yaJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Last.fm with the password needs a key and its shared secret: asked here when the build has none.
    val lastfm = provider.serviceId == LastFmProvider.SERVICE
    val keyMissing = remember { lastfm && !com.xlollx.songport.ui.LastFmKey.complete(ctx) }
    var lfKey by rememberSaveable { mutableStateOf(if (lastfm) com.xlollx.songport.ui.LastFmKey.savedKey(ctx) else "") }
    var lfSecret by com.xlollx.songport.ui.rememberUnsavedSecret("login-lastfm:" + provider.id) { if (lastfm) com.xlollx.songport.ui.LastFmKey.savedSecret(ctx) else "" }
    val askKey = keyMissing && secret.isNotBlank()
    // OpenSubsonic: an API key in place of the user and password, when the user picks it.
    var apiKeyMode by rememberSaveable { mutableStateOf(false) }
    val byKey = form.offersApiKey && apiKeyMode

    Scaffold(
        // The form ends above the keyboard, so the field being typed in scrolls into view (a phone on its side above all).
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.login_title, provider.displayName)) },
                navigationIcon = { IconButton(onClick = { onDone("") }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.nav_back)) } },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(form.hintRes), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.login_trust_server), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (form.offersApiKey) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = !apiKeyMode, enabled = !busy, onClick = { apiKeyMode = false; error = null },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text(stringResource(R.string.login_password), maxLines = 1) }
                    SegmentedButton(
                        selected = apiKeyMode, enabled = !busy, onClick = { apiKeyMode = true; error = null },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text(stringResource(R.string.login_apikey), maxLines = 1) }
                }
                if (apiKeyMode) Text(stringResource(R.string.login_apikey_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (form.needsUrl) OutlinedTextField(
                value = url, onValueChange = { url = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.login_url)) }, placeholder = { Text("https://…") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
            )
            if (form.needsUrl && provider.offersSecondAddress) OutlinedTextField(
                value = away, onValueChange = { away = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.login_url_away)) }, placeholder = { Text("https://…") },
                supportingText = { Text(stringResource(R.string.login_url_away_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
            )
            if (form.needsUser && !byKey) OutlinedTextField(
                value = user, onValueChange = { user = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.login_user)) }, modifier = Modifier.fillMaxWidth(),
            )
            if (yandex != null) {
                Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { yandexBrowser = true; error = null }) { Text(stringResource(R.string.yandex_browser_login)) }
                Text(stringResource(R.string.yandex_browser_hint), style = MaterialTheme.typography.bodySmall)
                if (!yandexAdvanced) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            if (yandex == null || yandexAdvanced) {
            if (form.needsSecret) OutlinedTextField(
                value = secret, onValueChange = { secret = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(if (byKey) stringResource(R.string.login_apikey) else stringResource(form.secretLabelRes)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
            )
            if (askKey) com.xlollx.songport.ui.LastFmKeyCard(lfKey, { lfKey = it; error = null }, lfSecret, { lfSecret = it; error = null }, enabled = !busy)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(
                enabled = !busy && (!form.needsUrl || url.isNotBlank()) && (byKey || !form.needsUser || form.userOptional || user.isNotBlank()) && (!form.needsSecret || (form.secretOptional && !byKey) || secret.isNotBlank()) &&
                    (!askKey || (lfKey.isNotBlank() && lfSecret.isNotBlank())),
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            if (askKey) com.xlollx.songport.ui.LastFmKey.save(ctx, lfKey, lfSecret)
                            if (form.needsUrl && provider.offersSecondAddress)
                                provider.loginWithAddresses(com.xlollx.songport.platform.AndroidEnv.of(ctx), url, away, user, secret, apiKey = if (byKey) secret else null)
                            else if (byKey) provider.loginWithApiKey(com.xlollx.songport.platform.AndroidEnv.of(ctx), url, secret)
                            else provider.login(ctx, url, user, secret)
                            onDone(ctx.getString(R.string.auth_done, provider.displayName))
                        } catch (e: Exception) {
                            error = e.userMessage(ctx)
                            busy = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) { CircularProgressIndicator(Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.login_checking)) }
                else Text(stringResource(R.string.login_submit))
            }
            }
            if (yandex != null) {
                if (yandexAdvanced && configuredYandex == null) Text(stringResource(R.string.yandex_client_missing), style = MaterialTheme.typography.bodySmall)
                if (configuredYandex == null && yandexAdvanced) {
                Text(stringResource(R.string.yandex_device_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = yaClient, onValueChange = { yaClient = it; error = null }, singleLine = true, enabled = !busy,
                    label = { Text("OAuth Client ID") }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = yaSecret, onValueChange = { yaSecret = it; error = null }, singleLine = true, enabled = !busy,
                    label = { Text("OAuth Client Secret") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked = rememberYandexClient, onCheckedChange = { rememberYandexClient = it }, enabled = !busy)
                    Text(stringResource(R.string.yandex_remember_client), style = MaterialTheme.typography.bodySmall)
                }
                }
                if (yandexAdvanced && yandex.localDeviceClient(yandexEnv) != null) {
                    androidx.compose.material3.TextButton(enabled = !busy, onClick = {
                        yandex.forgetDeviceClient(yandexEnv)
                        configuredYandex = yandex.configuredDeviceClient(yandexEnv)
                        yaClient = ""; yaSecret = ""
                    }) { Text(stringResource(R.string.yandex_forget_client)) }
                }
                if (yandexAdvanced) Button(
                    enabled = !busy && (configuredYandex != null || yaClient.isNotBlank() && yaSecret.isNotBlank()),
                    onClick = {
                        busy = true; error = null
                        yaJob = scope.launch {
                            try {
                                val client = configuredYandex?.id ?: yaClient
                                val clientSecret = configuredYandex?.secret ?: yaSecret
                                val env = com.xlollx.songport.platform.AndroidEnv.of(ctx)
                                val device = yandex.startDeviceLogin(client, env)
                                yaVerificationUrl = device.verificationUrl
                                yaCode = device.code
                                yandex.finishDeviceLogin(env, device, client, clientSecret, configuredYandex == null && rememberYandexClient)
                                yaCode = null
                                yaSecret = ""
                                onDone(ctx.getString(R.string.auth_done, provider.displayName))
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.userMessage(ctx)
                            } finally { yaCode = null; busy = false }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.yandex_device_login)) }
                androidx.compose.material3.TextButton(enabled = !busy, onClick = { yandexAdvanced = !yandexAdvanced }) { Text(stringResource(R.string.yandex_advanced_login)) }
            }
            if (jellyfin != null) {
                androidx.compose.material3.OutlinedButton(
                    enabled = !busy && url.isNotBlank(),
                    onClick = {
                        busy = true; error = null
                        qcJob = scope.launch {
                            try {
                                val qc = jellyfin.quickConnectStart(com.xlollx.songport.platform.AndroidEnv.of(ctx), url)
                                qcCode = qc.code
                                // Up to 5 minutes, every 3 s: the server forgets the code after a while anyway.
                                var ok = false
                                for (i in 0 until 100) {
                                    kotlinx.coroutines.delay(3000)
                                    if (jellyfin.quickConnectPoll(com.xlollx.songport.platform.AndroidEnv.of(ctx), qc)) { ok = true; break }
                                }
                                qcCode = null
                                // The away address on the form is kept with the sign-in, as the password's way keeps it.
                                if (ok && form.needsUrl && provider.offersSecondAddress) runCatching { provider.setAwayAddress(com.xlollx.songport.platform.AndroidEnv.of(ctx), away) }
                                if (ok) onDone(ctx.getString(R.string.auth_done, provider.displayName))
                                else { error = ctx.getString(R.string.jellyfin_qc_expired); busy = false }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                qcCode = null
                                error = e.userMessage(ctx)
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.login_qc_button)) }
                Text(stringResource(R.string.login_qc_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (yandexBrowser && yandex != null) {
        YandexBrowserDialog(onClose = { yandexBrowser = false }, onToken = { token ->
            yandexBrowser = false
            busy = true
            scope.launch {
                try {
                    yandex.login(yandexEnv, "", "", token)
                    onDone(ctx.getString(R.string.auth_done, provider.displayName))
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { error = e.userMessage(ctx); yandexAdvanced = true }
                finally { busy = false }
            }
        }, onFailure = { yandexBrowser = false; yandexAdvanced = true; error = ctx.getString(R.string.yandex_browser_failed) })
    }
    yaCode?.let { code ->
        FitDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.yandex_device_login)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.yandex_device_code))
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(code, style = MaterialTheme.typography.displaySmall)
                    }
                    androidx.compose.material3.TextButton(onClick = {
                        try {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(yaVerificationUrl)))
                        } catch (e: Exception) { error = e.userMessage(ctx) }
                    }) { Text(stringResource(R.string.yandex_device_open)) }
                    androidx.compose.material3.TextButton(onClick = {
                        val clipboard = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Yandex device code", code))
                    }) { Text(stringResource(R.string.yandex_copy_code)) }
                    CircularProgressIndicator(Modifier.size(20.dp))
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { yaJob?.cancel(); yaCode = null; busy = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    qcCode?.let { code ->
        FitDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.login_qc_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.login_qc_body))
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(code, style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.login_qc_waiting), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { qcJob?.cancel(); qcCode = null; busy = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
