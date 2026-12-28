package io.github.cqusurvive.app.data.official

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.cqusurvive.app.refreshDiagnostic
import kotlin.coroutines.resume

sealed interface WebAuthState {
    data object Idle : WebAuthState
    data object SignInRequired : WebAuthState
    data object Loading : WebAuthState
    data object Authenticated : WebAuthState
    data class Failed(val message: String) : WebAuthState
}

data class WebResponse(val status: Int, val body: String)

/**
 * Runs official-service requests inside the school's authenticated WebView origin.
 * Passwords, MFA codes, cookies, and OAuth tokens are never extracted into Kotlin.
 */
class CquWebClient(private val context: android.content.Context, private val scope: CoroutineScope) {
    private val allowedHosts = setOf("my.cqu.edu.cn", "sso.cqu.edu.cn")
    private val _authState = MutableStateFlow<WebAuthState>(WebAuthState.Idle)
    val authState: StateFlow<WebAuthState> = _authState.asStateFlow()

    private companion object {
        // WebView proxy overrides are process-wide, including across Activity recreation.
        val scopedProxy by lazy { ScopedConnectProxy() }
        @Volatile var proxyConfigured = false
    }
    private var authProbe: Job? = null
    private var navigation = 0L
    private var destroyed = false

    @SuppressLint("SetJavaScriptEnabled")
    val webView = WebView(context).apply {
        // ColorOS Autofill can repeatedly restore a WebView form value while an IME is
        // composing text, which resets the DOM selection and makes input appear reversed.
        // Authentication data deliberately stays in the official page, so excluding this
        // WebView from platform Autofill also keeps the existing credential boundary clear.
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isFocusable = true
        isFocusableInTouchMode = true
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        if (android.os.Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        WebView.setWebContentsDebuggingEnabled(false)
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                cancelAuthProbe()
                navigation++
                _authState.value = WebAuthState.Loading
            }

            override fun onPageFinished(view: WebView, url: String?) {
                val uri = url?.let(Uri::parse)
                debugLog("page", uri, 0)
                if (url != view.url) return
                when {
                    uri?.host == "sso.cqu.edu.cn" -> _authState.value = WebAuthState.SignInRequired
                    isWorkspace(uri) -> startAuthProbe()
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                debugLog("http", request.url, errorResponse.statusCode)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    debugLog("navigation_error", request.url, error.errorCode)
                    cancelAuthProbe()
                    _authState.value = WebAuthState.Failed("无法加载官方教务")
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                return request.url.scheme != "https" || request.url.host !in allowedHosts
            }
        }
    }

    private fun debugLog(event: String, uri: Uri?, status: Int) {
        refreshDiagnostic {
            val host = uri?.host?.takeIf { it in allowedHosts } ?: "other"
            val workspace = host == "my.cqu.edu.cn" && uri?.path?.startsWith("/workspace") == true
            "web=${System.identityHashCode(this)} $event host=$host workspace=$workspace code=$status"
        }
    }

    private fun startAuthProbe() {
        cancelAuthProbe()
        diagnostic("probe_start")
        authProbe = scope.launch {
            repeat(120) {
                if (!isWorkspace(webView.url?.let(Uri::parse))) return@launch
                val route = evaluate("""
                    (() => {
                      const page = document.getElementById('app')?.__vue__;
                      return typeof page?.${'$'}u?.interceptor === 'function'
                        ? page.${'$'}route?.name?.toLowerCase() : null;
                    })()
                """.trimIndent())
                if (route == "not-login") {
                    _authState.value = WebAuthState.SignInRequired
                    return@launch
                }
                if (route != null && route !in setOf("login", "cas", "tokenindex")) {
                    val result = runCatching { fetch("/authserver/simple-user") }
                    result.exceptionOrNull()?.let {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                    }
                    val response = result.getOrNull()
                    val verified = response?.status == 200 && runCatching {
                        CquResponseParser.user(response.body).code.isNotBlank()
                    }.getOrDefault(false)
                    diagnostic("session_check status=${response?.status ?: 0} verified=$verified")
                    _authState.value = when {
                        verified -> WebAuthState.Authenticated
                        response?.status == 401 -> WebAuthState.SignInRequired
                        else -> WebAuthState.Failed("无法确认官方会话")
                    }
                    return@launch
                }
                delay(250)
            }
            _authState.value = WebAuthState.Failed("官方页面尚未就绪")
        }
    }

    private fun cancelAuthProbe() {
        authProbe?.cancel()
        authProbe = null
    }

    private fun diagnostic(event: String) {
        refreshDiagnostic { "web=${System.identityHashCode(this)} $event" }
    }

    private fun isWorkspace(uri: Uri?): Boolean =
        uri?.scheme == "https" && uri.host == "my.cqu.edu.cn" &&
            uri.path?.startsWith("/workspace/") == true

    fun restorablePath(): String? =
        webView.url?.let(Uri::parse)?.takeIf(::isWorkspace)?.path
            ?.takeIf { it == "/workspace/home" || it == "/workspace/curriculum" }

