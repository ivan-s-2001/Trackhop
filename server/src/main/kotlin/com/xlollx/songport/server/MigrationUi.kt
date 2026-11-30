package com.xlollx.songport.server

import com.xlollx.songport.providers.Providers
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h

internal fun migrationSteps(active: Int): String = listOf("Accounts", "Library", "Review & transfer", "Cleanup")
    .mapIndexed { index, name ->
        val state = if (index + 1 == active) """ class="active" aria-current="step" """ else ""
        """<span$state><b>${index + 1}</b>${h(name)}</span>"""
    }.joinToString("", """<div class="migration-steps" aria-label="Migration stages">""", "</div>")

internal fun Web.migrationAccounts(): String {
    val services = listOf(
        Triple(YandexMusicProvider.SERVICE, "Yandex Music", "#ffcc00"),
        Triple(SpotifyWebServerProvider.SERVICE, "Spotify", "#1ed760"),
        Triple(YtmServerProvider.SERVICE, "YouTube Music", "#ff3030")
    )
    return services.joinToString("", """<div class="migration-accounts">""", "</div>") { (id, name, color) ->
        val connected = Providers.connectors().filter { it.serviceId == id && it.isConnected(env) }
        val status = if (connected.isEmpty()) "Not connected" else connected.joinToString(", ") { it.accountName(env) ?: it.label(env) }
        """<div class="migration-account"><h3><span class="service-mark" style="background:$color"></span>${h(name)}</h3><p class="${if (connected.isEmpty()) "muted" else "ok"}">${h(status)}</p><a class="button secondary" href="/connectors">${if (connected.isEmpty()) "Connect" else "Manage"}</a></div>"""
    }
}
