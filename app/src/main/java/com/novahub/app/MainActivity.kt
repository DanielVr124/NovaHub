package com.novahub.app

import android.app.Activity
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.graphics.Color
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var nsdManager: NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discovered = linkedMapOf<String, JSONObject>()
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(8, 11, 24)
        window.navigationBarColor = Color.rgb(8, 11, 24)
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.rgb(8, 11, 24))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = false
            settings.allowFileAccess = true
            addJavascriptInterface(NovaLinkBridge(), "NovaLinkNative")
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    private fun sendHosts() {
        val payload = JSONArray(discovered.values).toString()
        mainHandler.post {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.novaLinkOnHosts && window.novaLinkOnHosts($payload)", null)
            }
        }
    }

    private fun stopDiscovery() {
        discoveryListener?.let {
            try { nsdManager.stopServiceDiscovery(it) } catch (_: Exception) { }
        }
        discoveryListener = null
    }

    private fun startDiscovery() {
        stopDiscovery()
        discovered.clear()
        sendHosts()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
                mainHandler.post { webView.evaluateJavascript("window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('error')", null) }
            }
            override fun onDiscoveryStopped(serviceType: String) { }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val key = serviceInfo.serviceName
                discovered.remove(key)
                sendHosts()
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("nvstream")) return
                try {
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            val item = JSONObject()
                                .put("id", info.serviceName)
                                .put("name", info.serviceName.removeSuffix("._nvstream._tcp"))
                                .put("host", host)
                                .put("port", info.port)
                                .put("source", "discovered")
                            discovered[info.serviceName] = item
                            sendHosts()
                        }
                    })
                } catch (_: Exception) { }
            }
        }
        discoveryListener = listener
        try {
            nsdManager.discoverServices("_nvstream._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            mainHandler.post { webView.evaluateJavascript("window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('scanning')", null) }
        } catch (_: Exception) {
            discoveryListener = null
            mainHandler.post { webView.evaluateJavascript("window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('error')", null) }
        }
    }

    inner class NovaLinkBridge {
        @JavascriptInterface fun startDiscovery() = startDiscovery()
        @JavascriptInterface fun stopDiscovery() = stopDiscovery()

        @JavascriptInterface fun inspectStreamDevice() {
            networkExecutor.execute {
                val result = NovaStreamEngine.inspectDevice()
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnStreamCapabilities && window.novaLinkOnStreamCapabilities(" + result.toString() + ")", null
                    )
                }
            }
        }
        @JavascriptInterface fun addManualHost(name: String, host: String, port: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535) return
            val item = JSONObject()
                .put("id", "manual:$cleanHost:$port")
                .put("name", name.trim().ifBlank { cleanHost })
                .put("host", cleanHost)
                .put("port", port)
                .put("source", "manual")
            discovered[item.getString("id")] = item
            sendHosts()
        }

        @JavascriptInterface fun startPairing(host: String, port: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535) return
            val pairing = NovaStreamPairing(this@MainActivity)
            val pin = pairing.newPin()
            mainHandler.post {
                if (::webView.isInitialized) webView.evaluateJavascript(
                    "window.novaLinkPairingStarted && window.novaLinkPairingStarted(" + JSONObject.quote(pin) + ")", null
                )
            }
            networkExecutor.execute {
                val result = try { pairing.pair(cleanHost, port, 47984, pin) }
                catch (e: Exception) {
                    JSONObject().put("ok", false).put("host", cleanHost)
                        .put("message", e.message ?: "Sunshine pairing failed")
                }
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnPaired && window.novaLinkOnPaired(" + result.toString() + ")", null
                    )
                }
            }
        }

        @JavascriptInterface fun startDesktop(host: String, width: Int, height: Int, fps: Int, bitrate: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253) return
            networkExecutor.execute {
                val result = try {
                    NovaStreamPairing(this@MainActivity).launchDesktop(
                        cleanHost, 47984, width.coerceIn(640, 3840), height.coerceIn(360, 2160),
                        fps.coerceIn(30, 120), bitrate.coerceIn(1, 200)
                    )
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("host", cleanHost)
                        .put("message", e.message ?: "Unable to launch the desktop session")
                }
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnDesktopLaunched && window.novaLinkOnDesktopLaunched(" + result.toString() + ")", null
                    )
                }
            }
        }

        @JavascriptInterface fun checkSunshine(host: String, port: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535) return
            networkExecutor.execute {
                val result = try { SunshineHostClient.probe(cleanHost, port) }
                catch (e: Exception) { JSONObject().put("ok", false).put("host", cleanHost).put("message", e.message ?: "Invalid host") }
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnHostCheck && window.novaLinkOnHostCheck(" + result.toString() + ")", null
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        stopDiscovery()
        networkExecutor.shutdownNow()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
