package com.xlollx.songport.server

import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** One short-lived, in-memory device authorization per connector, scoped to this Web instance. */
internal class YandexDesktopSignIns {
    class Pending(
        val ticket: String, val provider: String, val code: YandexMusicProvider.DeviceCode,
        val clientId: String, val clientSecret: String, val until: Long, var nextPoll: Long,
        var interval: Long, val rememberClient: Boolean = false,
    )
    private val pending = HashMap<String, Pending>()
    @Synchronized fun expire() {
        val now = System.nanoTime()
        pending.entries.removeIf { it.value.until <= now }
    }
    @Synchronized fun cancel(provider: String) { pending.remove(provider) }
    @Synchronized fun put(provider: String, code: YandexMusicProvider.DeviceCode, client: String, secret: String, rememberClient: Boolean = false): Pending {
        expire()
        val now = System.nanoTime()
        return Pending(UUID.randomUUID().toString(), provider, code, client, secret,
            now + code.expiresSeconds * 1_000_000_000L, now + code.intervalSeconds * 1_000_000_000L,
            code.intervalSeconds, rememberClient).also { pending[provider] = it }
    }
    @Synchronized fun get(provider: String, ticket: String): Pending? {
        expire()
        return pending[provider]?.takeIf { it.ticket == ticket }
    }
    // Serialize poll, save and cancel so cancelling cannot race with a successful token save.
    @Synchronized fun <T> locked(block: () -> T): T = block()
}

internal fun Web.yandexDeviceForm(p: YandexMusicProvider): String {
    val configured = p.configuredDeviceClient(env)
    val local = p.localDeviceClient(env) != null
    return """<form class="card" method="post" action="/connectors/${q(p.id)}/yandex-device"><h3>${h(env.text("yandex_device_login"))}</h3>
<p>${h(env.text("yandex_device_code"))}</p>
${if (configured != null) "" else """<p class="muted">${h(env.text("yandex_client_missing"))}</p><details><summary>${h(env.text("yandex_advanced_login"))}</summary><label>OAuth Client ID</label><input name="client" autocomplete="off" required><label>OAuth Client Secret</label><input name="secret" type="password" autocomplete="new-password" required><label class="check"><input type="checkbox" name="rememberClient" checked> ${h(env.text("yandex_remember_client"))}</label></details>"""}
<p><button>${h(env.text("yandex_device_login"))}</button></p></form>""" + if (local) Html.postButton("/connectors/${q(p.id)}/yandex-device/forget-client", env.text("yandex_forget_client"), "secondary") else ""
}

