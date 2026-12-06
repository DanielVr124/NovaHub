package com.novahub.app

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.view.SurfaceView
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Gravity
import android.widget.TextView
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
    private lateinit var inputDiagnosticsOverlay: TextView
    @Volatile private var inputDiagnosticsEnabled = false
    private val inputDiagnosticLines = ArrayDeque<String>()
    private var streamClient: NovaStreamRtspClient? = null
    private var pendingStreamStart: (() -> Unit)? = null
    private lateinit var wifiManager: WifiManager
    private lateinit var nsdManager: NsdManager
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var discoveryRunning = false
    @Volatile private var discoverySocket: DatagramSocket? = null
    private val discoveryExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discovered = linkedMapOf<String, JSONObject>()
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(8, 11, 24)
        window.navigationBarColor = Color.rgb(8, 11, 24)
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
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
        inputDiagnosticsOverlay = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.argb(225, 9, 15, 30))
            text = "Quest controller input diagnostics"
            visibility = android.view.View.GONE
            maxLines = 12
        }
        rootLayout.addView(inputDiagnosticsOverlay, FrameLayout.LayoutParams(
            dp(420), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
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
        nsdDiscoveryListener?.let {
            try { nsdManager.stopServiceDiscovery(it) } catch (_: Exception) { }
        }
        nsdDiscoveryListener = null
        discoveryRunning = false
        try { discoverySocket?.close() } catch (_: Exception) { }
        discoverySocket = null
        try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) { }
        multicastLock = null
    }

    /**
     * Preserve NovaLink's original mDNS discovery path. The PC host previously
     * advertised _nvstream._tcp.; keep listening for it while SSDP searches
     * directly for Sunshine so either discovery route can populate the list.
     */
    private fun startNsdDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                try { nsdManager.stopServiceDiscovery(this) } catch (_: Exception) { }
                if (nsdDiscoveryListener === this) nsdDiscoveryListener = null
            }
            override fun onDiscoveryStopped(serviceType: String) { }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                discovered.remove(serviceInfo.serviceName)
                sendHosts()
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_nvstream._tcp", ignoreCase = true)) return
                try {
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            // The mDNS port belongs to NovaLink's discovery advertisement,
                            // not necessarily Sunshine's HTTP control API. Always validate
                            // the PC's standard Sunshine endpoint and pass that port to pairing.
                            networkExecutor.execute {
                                val probe = try { SunshineHostClient.probe(host, 47989) }
                                    catch (_: Exception) { JSONObject().put("ok", false) }
                                if (!probe.optBoolean("ok")) return@execute
                                val item = JSONObject()
                                    .put("id", "sunshine:$host")
                                    .put("name", probe.optString("hostname").ifBlank {
                                        info.serviceName.removeSuffix("._nvstream._tcp")
                                    })
                                    .put("host", host)
                                    .put("port", probe.optInt("httpPort", 47989))
                                    .put("httpsPort", probe.optInt("httpsPort", 47984))
                                    .put("source", "discovered")
                                discovered[item.getString("id")] = item
                                sendHosts()
                            }
                        }
                    })
                } catch (_: Exception) { }
            }
        }
        nsdDiscoveryListener = listener
        try {
            nsdManager.discoverServices("_nvstream._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            nsdDiscoveryListener = null
        }
    }

    /**
     * Sunshine speaks GameStream's SSDP/UPnP discovery protocol. It does not
     * advertise NovaLink's private mDNS service, so search the LAN for the
     * MediaServer device and then verify each result against /serverinfo.
     */
    private fun startDiscovery() {
        stopDiscovery()
        discovered.clear()
        sendHosts()
        startNsdDiscovery()
        discoveryRunning = true
        try {
            multicastLock = wifiManager.createMulticastLock("NovaLink-Sunshine-Discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) { }

        discoveryExecutor.execute {
            val target = InetAddress.getByName("239.255.255.250")
            val query = (
                "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
            var socket: DatagramSocket? = null
            try {
                val activeSocket = DatagramSocket().apply { soTimeout = 1200; broadcast = true }
                socket = activeSocket
                discoverySocket = activeSocket
                val packet = DatagramPacket(query, query.size, target, 1900)
                repeat(3) {
                    if (!discoveryRunning) return@repeat
                    activeSocket.send(packet)
                    val until = System.currentTimeMillis() + 2600
                    while (discoveryRunning && System.currentTimeMillis() < until) {
                        try {
                            val buffer = ByteArray(8192)
                            val response = DatagramPacket(buffer, buffer.size)
                            activeSocket.receive(response)
                            val headers = String(response.data, 0, response.length, Charsets.ISO_8859_1)
                            val location = Regex("(?im)^LOCATION\\s*:\\s*(https?://[^\r\n]+)")
                                .find(headers)?.groupValues?.getOrNull(1)?.trim() ?: continue
                            val uri = try { URI(location) } catch (_: Exception) { continue }
                            val host = uri.host ?: response.address.hostAddress ?: continue
                            if (host.isBlank()) continue
                            val probe = SunshineHostClient.probe(host, 47989)
                            if (probe.optBoolean("ok")) {
                                val item = JSONObject()
                                    .put("id", "sunshine:$host")
                                    .put("name", probe.optString("hostname").ifBlank { host })
                                    .put("host", host)
                                    .put("port", probe.optInt("httpPort", 47989))
                                    .put("httpsPort", probe.optInt("httpsPort", 47984))
                                    .put("source", "discovered")
                                discovered[item.getString("id")] = item
                                sendHosts()
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            break
                        }
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('error')", null
                    )
                }
            } finally {
                try { socket?.close() } catch (_: Exception) { }
                if (discoverySocket === socket) discoverySocket = null
                mainHandler.post {
                    if (::webView.isInitialized && discoveryRunning) webView.evaluateJavascript(
                        "window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('ready')", null
                    )
                }
            }
        }
        mainHandler.post {
            if (::webView.isInitialized) webView.evaluateJavascript(
                "window.novaLinkDiscoveryState && window.novaLinkDiscoveryState('scanning')", null
            )
        }
    }

    inner class NovaLinkBridge {
        @JavascriptInterface fun setInputDiagnostics(enabled: Boolean) {
            runOnUiThread {
                inputDiagnosticsEnabled = enabled
                inputDiagnosticLines.clear()
                inputDiagnosticsOverlay.text = if (enabled) {
                    "Quest controller input test active\nPoint at this panel, press/hold the left Menu button, move both sticks, and squeeze triggers."
                } else {
                    "Quest controller input diagnostics"
                }
                inputDiagnosticsOverlay.visibility = if (enabled) android.view.View.VISIBLE else android.view.View.GONE
            }
        }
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

        @JavascriptInterface fun startPairing(host: String, port: Int, httpsPort: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535 || httpsPort !in 1..65535) return
            val pairing = NovaStreamPairing(this@MainActivity)
            val pin = pairing.newPin()
            mainHandler.post {
                if (::webView.isInitialized) webView.evaluateJavascript(
                    "window.novaLinkPairingPreparing && window.novaLinkPairingPreparing()", null
                )
            }
            networkExecutor.execute {
                val result = try {
                    pairing.pair(cleanHost, port, httpsPort, pin) {
                        mainHandler.post {
                            if (::webView.isInitialized) webView.evaluateJavascript(
                                "window.novaLinkPairingStarted && window.novaLinkPairingStarted(" + JSONObject.quote(pin) + ")", null
                            )
                        }
                    }
                }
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

        @JavascriptInterface fun isHostPaired(host: String): Boolean {
            val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
            return cleanHost.isNotBlank() && NovaStreamPairing(this@MainActivity).isPaired(cleanHost)
        }

        @JavascriptInterface fun startDesktop(host: String, httpPort: Int, httpsPort: Int, width: Int, height: Int, fps: Int, bitrate: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253) return
            networkExecutor.execute {
                val result = try {
                    NovaStreamPairing(this@MainActivity).launchDesktop(
                        cleanHost, httpsPort.coerceIn(1, 65535), width.coerceIn(640, 3840), height.coerceIn(360, 2160),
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun recordInputDiagnostic(message: String) {
        if (!inputDiagnosticsEnabled || !::inputDiagnosticsOverlay.isInitialized) return
        runOnUiThread {
            if (!inputDiagnosticsEnabled) return@runOnUiThread
            inputDiagnosticLines.addLast(message)
            while (inputDiagnosticLines.size > 10) inputDiagnosticLines.removeFirst()
            inputDiagnosticsOverlay.text = inputDiagnosticLines.joinToString("\n")
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputDiagnosticsEnabled) {
            recordInputDiagnostic(
                "KEY ${KeyEvent.keyCodeToString(event.keyCode)} ${if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"} repeat=${event.repeatCount} source=0x${event.source.toString(16)} device=${event.device?.name ?: "?"}"
            )
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (inputDiagnosticsEnabled) {
            recordInputDiagnostic(
                "MOTION action=${event.actionMasked} source=0x${event.source.toString(16)} x=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_X))} y=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_Y))} rx=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RX))} ry=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RY))} z=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_Z))} rz=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RZ))} lt=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_LTRIGGER))} rt=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RTRIGGER))} h=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_HSCROLL))} v=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_VSCROLL))}"
            )
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (inputDiagnosticsEnabled && event.actionMasked in setOf(
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP,
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_EXIT
            )) {
            recordInputDiagnostic(
                "TOUCH action=${event.actionMasked} source=0x${event.source.toString(16)} x=${"%.1f".format(event.x)} y=${"%.1f".format(event.y)} device=${event.device?.name ?: "?"}"
            )
        }
        return super.dispatchTouchEvent(event)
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
