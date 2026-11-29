package io.github.leisurp.scrimbacompanion.webdata

import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.reactnativecommunity.webview.RNCWebViewClient
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Lets Scrimba's code runner work inside the app on Android.
 *
 * Scrimba runs lesson code in a StackBlitz WebContainer, which needs `SharedArrayBuffer`, which
 * browsers only give to cross-origin-isolated pages. Android WebView can't isolate pages the way
 * Chrome does (no per-site renderer processes), so COOP/COEP alone never work there. WebView 156
 * (androidx.webkit 1.18) added an opt-in: the app allowlists trusted origins, and pages from those
 * origins that send a `Document-Isolation-Policy` header get the isolated APIs.
 *
 * Scrimba and StackBlitz send COOP/COEP but not `Document-Isolation-Policy`, so for GET page loads
 * (top-level pages and iframes) from exactly these origins the app fetches the page itself, with
 * the WebView's cookies and user agent, and adds that one header. Everything else (scripts, API
 * calls, other sites, sign-in) goes through the WebView untouched.
 */
internal object CodeRunnerIsolation {
  private const val TAG = "CodeRunnerIsolation"

  /**
   * Pages that run the WebContainer: Scrimba, its StackBlitz host frame and the runtime frame.
   * Keep in sync with RUNNER_HOSTS in e2e/live/scrimba.live.spec.ts, which checks this list
   * against the live site (`npm run test:live`).
   */
  val ALLOWLIST: Set<String> = setOf(
    "https://scrimba.com",
    "https://stackblitz.com",
    "https://*.w-corp-staticblitz.com",
  )

  const val POLICY = "isolate-and-require-corp"

  /** Scrimba paths that must reach the server exactly once, as the WebView sends them. */
  private val SCRIMBA_EXCLUDED_PREFIXES = listOf("/auth/", "/api/", "/logout")

  private val SKIPPED_REQUEST_HEADERS = setOf(
    "cookie", "host", "connection", "accept-encoding", "range",
    // No conditional requests: a 304 would leave the page without the header.
    "if-none-match", "if-modified-since", "if-match", "if-unmodified-since", "if-range",
  )

  private val SKIPPED_RESPONSE_HEADERS = setOf(
    "set-cookie", "set-cookie2", "content-length", "content-encoding", "transfer-encoding",
    "connection", "keep-alive", "document-isolation-policy",
  )

  @Volatile
  var status: String = "off"
    private set

  /** Must run on the main thread. Returns the resulting status for diagnostics. */
  fun enable(): String {
    if (status == "on") return status
    status = try {
      if (!WebViewFeature.isFeatureSupported(WebViewFeature.CROSS_ORIGIN_ISOLATED_ALLOWLIST) ||
        !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
      ) {
        "unsupported"
      } else {
        val profile = ProfileStore.getInstance().getProfile(Profile.DEFAULT_PROFILE_NAME)
        if (profile == null) {
          "no-profile"
        } else {
          profile.setCrossOriginIsolatedAllowlist(ALLOWLIST)
          RNCWebViewClient.requestInterceptor = RNCWebViewClient.RequestInterceptor { view, request -> intercept(view, request) }
          "on"
        }
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "enable failed", e)
      "error"
    }
    return status
  }

  fun isRunnerHost(host: String?): Boolean =
    host == "scrimba.com" || host == "stackblitz.com" || (host != null && host.endsWith(".w-corp-staticblitz.com"))

  private fun shouldIsolate(request: WebResourceRequest): Boolean {
    if (!request.method.equals("GET", ignoreCase = true)) return false
    val url = request.url
    if (url.scheme != "https" || url.port != -1 || !isRunnerHost(url.host)) return false
    val path = url.path ?: "/"
    if (url.host == "scrimba.com" && SCRIMBA_EXCLUDED_PREFIXES.any { path.startsWith(it) }) return false
    return isPageLoad(request)
  }

  private fun isPageLoad(request: WebResourceRequest): Boolean {
    if (request.isForMainFrame) return true
    val headers = request.requestHeaders.mapKeys { it.key.lowercase() }
    headers["sec-fetch-dest"]?.let { return it == "iframe" || it == "frame" || it == "document" }
    if (headers["accept"]?.startsWith("text/html") == true) return true
    val host = request.url.host ?: return false
    val path = request.url.path ?: return false
    return (host == "stackblitz.com" && path == "/headless") ||
      (host.endsWith(".w-corp-staticblitz.com") && path.endsWith(".html"))
  }

  private fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? {
    if (!shouldIsolate(request)) return null
    return try {
      fetchWithPolicy(request, userAgentOf(view))
    } catch (e: IOException) {
      // Let the WebView load it normally: the page works, only the runner stays off.
      Log.w(TAG, "fetch failed for ${request.url.host}", e)
      null
    }
  }

  private fun fetchWithPolicy(request: WebResourceRequest, userAgent: String?): WebResourceResponse? {
    val url = request.url.toString()
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.instanceFollowRedirects = false
    conn.useCaches = false
    conn.connectTimeout = 15_000
    conn.readTimeout = 30_000
    for ((name, value) in request.requestHeaders) {
      if (name.lowercase() !in SKIPPED_REQUEST_HEADERS) conn.setRequestProperty(name, value)
    }
    if (userAgent != null) conn.setRequestProperty("User-Agent", userAgent)
    val cookies = CookieManager.getInstance()
    cookies.getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }

    val code = conn.responseCode
    // WebResourceResponse can't express redirects (or 1xx/304). Hand the request back to the
    // WebView, which repeats it itself; only GET page loads on the hosts above get here.
    if (code !in 200..299 && code !in 400..599) {
      conn.disconnect()
      return null
    }

    val headers = LinkedHashMap<String, String>()
    for ((name, values) in conn.headerFields) {
      if (name == null) continue
      val lower = name.lowercase()
      if (lower == "set-cookie" || lower == "set-cookie2") {
        values.forEach { cookies.setCookie(url, it) }
        continue
      }
      if (lower in SKIPPED_RESPONSE_HEADERS || lower.startsWith("x-android-")) continue
      headers[name] = values.joinToString(", ")
    }
    headers["Document-Isolation-Policy"] = POLICY

    val contentType = conn.contentType ?: "text/html"
    val mimeType = contentType.substringBefore(';').trim().ifEmpty { "text/html" }
    val charset = contentType.split(';').drop(1).map { it.trim() }
      .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
      ?.substringAfter('=')?.trim('"', ' ')
    val body = if (code >= 400) conn.errorStream ?: ByteArrayInputStream(ByteArray(0)) else conn.inputStream
    val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: if (code < 400) "OK" else "Error"
    return WebResourceResponse(mimeType, charset, code, reason, headers, body)
  }

  /** WebView settings may only be read on the main thread; this runs on a WebView IO thread. */
  private fun userAgentOf(view: WebView): String? {
    if (Looper.myLooper() == Looper.getMainLooper()) return view.settings.userAgentString
    val result = AtomicReference<String?>(null)
    val done = CountDownLatch(1)
    view.post {
      result.set(runCatching { view.settings.userAgentString }.getOrNull())
      done.countDown()
    }
    done.await(2, TimeUnit.SECONDS)
    return result.get()
  }
}
