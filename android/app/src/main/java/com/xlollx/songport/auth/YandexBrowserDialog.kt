package com.xlollx.songport.auth
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xlollx.songport.R
import com.xlollx.songport.providers.YandexBrowserAuth

@Composable
internal fun YandexBrowserDialog(onClose: () -> Unit, onToken: (String) -> Unit, onFailure: () -> Unit) {
    val state = remember { YandexBrowserAuth.newState() }
    val currentToken by rememberUpdatedState(onToken)
    val currentFailure by rememberUpdatedState(onFailure)
    var finished by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.yandex_browser_login))
                    TextButton(onClick = onClose) { Text(stringResource(android.R.string.cancel)) }
                }
                AndroidView(modifier = Modifier.fillMaxWidth().weight(1f), factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setSupportMultipleWindows(false)
                        webViewClient = object : WebViewClient() {
                            fun capture(view: WebView, url: String): Boolean {
                                if (!YandexBrowserAuth.hasResult(url)) return false
                                if (!finished) {
                                    finished = true
                                    view.stopLoading()
                                    val token = runCatching { YandexBrowserAuth.token(url, state) }.getOrNull()
                                    view.post { if (token != null) currentToken(token) else currentFailure() }
                                }
                                return true
                            }
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val url = request.url.toString()
                                return request.isForMainFrame && (capture(view, url) || !YandexBrowserAuth.allowedPage(url))
                            }
                            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                if (!capture(view, url) && !YandexBrowserAuth.allowedPage(url)) view.stopLoading()
                            }
                            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { capture(view, url) }
                        }
                        loadUrl(YandexBrowserAuth.url(state))
                    }
                }, onRelease = { it.stopLoading(); it.destroy() })
            }
        }
    }
}
