package com.v2ray.ang.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Message
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager

/**
 * AstesVPN store/cabinet: embeds the web store (my.asteis.website) as the app UI.
 * The VPN engine is controlled from the web page via window.AndroidVpn (no native overlay button).
 */
class StoreActivity : ComponentActivity() {

    private lateinit var webView: WebView

    @Volatile
    private var running = false

    // A temporary DPI-bypass tunnel used only to reach Telegram during login (RU blocks Telegram w/o VPN).
    @Volatile
    private var bootstrapActive = false

    // Last state reported by the VPN service's broadcasts — authoritative across processes.
    @Volatile
    private var lastKnownRunning = false

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startTunnel()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Copy bundled geoip.dat/geosite.dat into xray's asset dir. Normally MainViewModel does this,
        // but our launcher (StoreActivity) bypasses MainActivity, so the routing config would fail
        // at core start with "illegal domain rule: geosite:*" without this.
        try { SettingsManager.initAssets(this, assets) } catch (e: Exception) { }

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                // The Play build must not show any purchase UI (Play Billing policy); the site
                // renders a store-less cabinet when it sees this marker.
                userAgentString = "$userAgentString AstesVPNApp" +
                    if (com.v2ray.ang.BuildConfig.SHOW_STORE) "" else " NoStore"
            }
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
                ): Boolean {
                    val newWv = WebView(this@StoreActivity)
                    newWv.settings.javaScriptEnabled = true
                    newWv.settings.domStorageEnabled = true
                    newWv.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                            view.loadUrl(req.url.toString())
                            return true
                        }
                    }
                    val transport = resultMsg.obj as WebView.WebViewTransport
                    transport.webView = newWv
                    resultMsg.sendToTarget()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val host = request.url.host ?: ""
                    val url = request.url.toString()
                    val webScheme = url.startsWith("http://") || url.startsWith("https://")
                    // Telegram links must reach the installed Telegram app (login deep-link, support chat).
                    val toTelegram = host.endsWith("t.me") ||
                        host.endsWith("telegram.org") ||
                        host.endsWith("telegram.me")
                    // Everything else on the web — payment pages and the post-payment return redirect
                    // included — stays inside the app, so buying a key never kicks the user to a browser.
                    // Non-web schemes (tg://, bank apps, intent://) still hand off to the system.
                    if (webScheme && !toTelegram) return false
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        true
                    } catch (e: Exception) {
                        false
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    // Only now can the page receive state. Seed it from the live service and re-ask
                    // the separate-process core to report, so a cold start shows the real status
                    // instead of "disconnected" while the tunnel is actually up.
                    if (isVpnServiceAlive()) lastKnownRunning = true
                    pushVpnState(lastKnownRunning)
                    try {
                        MessageUtil.sendMsg2Service(this@StoreActivity, AppConfig.MSG_REGISTER_CLIENT, "")
                    } catch (e: Exception) { }
                }
            }
            addJavascriptInterface(VpnBridge(), "AndroidVpn")
        }

        // Keep the login session across a full app close: WebView only persists cookies to disk
        // when flushed, otherwise killing the app logs the user out every time.
        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        } catch (e: Exception) { }

        setContentView(webView)
        webView.loadUrl(STORE_URL)
        registerVpnStateReceiver()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    /** JS-callable bridge exposed as window.AndroidVpn (called from the web cabinet). */
    inner class VpnBridge {
        /** Import the subscription and return the server list to the web via window.astesOnServers([{id,name}]). */
        @JavascriptInterface
        fun listServers(subUrl: String?) {
            if (subUrl.isNullOrBlank()) {
                runOnUiThread { toast("Сначала войдите и купите ключ") }
                return
            }
            Thread {
                try {
                    val subItem = SubscriptionItem().apply {
                        remarks = "AstesVPN"
                        url = subUrl
                        enabled = true
                    }
                    MmkvManager.encodeSubscription(SUB_GUID, subItem)
                    // Fetch the subscription content DIRECTLY (the app proxy 127.0.0.1:10809 isn't up
                    // yet, so updateConfigViaSubAll would fail with connection-refused), then import the
                    // parsed server links straight in.
                    val content = run {
                        val conn = java.net.URL(subUrl).openConnection() as java.net.HttpURLConnection
                        conn.connectTimeout = 15000
                        conn.readTimeout = 15000
                        conn.instanceFollowRedirects = true
                        conn.setRequestProperty("User-Agent", "AstesVPN")
                        try { conn.inputStream.bufferedReader().use { it.readText() } } finally { conn.disconnect() }
                    }
                    AngConfigManager.importBatchConfig(content, SUB_GUID, false)
                    val guids = MmkvManager.decodeServerList(SUB_GUID)
                    val arr = org.json.JSONArray()
                    guids?.forEach { g ->
                        val name = MmkvManager.decodeServerConfig(g)?.remarks ?: "Сервер"
                        arr.put(org.json.JSONObject().put("id", g).put("name", name))
                    }
                    val json = arr.toString()
                    runOnUiThread {
                        webView.evaluateJavascript("window.astesOnServers && window.astesOnServers($json);", null)
                    }
                } catch (e: Exception) {
                    runOnUiThread { toast("Ошибка загрузки серверов: ${e.message}") }
                }
            }.start()
        }

        /** Select the given server (guid) and start the tunnel. */
        @JavascriptInterface
        fun selectAndConnect(guid: String?) {
            if (guid.isNullOrBlank()) return
            runOnUiThread {
                MmkvManager.setSelectServer(guid)
                prepareAndStart()
            }
        }

        @JavascriptInterface
        fun disconnect() {
            runOnUiThread { stopTunnel() }
        }

        /** The temporary login tunnel is not a user connection: while it is up the cabinet must
         *  still open on the main screen, not jump to the server picker. */
        @JavascriptInterface
        fun isRunning(): Boolean = !bootstrapActive && (lastKnownRunning || isVpnServiceAlive())

        /** Measure real TCP-connect latency (ms) from the device to each server and push per-node results
         *  to the web via window.astesOnPing(guid, ms). ms = -1 when the node is unreachable. */
        @JavascriptInterface
        fun pingAll() {
            Thread {
                try {
                    val guids = MmkvManager.decodeServerList(SUB_GUID) ?: return@Thread
                    guids.forEach { g ->
                        val cfg = MmkvManager.decodeServerConfig(g)
                        val host = cfg?.server
                        val port = cfg?.serverPort?.toIntOrNull()
                        val ms = if (host.isNullOrBlank() || port == null) -1L
                            else SpeedtestManager.socketConnectTime(host, port, 2000)
                        runOnUiThread {
                            webView.evaluateJavascript("window.astesOnPing && window.astesOnPing('$g', $ms);", null)
                        }
                    }
                } catch (e: Exception) { }
            }.start()
        }

        /** Bring up a temporary DPI-bypass tunnel so Telegram works during login (RU blocks Telegram
         *  without a VPN). Config comes from the site's public /api/bootstrap (reachable via RU-proof CDN,
         *  no VPN needed yet). Prefers a bypass node so it actually connects inside Russia. */
        @JavascriptInterface
        fun startBootstrapVpn() {
            if (bootstrapActive) return
            Thread {
                try {
                    val meta = fetchUrl("https://my.asteis.website/api/bootstrap")
                    val subUrl = org.json.JSONObject(meta).optString("sub_url", "")
                    if (subUrl.isBlank()) { runOnUiThread { toast("VPN для входа не настроен") }; return@Thread }
                    val subItem = SubscriptionItem().apply { remarks = "AstesBootstrap"; url = subUrl; enabled = true }
                    MmkvManager.encodeSubscription(BOOT_GUID, subItem)
                    AngConfigManager.importBatchConfig(fetchUrl(subUrl), BOOT_GUID, false)
                    val guids = MmkvManager.decodeServerList(BOOT_GUID)
                    val chosen = guids?.firstOrNull {
                        val nm = MmkvManager.decodeServerConfig(it)?.remarks ?: ""
                        nm.contains("обход", true) || nm.contains("LTE", true) || nm.contains("dpi", true)
                    } ?: guids?.firstOrNull()
                    if (chosen == null) { runOnUiThread { toast("VPN для входа: серверы не загрузились") }; return@Thread }
                    runOnUiThread {
                        MmkvManager.setSelectServer(chosen)
                        bootstrapActive = true
                        prepareAndStart()
                    }
                } catch (e: Exception) {
                    runOnUiThread { toast("VPN для входа: ${e.message}") }
                }
            }.start()
        }

        /** Pull the app back to the foreground after the user confirms login inside Telegram,
         *  so they don't have to switch back by hand. */
        @JavascriptInterface
        fun bringToFront() {
            runOnUiThread {
                try {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.moveTaskToFront(taskId, 0)
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(this@StoreActivity, StoreActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    } catch (e2: Exception) { }
                }
            }
        }

        /** Stop the temporary login tunnel (called once the user is authenticated). */
        @JavascriptInterface
        fun stopBootstrapVpn() {
            runOnUiThread {
                if (bootstrapActive) {
                    stopTunnel()
                    bootstrapActive = false
                }
            }
        }
    }

    private fun fetchUrl(urlStr: String): String {
        val conn = java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "AstesVPN")
        return try { conn.inputStream.bufferedReader().use { it.readText() } } finally { conn.disconnect() }
    }

    private fun prepareAndStart() {
        val intent = VpnService.prepare(this)
        if (intent == null) startTunnel() else requestVpnPermission.launch(intent)
    }

    private fun startTunnel() {
        CoreServiceManager.startVService(this)
        running = true
        toast("VPN подключается…")
    }

    private fun stopTunnel() {
        CoreServiceManager.stopVService(this)
        running = false
        toast("VPN отключён")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // The VPN core runs in a separate process; listen for its state broadcasts and push to the web UI.
    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val connected = when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING, AppConfig.MSG_STATE_START_SUCCESS -> true
                AppConfig.MSG_STATE_NOT_RUNNING, AppConfig.MSG_STATE_STOP_SUCCESS -> false
                else -> return
            }
            lastKnownRunning = connected
            pushVpnState(connected)
        }
    }

    /** Cross-process truth for a cold start: the core lives in this app's :RunSoLibV2RayDaemon
     *  process, and getRunningServices still reports our OWN services on modern Android. */
    @Suppress("DEPRECATION")
    private fun isVpnServiceAlive(): Boolean = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == "com.v2ray.ang.service.CoreVpnService"
        }
    } catch (e: Exception) {
        false
    }

    private fun registerVpnStateReceiver() {
        try {
            ContextCompat.registerReceiver(
                this, vpnStateReceiver,
                IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) { }
    }

    private fun pushVpnState(connected: Boolean) {
        runOnUiThread {
            webView.evaluateJavascript("window.astesVpnState && window.astesVpnState($connected);", null)
        }
    }

    override fun onPause() {
        super.onPause()
        // Write the session cookie to disk now — the process may be killed without further notice.
        try { CookieManager.getInstance().flush() } catch (e: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        // Ask the (separate-process) VPN service to report its current state.
        try { MessageUtil.sendMsg2Service(this, AppConfig.MSG_REGISTER_CLIENT, "") } catch (e: Exception) { }
    }

    override fun onDestroy() {
        try { unregisterReceiver(vpnStateReceiver) } catch (e: Exception) { }
        super.onDestroy()
    }

    companion object {
        const val STORE_URL = "https://my.asteis.website/app"
        const val SUB_GUID = "astesvpnmainsub"
        const val BOOT_GUID = "astesbootstrap"
    }
}
