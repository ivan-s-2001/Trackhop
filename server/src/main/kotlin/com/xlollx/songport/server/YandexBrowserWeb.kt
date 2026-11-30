package com.xlollx.songport.server
import com.xlollx.songport.providers.YandexBrowserAuth
import com.xlollx.songport.providers.YandexMusicProvider
import com.xlollx.songport.server.Html.h

internal fun Web.yandexBrowserForm(p: YandexMusicProvider): String {
    val back = "/connectors/${q(p.id)}"
    return """<div class="card"><h3>${h(env.text("yandex_browser_login"))}</h3>
<p>${h(env.text("yandex_browser_hint"))}</p>
<p><a class="button" href="$back?yandexBrowser=1">${h(env.text("yandex_browser_login"))}</a></p>
<details><summary>${h(env.text("yandex_browser_manual"))}</summary>
<p><a class="button secondary" href="${h(YandexBrowserAuth.url())}" target="_blank" rel="noopener">${h(env.text("yandex_browser_open"))}</a></p>
<form method="post" action="$back/connect"><label>${h(env.text("yandex_browser_result"))}</label>
<input type="password" name="secret" autocomplete="off" required><p><button>${h(env.text("login_submit"))}</button></p></form>
<p class="muted">${h(env.text("yandex_browser_private"))}</p></details></div>"""
}
