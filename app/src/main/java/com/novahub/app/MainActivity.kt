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
import android.view.SurfaceView
import android.view.SurfaceHolder
import android.widget.FrameLayout
import android.graphics.Color
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var streamSurfaceView: SurfaceView
    private var streamClient: NovaStreamRtspClient? = null
    private var pendingStreamStart: (() -> Unit)? = null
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

        rootLayout = FrameLayout(this)
        streamSurfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = android.view.View.GONE
        }
        streamSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                pendingStreamStart?.invoke()
                pendingStreamStart = null
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                streamClient?.stop()
                streamClient = null
            }
        })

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
        rootLayout.addView(streamSurfaceView)
        rootLayout.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(rootLayout)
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
        @JavascriptInterface fun startDiscovery() = this@MainActivity.startDiscovery()
        @JavascriptInterface fun stopDiscovery() = this@MainActivity.stopDiscovery()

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
                val result = try { pairing.pair(cleanHost, port, (port - 5).coerceAtLeast(1), pin) }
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

        @JavascriptInterface fun startStream(sessionUrl: String, riKeyHex: String, width: Int, height: Int, fps: Int, bitrate: Int) {
            val cleanUrl = sessionUrl.trim()
            if ((!cleanUrl.startsWith("rtsp://") && !cleanUrl.startsWith("rtspenc://")) ||
                !riKeyHex.matches(Regex("[0-9a-fA-F]{32}"))) return
            val riKey = ByteArray(16) { i -> riKeyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            runOnUiThread {
                streamClient?.stop()
                streamSurfaceView.visibility = android.view.View.VISIBLE
                webView.visibility = android.view.View.GONE
                val start = {
                    try {
                        val client = NovaStreamRtspClient(
                            cleanUrl, streamSurfaceView.holder.surface,
                            width.coerceIn(640, 3840), height.coerceIn(360, 2160),
                            fps.coerceIn(30, 120), bitrate.coerceIn(1, 200), riKey,
                            onStatus = { status ->
                                mainHandler.post {
                                    if (status.startsWith("Stream error:")) {
                                        streamSurfaceView.visibility = android.view.View.GONE
                                        webView.visibility = android.view.View.VISIBLE
                                    }
                                    if (::webView.isInitialized) webView.evaluateJavascript(
                                        "window.novaLinkOnStreamState && window.novaLinkOnStreamState(" + JSONObject.quote(status) + ")", null
                                    )
                                }
                            },
                            onStats = { packets, bytes ->
                                mainHandler.post {
                                    if (::webView.isInitialized) webView.evaluateJavascript(
                                        "window.novaLinkOnStreamStats && window.novaLinkOnStreamStats($packets,$bytes)", null
                                    )
                                }
                            }
                        )
                        streamClient = client
                        client.start()
                    } catch (e: Exception) {
                        streamSurfaceView.visibility = android.view.View.GONE
                        webView.visibility = android.view.View.VISIBLE
                        webView.evaluateJavascript(
                            "window.novaLinkOnStreamState && window.novaLinkOnStreamState(" + JSONObject.quote(e.message ?: "Unable to start video") + ")", null
                        )
                    }
                }
                if (streamSurfaceView.holder.surface.isValid) start() else pendingStreamStart = start
            }
        }

        @JavascriptInterface fun stopStream() {
            runOnUiThread {
                pendingStreamStart = null
                streamClient?.stop()
                streamClient = null
                streamSurfaceView.visibility = android.view.View.GONE
                webView.visibility = android.view.View.VISIBLE
            }
        }

        @JavascriptInterface fun startDesktop(host: String, httpPort: Int, width: Int, height: Int, fps: Int, bitrate: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253) return
            networkExecutor.execute {
                val result = try {
                    NovaStreamPairing(this@MainActivity).launchDesktop(
                        cleanHost, (httpPort - 5).coerceAtLeast(1), width.coerceIn(640, 3840), height.coerceIn(360, 2160),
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

    @Deprecated("Deprecated in Android API 33")
    override fun onBackPressed() {
        if (streamClient != null || streamSurfaceView.visibility == android.view.View.VISIBLE) {
            pendingStreamStart = null
            streamClient?.stop()
            streamClient = null
            streamSurfaceView.visibility = android.view.View.GONE
            webView.visibility = android.view.View.VISIBLE
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        stopDiscovery()
        streamClient?.stop()
        streamClient = null
        networkExecutor.shutdownNow()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