    fun startLogin(restoredPath: String? = null) {
        diagnostic("login_start")
        _authState.value = WebAuthState.Loading
        val target = if (restoredPath == "/workspace/curriculum") {
            "https://my.cqu.edu.cn/workspace/curriculum"
        } else {
            "https://my.cqu.edu.cn/workspace/home"
        }
        if (proxyConfigured) {
            webView.loadUrl(target)
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)
        ) {
            diagnostic("proxy_unsupported")
            _authState.value = WebAuthState.Failed("当前系统 WebView 不支持应用内校园域名解析")
            return
        }
        val config = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:${scopedProxy.port}")
            .addBypassRule("my.cqu.edu.cn")
            .addBypassRule("sso.cqu.edu.cn")
            .setReverseBypassEnabled(true)
            .build()
        ProxyController.getInstance().setProxyOverride(
            config,
            ContextCompat.getMainExecutor(context),
        ) {
            proxyConfigured = true
            if (!destroyed) webView.loadUrl(target)
        }
    }

    suspend fun fetch(path: String, method: String = "GET", jsonBody: String? = null): WebResponse {
        require(path.startsWith('/') && !path.startsWith("//") && '\\' !in path)
        require(method in setOf("GET", "POST")) { "Unsupported method" }
        refreshDiagnostic {
            "api_start web=${System.identityHashCode(this)} method=$method endpoint=${path.substringBefore('?')} authenticated=${authState.value is WebAuthState.Authenticated}"
        }
        check(isWorkspace(webView.url?.let(Uri::parse))) { "Official workspace is not open" }
        val startNavigation = navigation

        val requestId = "native_${UUID.randomUUID().toString().replace("-", "")}"
        val postData = jsonBody?.let { "JSON.parse(${JSONObject.quote(it)})" } ?: "undefined"
        val script = """
            (() => {
              if (location.origin !== 'https://my.cqu.edu.cn') return false;
              const request = document.getElementById('app')?.__vue__?.${'$'}u?.interceptor;
              if (typeof request !== 'function') return false;
              const url = new URL(${JSONObject.quote(path)}, location.origin);
              if (url.origin !== location.origin) return false;
              const id = ${JSONObject.quote(requestId)};
              const responses = window.__cquNativeResponses ||= {};
              const finish = response => {
                if (responses[id] === null) {
                  let body = response?.data;
                  if (url.pathname === '/authserver/simple-user' && body && typeof body === 'object') {
                    const {code, name, deptName} = body;
                    body = {code, name, deptName};
                  } else if (url.pathname === '${UcSupplement.RECORD}') {
                    const {deptName, grade, className} = body?.data ?? {};
                    body = {deptName, grade, className};
                  }
                  responses[id] = JSON.stringify({
                    status: Number(response?.status) || 0,
                    body: typeof body === 'string' ? body : JSON.stringify(body ?? null)
                  });
                }
              };
              responses[id] = null;
              const data = $postData;
              request({
                url: url.pathname,
                params: Object.fromEntries(url.searchParams),
                method: ${JSONObject.quote(method)},
                ...(data === undefined ? {} : {data, headers: {'Content-Type': 'application/json'}}),
                timeout: 12000
              }).then(finish, error => finish(error?.response));
              return 'submitted';
            })();
        """.trimIndent()
        check(evaluate(script) == "submitted") { "Official request client is unavailable" }
        repeat(150) {
            check(navigation == startNavigation) { "Official workspace navigated during request" }
            delay(100)
            val result = evaluate(
                "(() => { const r=window.__cquNativeResponses && window.__cquNativeResponses[${JSONObject.quote(requestId)}];" +
                    "if(r){delete window.__cquNativeResponses[${JSONObject.quote(requestId)}];return r;}return null; })();",
            )
            if (result != null) {
                val envelope = JSONObject(result)
                val status = envelope.getInt("status")
                refreshDiagnostic { "api_end endpoint=${path.substringBefore('?')} status=$status" }
                return WebResponse(status, envelope.getString("body"))
            }
        }
        evaluate("delete window.__cquNativeResponses?.[${JSONObject.quote(requestId)}]")
        refreshDiagnostic { "api_timeout endpoint=${path.substringBefore('?')}" }
        throw IllegalStateException("Official service request timed out")
    }

    fun logout() {
        cancelAuthProbe()
        webView.evaluateJavascript("localStorage.clear(); sessionStorage.clear();", null)
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        webView.clearCache(true)
        _authState.value = WebAuthState.Idle
        webView.loadUrl("about:blank")
    }

    fun destroy() {
        destroyed = true
        cancelAuthProbe()
        webView.stopLoading()
        webView.destroy()
    }

    private suspend fun evaluate(script: String): String? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            webView.evaluateJavascript(script) { encoded ->
                if (!continuation.isActive) return@evaluateJavascript
                val decoded = when (encoded) {
                    null, "null", "undefined" -> null
                    else -> runCatching { JSONArray("[$encoded]").getString(0) }.getOrNull()
                }
                continuation.resume(decoded)
            }
        }
    }
}