internal fun Web.yandexDevice(r: Web.Req, p: YandexMusicProvider, rest: List<String>) {
    if (edition != Html.Edition.DESKTOP) return send(r.ex, 404, errorPage(404))
    val back = "/connectors/${q(p.id)}"
    val path = "$back/yandex-device"
    if (r.method == "POST" && rest == listOf("forget-client")) {
        yandexSignIns.locked { yandexSignIns.cancel(p.id); p.forgetDeviceClient(env) }
        return redirect(r.ex, back)
    }
    if (r.method == "POST" && rest.isEmpty()) {
        if (p.isConnected(env)) return redirect(r.ex, back)
        val configured = p.configuredDeviceClient(env)
        val client = configured?.id ?: r.form["client"].orEmpty().trim()
        val secret = configured?.secret ?: r.form["secret"].orEmpty().trim()
        if (client.isBlank() || secret.isBlank() || client.length > 256 || secret.length > 512)
            return redirect(r.ex, "$back?err=${q("Enter Music-enabled OAuth client credentials.")}")
        val code = runCatching { runBlocking { p.startDeviceLogin(client, env) } }
            .getOrElse { return redirect(r.ex, "$back?err=${q((it as? YandexMusicProvider.DeviceAuthException)?.message ?: "Unable to request a Yandex device code.")}") }
        val pending = yandexSignIns.put(p.id, code, client, secret, configured == null && r.form["rememberClient"] == "on")
        return redirect(r.ex, "$path?t=${q(pending.ticket)}")
    }
    val ticket = if (r.method == "POST") r.form["t"].orEmpty() else r.query["t"].orEmpty()
    if (r.method == "POST" && rest == listOf("cancel")) {
        yandexSignIns.locked { if (yandexSignIns.get(p.id, ticket) != null) yandexSignIns.cancel(p.id) }
        return redirect(r.ex, back)
    }
    if (r.method == "POST" && rest == listOf("poll")) {
        var failure: String? = null
        val outcome = yandexSignIns.locked {
            val pending = yandexSignIns.get(p.id, ticket) ?: return@locked "expired"
            if (p.isConnected(env)) { yandexSignIns.cancel(p.id); return@locked "done" }
            val now = System.nanoTime()
            if (now < pending.nextPoll) return@locked "waiting"
            pending.nextPoll = now + pending.interval * 1_000_000_000L
            try {
                val result = runBlocking { p.pollDeviceLogin(pending.code, pending.clientId, pending.clientSecret) }
                if (result.slowDown) {
                    pending.interval += 5L
                    pending.nextPoll = System.nanoTime() + pending.interval * 1_000_000_000L
                }
                val token = result.token ?: return@locked "waiting"
                if (System.nanoTime() >= pending.until) { yandexSignIns.cancel(p.id); return@locked "expired" }
                runBlocking { p.login(env, "", "", token) }
                if (pending.rememberClient) p.rememberDeviceClient(env, pending.clientId, pending.clientSecret)
                yandexSignIns.cancel(p.id)
                "done"
            } catch (e: Exception) {
                failure = (e as? YandexMusicProvider.DeviceAuthException)?.message
                yandexSignIns.cancel(p.id)
                "failed"
            }
        }
        val next = when (outcome) {
            "done" -> "/yandex-migrate?ok=${q("Yandex Music connected.")}"
            "waiting" -> "$path?t=${q(ticket)}"
            else -> "$back?err=${q(failure ?: "Yandex authorization expired or failed. Check Music access and try again.")}"
        }
        if (r.ex.requestHeaders.getFirst("Accept").orEmpty().contains("application/json")) {
            val json = kotlinx.serialization.json.buildJsonObject {
                put("state", kotlinx.serialization.json.JsonPrimitive(outcome))
                put("next", kotlinx.serialization.json.JsonPrimitive(next))
            }
            return send(r.ex, 200, json.toString(), "application/json")
        }
        return redirect(r.ex, next)
    }
    if (r.method != "GET" || rest.isNotEmpty()) return send(r.ex, 405, page("Not allowed", "<p>Back</p>"))
    val pending = yandexSignIns.get(p.id, ticket) ?: return redirect(r.ex, "$back?err=${q("Device code expired.")}")
    val body = """<div class="card" id="ya-device" data-poll="${h("$path/poll")}" data-token="${h(ticket)}">
<p>${h(env.text("yandex_device_code"))}</p><p><input id="ya-user-code" readonly aria-label="Device code" value="${h(pending.code.code)}" style="font-size:2em;font-weight:700;text-align:center;max-width:280px"></p>
<p><button id="ya-copy" type="button" class="secondary">${h(env.text("yandex_copy_code"))}</button> <a class="button" href="${h(pending.code.verificationUrl)}" target="_blank" rel="noopener">${h(env.text("yandex_device_open"))}</a></p><p id="ya-copy-status" role="status" class="muted"></p>
<p class="muted">Waiting for approval…</p><div class="actions">
${Html.postButton("$path/poll", "Check now", "secondary", fields = mapOf("t" to ticket))}
${Html.postButton("$path/cancel", "Cancel", "secondary", fields = mapOf("t" to ticket))}</div></div>
<script>(function(){var e=document.getElementById('ya-device');if(!e)return;
var code=document.getElementById('ya-user-code'),status=document.getElementById('ya-copy-status'),copy=document.getElementById('ya-copy');
function fallback(){code.focus();code.select();try{status.textContent=document.execCommand('copy')?'Code copied':'Press Ctrl+C to copy';}catch(_){status.textContent='Press Ctrl+C to copy';}}
copy.addEventListener('click',function(){if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(code.value).then(function(){status.textContent='Code copied'},fallback)}else fallback()});
if(!window.fetch)return;
var u=e.getAttribute('data-poll'),t=e.getAttribute('data-token');
function ask(){fetch(u,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded','Accept':'application/json'},body:'t='+encodeURIComponent(t)})
.then(function(r){return r.json()}).then(function(j){if(j.state==='waiting')setTimeout(ask,5000);else location.href=j.next})
.catch(function(){setTimeout(ask,10000)})}setTimeout(ask,5000)})();</script>"""
    send(r.ex, 200, page(env.text("yandex_device_login"), body))
}
