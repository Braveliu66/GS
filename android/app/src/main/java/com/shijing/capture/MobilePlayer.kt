package com.shijing.capture

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.*
import java.io.ByteArrayInputStream
import java.io.InputStream

private const val CSP = "default-src 'none'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval' blob:; " +
    "style-src 'unsafe-inline'; worker-src blob:; connect-src 'self' blob:; img-src 'self' data: blob:; " +
    "base-uri 'none'; frame-src 'none'; object-src 'none'; form-action 'none'; frame-ancestors 'none'"

/** No network fallback, JS bridge, arbitrary file paths or cookies are needed for the bundled viewer. */
@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
fun Context.mobilePlayer(model: LocalModel, mode: Mode, onFailure: (WebView) -> Unit): WebView {
    val entry = playerUrl(mode, model.work)
    return WebView(this).apply {
        setBackgroundColor(INK)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // Only bookmarks and annotations, keyed by the selected SOG's digest.
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            allowContentAccess = false
            allowFileAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            blockNetworkLoads = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                !request.isForMainFrame || request.method != "GET" || request.url.toString() != entry

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val resource = localResource(request.method, request.url.toString(), entry)
                if ((resource == Resource.PLAYER) != request.isForMainFrame) return missing()
                return try {
                    when (resource) {
                        Resource.PLAYER -> reply("text/html", assets.open("mobile.html"))
                        Resource.MODEL -> reply("application/octet-stream", model.source.inputStream(), model.source.length())
                        Resource.CAMERAS -> model.cameras?.let { reply("application/json", it.inputStream(), it.length()) }
                            ?: missing()
                        Resource.DENY -> missing()
                    }
                } catch (_: Exception) {
                    missing()
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) view.post { onFailure(view) }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                if (request.isForMainFrame) view.post { onFailure(view) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onFailure(view)
                return true
            }
        }
        loadUrl(entry)
    }
}

private fun reply(type: String, data: InputStream, length: Long? = null): WebResourceResponse {
    val headers = mutableMapOf(
        "Cache-Control" to "no-store",
        "Content-Security-Policy" to CSP,
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer"
    )
    length?.let { headers["Content-Length"] = it.toString() }
    val encoding = if (type == "application/octet-stream") null else "UTF-8"
    return WebResourceResponse(type, encoding, 200, "OK", headers, data)
}

private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
    mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
