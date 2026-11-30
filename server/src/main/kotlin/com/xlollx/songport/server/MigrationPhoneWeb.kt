package com.xlollx.songport.server

import com.xlollx.songport.data.EncryptedBackup
import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Explicitly import only the three migration sign-ins from a password-protected Trackhop file. */
internal fun Web.migrationPhone(r: Web.Req) {
    if (edition != Html.Edition.DESKTOP || unprotected || !env.may(Permissions.UNOFFICIAL))
        return send(r.ex, 403, page("Connect from Android", "<p>Only available in a protected local desktop installation.</p>"))
    val back = "/yandex-migrate/phone"
    if (r.method == "POST") {
        if (r.form["confirm"] != "on") return redirect(r.ex, "$back?err=${q("Confirm the transfer.")}")
        val file = r.files["file"] ?: return redirect(r.ex, "$back?err=${q("Choose a file.")}")
        if (file.bytes.size > 2_000_000) return redirect(r.ex, "$back?err=${q("Use the small migration sign-in file from Android.")}")
        val password = r.form["password"].orEmpty().toCharArray()
        val opened = try {
            EncryptedBackup.unwrap(String(file.bytes, Charsets.UTF_8), password)
        } catch (_: Exception) {
            return redirect(r.ex, "$back?err=${q("Incorrect password or invalid encrypted file.")}")
        } finally { password.fill('\u0000') }
        val selected = setOf("yandex_music", "spotify_bridge", "ytm").filter { r.form[it] == "on" }
        val results = ArrayList<String>()
        val web = opened.secrets.web?.takeIf { it.platform == EncryptedBackup.WEB_BRIDGE }
        val sessions = runCatching {
            val root = Json.parseToJsonElement(web?.data ?: "{}").jsonObject
            if (root["format"]?.jsonPrimitive?.contentOrNull != "trackhop-bridge-sessions" ||
                root["version"]?.jsonPrimitive?.intOrNull != 1) emptyList()
            else root["sessions"]?.jsonArray.orEmpty().map { it.jsonObject }
        }.getOrDefault(emptyList())
        for (id in selected) {
            val p = Providers.byId(id)
            if (p == null) { results += "$id: unavailable"; continue }
            if (p.isConnected(env)) { results += "${p.displayName}: existing account kept"; continue }
            // Primary accounts only. Never silently choose another channel or overwrite a session.
            val imported = runCatching {
                runBlocking {
                    when (p) {
                        is YandexMusicProvider -> {
                            val token = opened.secrets.vault[id]?.accessToken ?: error("missing")
                            p.login(env, "", "", token)
                        }
                        is CookieConnector -> {
                            val service = if (id == "spotify_bridge") "spotify" else "ytm"
                            val row = sessions.singleOrNull {
                                it["service"]?.jsonPrimitive?.contentOrNull == service &&
                                    it["slot"]?.jsonPrimitive?.contentOrNull.orEmpty().isEmpty()
                            } ?: error("missing")
                            val values = row["values"]?.jsonObject ?: error("missing")
                            fun value(k: String): String? = values[k]?.jsonObject?.takeIf {
                                it["t"]?.jsonPrimitive?.contentOrNull == "s"
                            }?.get("v")?.jsonPrimitive?.contentOrNull
                            // A brand channel must be selected explicitly on Desktop.
                            if (id == "ytm" && !value("channel").isNullOrBlank()) error("channel")
                            p.connect(env, value("cookies") ?: error("missing"), null)
                        }
                        else -> error("unsupported")
                    }
                }
            }.isSuccess
            if (imported) {
                env.store.updateSettings { it.copy(connectors = (it.connectors + id).distinct(), connectorsInit = true) }
                results += "${p.displayName}: connected"
            } else results += "${p.displayName}: not connected; sign in again or check the selected channel"
        }
        env.store.flush()
        return send(r.ex, 200, page("Connection results", """<div class="card"><ul>""" +
            results.joinToString("") { "<li>${h(it)}</li>" } +
            """</ul><p><a class="button" href="/yandex-migrate">Continue to migration</a></p></div>"""))
    }
    val body = notice(r) + """<div class="card"><h3>Connect from your phone</h3><p>On Android, open Transfer → Accounts → Export sign-ins for Windows. Save the encrypted file and copy it to this computer. Choose the file and enter its password below. Only selected primary accounts are imported; existing accounts stay unchanged. No settings or sync jobs are copied.</p><form method="post" enctype="multipart/form-data" action="$back"><label>Encrypted sign-in file</label><input type="file" name="file" accept=".trackhop" required><label>Password</label><input type="password" name="password" required autocomplete="current-password"><label class="check"><input type="checkbox" name="yandex_music" checked>Yandex Music</label><label class="check"><input type="checkbox" name="spotify_bridge" checked>Spotify</label><label class="check"><input type="checkbox" name="ytm" checked>YouTube Music</label><label class="check"><input type="checkbox" name="confirm" required>I own these accounts and want to connect them on this computer.</label><p><button>Connect accounts</button></p></form><p class="muted">Delete the transferred file when finished. A service can refuse a session moved to a different device.</p></div>"""
    send(r.ex, 200, page("Connect from Android", body))
}
