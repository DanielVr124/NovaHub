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
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.view.SurfaceView
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.view.Gravity
import android.widget.TextView
import android.widget.LinearLayout
import java.util.concurrent.ConcurrentHashMap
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
    private lateinit var phoneOverlay: FrameLayout
    private lateinit var phoneSurfaceView: SurfaceView
    private lateinit var phoneStopButton: TextView
    private lateinit var phoneFullscreenButton: TextView
    private var phoneClient: PhoneMirrorClient? = null
    private var pendingPhoneStart: (() -> Unit)? = null
    private var phoneVideoWidth = 0
    private var phoneVideoHeight = 0
    private var phoneMirrorFullscreen = false
    private val phoneExecutor = Executors.newSingleThreadExecutor()
    private lateinit var inputDiagnosticsOverlay: TextView
    // Identifies the current stream so a superseded client cannot tear down a live one.
    @Volatile private var streamGeneration = 0
    @Volatile private var inputDiagnosticsEnabled = false
    private val inputDiagnosticLines = ArrayDeque<String>()
    @Volatile private var gamepadMode = false
    @Volatile private var sessionMenuOpen = false
    private var menuButtonDown = false
    private var menuLongPressTriggered = false
    private var gamepadButtons = 0
    private var leftStickX=0f; private var leftStickY=0f; private var rightStickX=0f; private var rightStickY=0f
    private var leftTrigger=0; private var rightTrigger=0
    private var leftTriggerAxisUsed=false; private var rightTriggerAxisUsed=false
    private var mouseLeftButtonDown=false
    private var mouseRightButtonDown=false
    private var streamWidth=1920; private var streamHeight=1080
    private var pendingMouseX=0; private var pendingMouseY=0; private var mouseMovePending=false
    private var lastStickScrollAt=0L
    private val menuLongPressRunnable=Runnable { if(menuButtonDown && streamClient!=null){menuLongPressTriggered=true;toggleInputMode()} }
    private val mouseExecutor = Executors.newSingleThreadExecutor()
    private val mouseSendLock = Any()
    @Volatile private var mouseSendQueued = false
    @Volatile private var lastMouseSendAt = 0L
    // Wheel notches are emitted as whole units; Moonlight counts 120 units per notch.
    private var scrollAccumulatorY = 0f
    private var scrollAccumulatorX = 0f
    // Two-finger drag scrolls the PC. A phone has no wheel and no controller, so
    // this is its only scroll gesture.
    private var touchScrollActive = false
    private var touchScrollLastX = 0f
    private var touchScrollLastY = 0f
    private var touchScrollRemainderX = 0f
    private var touchScrollRemainderY = 0f
    private var streamClient: NovaStreamMoonlightClient? = null
    private var pendingStreamStart: (() -> Unit)? = null
    private var currentStreamStarter: (() -> Unit)? = null
    private lateinit var wifiManager: WifiManager
    private lateinit var nsdManager: NsdManager
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var discoveryRunning = false
    @Volatile private var discoverySocket: DatagramSocket? = null
    private val discoveryExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discovered = ConcurrentHashMap<String, JSONObject>()
    private val nsdResolvedHosts = ConcurrentHashMap<String,String>()
    private val networkExecutor = Executors.newSingleThreadExecutor()
    // Keep desktop launch independent from background discovery/probe requests.
    private val desktopLaunchExecutor = Executors.newSingleThreadExecutor()
    private val sessionControlExecutor = Executors.newSingleThreadExecutor()
    private val activeRemoteSessions = ConcurrentHashMap<String, Pair<Int, Int>>()

    // In-session diagnostics overlay: Android reports battery and thermal state, the
    // Moonlight client reports stream rates. One sample per second while streaming.
    private val batteryManager by lazy { getSystemService(Context.BATTERY_SERVICE) as BatteryManager }
    private val powerManager by lazy { getSystemService(Context.POWER_SERVICE) as PowerManager }
    private val diagnosticsTicker = object : Runnable {
        override fun run() {
            val client = streamClient ?: return
            pushStreamDiagnostics(client.sampleMetrics())
            mainHandler.postDelayed(this, 1000L)
        }
    }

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
                val restart = pendingStreamStart
                pendingStreamStart = null
                if (restart == null) return
                // Sunshine needs a moment to release the previous RTSP and control
                // session; restarting instantly fails Moonlight's control-stream stage.
                NovaLinkLog.add("video surface recreated; restarting the stream")
                mainHandler.postDelayed({ if (streamClient == null) restart() }, 700)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                val restart = currentStreamStarter
                NovaLinkLog.add("video surface destroyed; stopping the stream")
                streamClient?.stop()
                streamClient = null
                pendingStreamStart = restart
            }
        })

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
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

        // Phone mirroring renders to its own SurfaceView above the web UI. It stays a
        // corner picture-in-picture during desktop streaming and can fill the panel.
        phoneSurfaceView = SurfaceView(this)
        // Composite above the desktop SurfaceView but still below the window, so the
        // picture-in-picture is visible over a live stream and its buttons stay on top.
        phoneSurfaceView.setZOrderMediaOverlay(true)
        phoneSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val begin = pendingPhoneStart
                pendingPhoneStart = null
                begin?.invoke()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // stopPhoneMirror() hides this overlay, which destroys the surface
                // again; only a running session is worth acting on.
                if (phoneClient == null) return
                NovaLinkLog.add("phone mirror surface destroyed; stopping the mirror")
                stopPhoneMirror()
            }
        })
        phoneOverlay = FrameLayout(this).apply {
            visibility = android.view.View.GONE
            setBackgroundColor(Color.rgb(4, 7, 16))
            // Swallow taps that miss a button so they cannot reach the page underneath.
            setOnTouchListener { _, _ -> true }
            addView(phoneSurfaceView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        phoneFullscreenButton = TextView(this).apply {
            text = "\u2922"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 17f
            setBackgroundColor(Color.argb(185, 12, 20, 38))
            setOnClickListener { setPhoneMirrorFullscreen(!phoneMirrorFullscreen) }
        }
        phoneStopButton = TextView(this).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 17f
            setBackgroundColor(Color.argb(185, 96, 18, 32))
            setOnClickListener { stopPhoneMirror() }
        }
        phoneOverlay.addView(phoneFullscreenButton, FrameLayout.LayoutParams(
            dp(40), dp(40), Gravity.TOP or Gravity.END
        ).apply { setMargins(0, dp(8), dp(56), 0) })
        phoneOverlay.addView(phoneStopButton, FrameLayout.LayoutParams(
            dp(40), dp(40), Gravity.TOP or Gravity.END
        ).apply { setMargins(0, dp(8), dp(8), 0) })
        rootLayout.addView(phoneOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        // Mirror every log line into the page so the Quest UI can show it live.
        NovaLinkLog.sink = { line ->
            mainHandler.post {
                if (::webView.isInitialized) webView.evaluateJavascript(
                    "window.novaLinkOnLog && window.novaLinkOnLog(" + JSONObject.quote(line) + ")", null
                )
            }
        }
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
        val payload = JSONArray(discovered.values.sortedBy { it.optString("name") }).toString()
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
                nsdResolvedHosts.remove(serviceInfo.serviceName)?.let { discovered.remove("sunshine:$it") }
                sendHosts()
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_nvstream._tcp", ignoreCase = true)) return
                try {
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            nsdResolvedHosts[info.serviceName]=host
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
        nsdResolvedHosts.clear()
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
                    if (!discoveryRunning) return@execute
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
        @JavascriptInterface fun startDiscovery() {
            NovaLinkLog.add("discovery requested")
            this@MainActivity.startDiscovery()
        }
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
            NovaLinkLog.add("pairing requested: $cleanHost http=$port https=$httpsPort")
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

        @JavascriptInterface fun startStream(
            host: String, sessionUrl: String, riKeyHex: String, riKeyId: Int,
            appVersion: String, gfeVersion: String, codecSupport: Int,
            width: Int, height: Int, fps: Int, bitrate: Int, remote: Boolean
        ) {
            val cleanHost = host.trim()
            val cleanUrl = sessionUrl.trim()
            // Never fail silently: the UI hides every text element once streaming mode
            // starts, so a dropped request would look like a frozen screen.
            val invalid = when {
                cleanHost.isBlank() || cleanHost.length > 253 -> "invalid host address"
                !cleanUrl.startsWith("rtsp://") && !cleanUrl.startsWith("rtspenc://") ->
                    "unusable session URL \"" + cleanUrl.take(120) + "\""
                !riKeyHex.matches(Regex("[0-9a-fA-F]{32}")) -> "invalid remote-input key"
                appVersion.isBlank() -> "missing Sunshine app version"
                else -> null
            }
            if (invalid != null) {
                NovaLinkLog.error("startStream rejected: $invalid")
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnStreamState && window.novaLinkOnStreamState(" +
                            JSONObject.quote("Stream error: $invalid") + ")", null
                    )
                }
                return
            }
            val riKey = ByteArray(16) { i -> riKeyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            runOnUiThread {
                if (streamClient != null) {
                    // A second start while one is live used to fail Moonlight's control
                    // stage and then tear down the working client. Refuse it instead.
                    NovaLinkLog.add("startStream ignored: a stream is already active")
                    return@runOnUiThread
                }
                val generation = ++streamGeneration
                gamepadMode=false;gamepadButtons=0
                leftStickX=0f;leftStickY=0f;rightStickX=0f;rightStickY=0f
                leftTrigger=0;rightTrigger=0;leftTriggerAxisUsed=false;rightTriggerAxisUsed=false
                streamWidth=width.coerceIn(640,3840);streamHeight=height.coerceIn(360,2160)
                sessionMenuOpen = false
                streamSurfaceView.visibility = android.view.View.VISIBLE
                // Keep the page invisible behind the video. A full-screen WebView drawn
                // over a SurfaceView forces the window to composite both layers on every
                // frame, which lowers the frame rate. The page is made visible again only
                // while the session menu is open.
                webView.visibility = android.view.View.INVISIBLE
                webView.evaluateJavascript("window.novaLinkStreamingMode && window.novaLinkStreamingMode(true)", null)
                val start = {
                    try {
                        val client = NovaStreamMoonlightClient(
                            cleanHost, appVersion, gfeVersion, cleanUrl, codecSupport,
                            streamWidth, streamHeight, fps.coerceIn(1,120),
                            bitrate.coerceIn(1,200), remote, riKey, riKeyId,
                            streamSurfaceView.holder.surface,
                            onStatus = { status ->
                                NovaLinkLog.add("stream: $status")
                                mainHandler.post {
                                    if (generation != streamGeneration) {
                                        NovaLinkLog.add("stream (superseded, ignored): $status")
                                        return@post
                                    }
                                    if (status.startsWith("Stream error:")) {
                                        currentStreamStarter = null
                                        pendingStreamStart = null
                                        // The core remains initialized after a remote termination
                                        // or decoder failure. Stop it before dropping the client ref.
                                        streamClient?.stop()
                                        streamClient = null
                                        stopDiagnosticsTicker()
                                        gamepadMode = false
                                        sessionMenuOpen = false
                                        streamSurfaceView.visibility = android.view.View.GONE
                                        webView.visibility = android.view.View.VISIBLE
                                        webView.evaluateJavascript("window.novaLinkStreamingMode && window.novaLinkStreamingMode(false)", null)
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
                        startDiagnosticsTicker()
                    } catch (e: Throwable) {
                        // A missing or unloadable .so surfaces as an Error, which would
                        // otherwise crash the UI thread instead of reporting the cause.
                        NovaLinkLog.error("stream start failed", e)
                        stopDiagnosticsTicker()
                        sessionMenuOpen = false
                        streamSurfaceView.visibility = android.view.View.GONE
                        webView.visibility = android.view.View.VISIBLE
                        webView.evaluateJavascript("window.novaLinkStreamingMode && window.novaLinkStreamingMode(false)", null)
                        webView.evaluateJavascript(
                            "window.novaLinkOnStreamState && window.novaLinkOnStreamState(" + JSONObject.quote(e.message ?: "Unable to start Moonlight") + ")", null
                        )
                    }
                }
                currentStreamStarter = start
                if (streamSurfaceView.holder.surface.isValid) start() else pendingStreamStart = start
            }
        }

        @JavascriptInterface fun stopStream() { runOnUiThread { stopActiveStream() } }

        @JavascriptInterface fun pairPhone(host: String, port: Int, code: String) {
            val cleanHost = host.trim()
            val cleanCode = code.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535 || !cleanCode.matches(Regex("\\d{6}"))) {
                NovaLinkLog.add("phone pairing rejected: invalid address, port or code")
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkPhonePairState && window.novaLinkPhonePairState(false," +
                            JSONObject.quote("Enter the phone's address, pairing port and 6-digit code.") + ")", null
                    )
                }
                return
            }
            NovaLinkLog.add("phone pairing requested: $cleanHost pairingPort=$port")
            phoneExecutor.execute {
                val result = try {
                    PhoneMirrorClient.pair(applicationContext, cleanHost, port, cleanCode)
                    JSONObject().put("ok", true)
                        .put("message", "Paired with $cleanHost. Now enter the Wireless debugging connect port and start mirroring.")
                } catch (t: Throwable) {
                    NovaLinkLog.error("phone pairing failed", t)
                    JSONObject().put("ok", false)
                        .put("message", t.message ?: "Pairing with the phone failed.")
                }
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkPhonePairState && window.novaLinkPhonePairState(" +
                            result.optBoolean("ok") + "," + JSONObject.quote(result.optString("message")) + ")", null
                    )
                }
            }
        }

        @JavascriptInterface fun startPhoneMirror(host: String, port: Int, maxSize: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253 || port !in 1..65535) {
                NovaLinkLog.add("phone mirror rejected: invalid address or connect port")
                return
            }
            runOnUiThread {
                this@MainActivity.startPhoneMirror(cleanHost, port, if (maxSize >= 1920) 1920 else 1280)
            }
        }

        @JavascriptInterface fun stopPhoneMirror() { runOnUiThread { this@MainActivity.stopPhoneMirror() } }

        @JavascriptInterface fun setPhoneMirrorFullscreen(fullscreen: Boolean) {
            runOnUiThread { this@MainActivity.setPhoneMirrorFullscreen(fullscreen) }
        }
        @JavascriptInterface fun openSessionMenu() {
            runOnUiThread {
                if (streamClient == null || sessionMenuOpen) return@runOnUiThread
                toggleSessionMenu("on-screen button")
            }
        }
        @JavascriptInterface fun closeSessionMenu() {
            runOnUiThread {
                sessionMenuOpen = false
                webView.evaluateJavascript("window.novaLinkSessionMenu && window.novaLinkSessionMenu(false)", null)
            }
        }
        @JavascriptInterface fun toggleInputModeFromMenu() {
            runOnUiThread {
                toggleInputMode()
                webView.evaluateJavascript("window.novaLinkInputModeChanged && window.novaLinkInputModeChanged(" + JSONObject.quote(if (gamepadMode) "Gamepad Mode" else "Mouse Mode") + ")", null)
            }
        }
        @JavascriptInterface fun sendText(text: String) {
            if (streamClient == null) return
            text.take(512).forEach { character ->
                val mapping = GameStreamInput.textKey(character) ?: return@forEach
                val down = GameStreamInput.keyboard(mapping.first, true, mapping.second) ?: return@forEach
                val up = GameStreamInput.keyboard(mapping.first, false, mapping.second) ?: return@forEach
                streamClient?.sendKeyboard(down)
                streamClient?.sendKeyboard(up)
            }
        }
        @JavascriptInterface fun sendTextKey(androidKeyCode: Int) {
            if (streamClient == null) return
            val down = GameStreamInput.keyboard(androidKeyCode, true) ?: return
            val up = GameStreamInput.keyboard(androidKeyCode, false) ?: return
            streamClient?.sendKeyboard(down)
            streamClient?.sendKeyboard(up)
        }

        @JavascriptInterface fun isHostPaired(host: String): Boolean {
            val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
            return cleanHost.isNotBlank() && NovaStreamPairing(this@MainActivity).isPaired(cleanHost)
        }

        @JavascriptInterface fun startDesktop(host: String, httpPort: Int, httpsPort: Int, width: Int, height: Int, fps: Int, bitrate: Int) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || cleanHost.length > 253) return
            NovaLinkLog.add(
                "desktop launch requested: $cleanHost http=$httpPort https=$httpsPort " +
                    "${width}x${height}@${fps}fps ${bitrate}Mbps"
            )
            desktopLaunchExecutor.execute {
                activeRemoteSessions[cleanHost] = httpPort.coerceIn(1, 65535) to httpsPort.coerceIn(1, 65535)
                val result = try {
                    NovaStreamPairing(this@MainActivity).launchDesktop(
                        cleanHost, httpPort.coerceIn(1, 65535), httpsPort.coerceIn(1, 65535), width.coerceIn(640, 3840), height.coerceIn(360, 2160),
                        fps.coerceIn(1, 120), bitrate.coerceIn(1, 200)
                    ) { stage ->
                        NovaLinkLog.add("launch: $stage")
                        mainHandler.post {
                            if (::webView.isInitialized) webView.evaluateJavascript(
                                "window.novaLinkDesktopLaunchProgress && window.novaLinkDesktopLaunchProgress(" +
                                    JSONObject.quote(stage) + ")", null
                            )
                        }
                    }
                } catch (e: Throwable) {
                    // Catch Throwable, not Exception: this runs on the launch executor, so
                    // an Error here would silently kill the task and freeze the last stage
                    // message on screen with no way for the user to see what happened.
                    NovaLinkLog.error("launch failed", e)
                    JSONObject().put("ok", false).put("host", cleanHost)
                        .put("message", e.message ?: (e.javaClass.simpleName + " during desktop launch"))
                }
                mainHandler.post {
                    if (::webView.isInitialized) webView.evaluateJavascript(
                        "window.novaLinkOnDesktopLaunched && window.novaLinkOnDesktopLaunched(" + result.toString() + ")", null
                    )
                }
            }
        }

        /** Records a JavaScript exception so UI-side failures are never silent. */
        @JavascriptInterface fun reportJsError(message: String, source: String, line: Int) {
            NovaLinkLog.error(
                "JS error: " + message.take(300) +
                    (if (source.isNotBlank()) " (" + source.substringAfterLast('/') + ":" + line + ")" else "")
            )
        }

        @JavascriptInterface fun getLogs(): String = NovaLinkLog.dump()
        @JavascriptInterface fun clearLogs() { NovaLinkLog.clear() }

        /** Copies the whole log to the system clipboard so it can be pasted elsewhere. */
        @JavascriptInterface fun copyLogs(): Boolean {
            val text = NovaLinkLog.dump()
            if (text.isBlank()) return false
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NovaLink log", text))
                true
            } catch (e: Exception) {
                NovaLinkLog.error("clipboard unavailable", e)
                false
            }
        }

        /** Copies the diagnostics report the overlay builds on a long press. */
        @JavascriptInterface fun copyDiagnosticsReport(text: String): Boolean {
            val clean = text.trim()
            if (clean.isEmpty() || clean.length > 20_000) return false
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NovaLink diagnostics", clean))
                true
            } catch (e: Exception) {
                NovaLinkLog.error("diagnostics clipboard unavailable", e)
                false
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

    private fun startDiagnosticsTicker() {
        mainHandler.removeCallbacks(diagnosticsTicker)
        mainHandler.postDelayed(diagnosticsTicker, 700L)
    }

    private fun stopDiagnosticsTicker() {
        mainHandler.removeCallbacks(diagnosticsTicker)
        if (::webView.isInitialized) webView.evaluateJavascript(
            "window.novaLinkOnStreamDiagnostics && window.novaLinkOnStreamDiagnostics({streaming:false})", null
        )
    }

    /** Headset battery percentage, or -1 when Android does not report it. */
    private fun batteryPercent(): Int = try {
        batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    } catch (_: Exception) { -1 }

    /** Android thermal status: 0 nominal, 1 light, 2 moderate, 3+ severe or worse. */
    private fun thermalStatus(): Int = try {
        if (android.os.Build.VERSION.SDK_INT >= 29) powerManager.currentThermalStatus else 0
    } catch (_: Exception) { 0 }

    /**
     * Pushes one diagnostics sample to the session menu. Latency is the only
     * estimate: half the measured round trip plus one frame interval at the
     * negotiated frame rate. Every other field is a measurement.
     */
    private fun pushStreamDiagnostics(metrics: StreamMetrics) {
        val rtt = metrics.rttMs
        val frameMs = 1000.0 / metrics.fps.coerceAtLeast(1)
        val payload = JSONObject()
            .put("streaming", true)
            .put("width", metrics.width)
            .put("height", metrics.height)
            .put("fps", metrics.fps)
            .put("renderFps", metrics.renderFps.toDouble())
            .put("decodeFps", metrics.decodeFps.toDouble())
            .put("bitrateMbps", metrics.bitrateMbps.toDouble())
            .put("rttMs", rtt)
            .put("latencyMs", if (rtt > 0) Math.round(rtt / 2.0 + frameMs) else 0)
            .put("lossPct", metrics.packetLossPercent.toDouble())
            .put("battery", batteryPercent())
            .put("thermal", thermalStatus())
        if (::webView.isInitialized) webView.evaluateJavascript(
            "window.novaLinkOnStreamDiagnostics && window.novaLinkOnStreamDiagnostics(" + payload + ")", null
        )
    }

    private fun updateStreamChrome() { /* Stream view intentionally has no on-screen toolbar. */ }
    /**
     * Toggles the in-session drawer and records which input opened it, so a binding
     * that never fires is visible in the diagnostics log instead of a silent no-op.
     */
    private fun toggleSessionMenu(source: String) {
        sessionMenuOpen = !sessionMenuOpen
        NovaLinkLog.add("session menu " + (if (sessionMenuOpen) "opened" else "closed") + " (" + source + ")")
        if (!::webView.isInitialized) return
        webView.visibility = if (sessionMenuOpen || streamClient == null) android.view.View.VISIBLE else android.view.View.INVISIBLE
        webView.evaluateJavascript(
            "window.novaLinkSessionMenu && window.novaLinkSessionMenu(" + sessionMenuOpen + ")", null
        )
        webView.evaluateJavascript(
            "window.novaLinkInputModeChanged && window.novaLinkInputModeChanged(" +
                JSONObject.quote(if (gamepadMode) "Gamepad Mode" else "Mouse Mode") + ")", null
        )
    }
    private fun toggleInputMode(){
        if(streamClient==null)return
        flushMousePosition()
        if(gamepadMode){sendNeutralGamepad();gamepadMode=false}
        else {if(mouseLeftButtonDown)streamClient?.sendMouseButton(1,false);mouseLeftButtonDown=false;if(mouseRightButtonDown)streamClient?.sendMouseButton(2,false);mouseRightButtonDown=false;gamepadButtons=0;leftStickX=0f;leftStickY=0f;rightStickX=0f;rightStickY=0f;leftTrigger=0;rightTrigger=0;gamepadMode=true;sendGamepadState()}
        updateStreamChrome()
        if (sessionMenuOpen && ::webView.isInitialized) webView.evaluateJavascript("window.novaLinkInputModeChanged && window.novaLinkInputModeChanged(" + JSONObject.quote(if (gamepadMode) "Gamepad Mode" else "Mouse Mode") + ")", null)
    }
    private fun sendNeutralGamepad(){gamepadButtons=0;leftStickX=0f;leftStickY=0f;rightStickX=0f;rightStickY=0f;leftTrigger=0;rightTrigger=0;streamClient?.sendGamepadState(0,0,0,0,0,0,0)}
    private fun sendGamepadState(){streamClient?.sendGamepadState(gamepadButtons,leftTrigger,rightTrigger,GameStreamInput.axisToShort(leftStickX),GameStreamInput.axisToShort(leftStickY,true),GameStreamInput.axisToShort(rightStickX),GameStreamInput.axisToShort(rightStickY,true))}
    /**
     * The remote cursor is positioned absolutely, so only the newest sample matters.
     * Encrypting and queueing every pointer sample synchronously on the UI thread made
     * the cursor move in visible steps, so samples are coalesced and sent on their own
     * thread at no more than 125 Hz.
     */
    private fun queueMousePosition(x: Float, y: Float) {
        val w = streamSurfaceView.width.coerceAtLeast(1)
        val h = streamSurfaceView.height.coerceAtLeast(1)
        pendingMouseX = ((x / w) * (streamWidth - 1)).toInt().coerceIn(0, streamWidth - 1)
        pendingMouseY = ((y / h) * (streamHeight - 1)).toInt().coerceIn(0, streamHeight - 1)
        mouseMovePending = true
        synchronized(mouseSendLock) {
            if (mouseSendQueued) return
            mouseSendQueued = true
        }
        mouseExecutor.execute {
            try {
                val wait = 8L - (android.os.SystemClock.uptimeMillis() - lastMouseSendAt)
                if (wait > 0) Thread.sleep(wait)
                lastMouseSendAt = android.os.SystemClock.uptimeMillis()
                synchronized(mouseSendLock) { mouseSendQueued = false }
                if (!mouseMovePending) return@execute
                mouseMovePending = false
                val client = streamClient ?: return@execute
                client.sendMousePosition(pendingMouseX, pendingMouseY)
            } catch (_: InterruptedException) {
            }
        }
    }

    /** Sends the newest position right away so a button press happens where the pointer is. */
    private fun flushMousePosition() {
        if (!mouseMovePending) return
        mouseMovePending = false
        streamClient?.sendMousePosition(pendingMouseX, pendingMouseY)
    }

    /**
     * One wheel notch is 120 units in the GameStream protocol. The previous factor sent
     * up to eight notches per pointer sample and truncated fractional stick deflection
     * to zero, which is why scrolling jumped in steps.
     */
    private fun sendStickScroll(x: Float, y: Float) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastStickScrollAt < 16) return
        lastStickScrollAt = now
        if (kotlin.math.abs(y) > 0.16f) scrollAccumulatorY += -y * 0.3f else scrollAccumulatorY = 0f
        if (kotlin.math.abs(x) > 0.16f) scrollAccumulatorX += x * 0.3f else scrollAccumulatorX = 0f
        val notchesY = scrollAccumulatorY.toInt().coerceIn(-3, 3)
        if (notchesY != 0) {
            scrollAccumulatorY -= notchesY
            streamClient?.sendVerticalScroll(notchesY)
        }
        val notchesX = scrollAccumulatorX.toInt().coerceIn(-3, 3)
        if (notchesX != 0) {
            scrollAccumulatorX -= notchesX
            streamClient?.sendHorizontalScroll(notchesX)
        }
    }
    /**
     * The right thumbstick scrolls the PC. Quest firmware may report both
     * controllers as one device (right stick on AXIS_RX/AXIS_RY) or as a separate
     * "Right" device (its own stick on AXIS_X/AXIS_Y). Any device name that matched
     * neither was ignored, so the stick scrolled nothing.
     */
    private fun scrollStickAxes(event:MotionEvent):Pair<Int,Int>?{
        val device=event.device?:return null
        val name=device.name?.lowercase().orEmpty()
        val hasRightStick=device.getMotionRange(MotionEvent.AXIS_RX)!=null&&
            device.getMotionRange(MotionEvent.AXIS_RY)!=null
        return when{
            name.contains("right")->MotionEvent.AXIS_X to MotionEvent.AXIS_Y
            name.contains("left")->if(hasRightStick)MotionEvent.AXIS_RX to MotionEvent.AXIS_RY else null
            hasRightStick->MotionEvent.AXIS_RX to MotionEvent.AXIS_RY
            else->MotionEvent.AXIS_X to MotionEvent.AXIS_Y
        }
    }
    /** Average position of every finger, used for the two-finger scroll gesture. */
    private fun averageTouch(event:MotionEvent,axis:Int):Float{
        var total=0f
        for(index in 0 until event.pointerCount)total+=event.getAxisValue(axis,index)
        return total/event.pointerCount.coerceAtLeast(1)
    }
    /**
     * Two-finger drag scrolls the PC, the same way a touchpad does. The gesture is
     * swallowed as a whole so its first finger never becomes a click on the PC.
     */
    private fun handleTouchScroll(event:MotionEvent):Boolean{
        when(event.actionMasked){
            MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_MOVE->{
                val x=averageTouch(event,MotionEvent.AXIS_X)
                val y=averageTouch(event,MotionEvent.AXIS_Y)
                if(!touchScrollActive){
                    touchScrollActive=true
                    touchScrollLastX=x;touchScrollLastY=y
                    touchScrollRemainderX=0f;touchScrollRemainderY=0f
                    return true
                }
                val step=40f*resources.displayMetrics.density
                touchScrollRemainderY+=(y-touchScrollLastY)/step
                touchScrollRemainderX+=(x-touchScrollLastX)/step
                touchScrollLastX=x;touchScrollLastY=y
                val notchesY=touchScrollRemainderY.toInt()
                if(notchesY!=0){touchScrollRemainderY-=notchesY;streamClient?.sendVerticalScroll(notchesY)}
                val notchesX=touchScrollRemainderX.toInt()
                if(notchesX!=0){touchScrollRemainderX-=notchesX;streamClient?.sendHorizontalScroll(notchesX)}
            }
            MotionEvent.ACTION_POINTER_UP->{
                // One finger is still down; move the anchor so the picture does not jump.
                touchScrollLastX=averageTouch(event,MotionEvent.AXIS_X)
                touchScrollLastY=averageTouch(event,MotionEvent.AXIS_Y)
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->{
                touchScrollActive=false
                touchScrollRemainderX=0f;touchScrollRemainderY=0f
            }
        }
        return true
    }
    private fun controllerSide(event:MotionEvent):Int{val name=event.device?.name?.lowercase().orEmpty();return when{ name.contains("left")->-1;name.contains("right")->1;else->0 }}
    private fun readTrigger(event:MotionEvent,preferred:Int,fallback:Int,left:Boolean):Int{
        var axis=preferred;var range=event.device?.getMotionRange(axis,InputDevice.SOURCE_JOYSTICK)?:event.device?.getMotionRange(axis,InputDevice.SOURCE_GAMEPAD)
        if(range==null){axis=fallback;range=event.device?.getMotionRange(axis,InputDevice.SOURCE_JOYSTICK)?:event.device?.getMotionRange(axis,InputDevice.SOURCE_GAMEPAD)}
        val raw=event.getAxisValue(axis)
        if(range!=null&&range.min<0f){if(raw!=0f){if(left)leftTriggerAxisUsed=true else rightTriggerAxisUsed=true};val used=if(left)leftTriggerAxisUsed else rightTriggerAxisUsed;return if(used)GameStreamInput.triggerToByte((raw+1f)/2f)else 0}
        return GameStreamInput.triggerToByte(raw)
    }
    private fun stopActiveStream(){
        NovaLinkLog.add("stopping stream")
        streamGeneration++
        flushMousePosition();mouseMovePending=false
        mainHandler.removeCallbacks(menuLongPressRunnable);menuButtonDown=false;sessionMenuOpen=false
        stopDiagnosticsTicker()
        currentStreamStarter=null;pendingStreamStart=null
        if(mouseLeftButtonDown)streamClient?.sendMouseButton(1,false);mouseLeftButtonDown=false
        if(mouseRightButtonDown)streamClient?.sendMouseButton(2,false);mouseRightButtonDown=false
        if(gamepadMode)sendNeutralGamepad()
        streamClient?.stop();streamClient=null;gamepadMode=false
        streamSurfaceView.visibility=android.view.View.GONE;webView.visibility=android.view.View.VISIBLE;updateStreamChrome()
        if(::webView.isInitialized){
            webView.evaluateJavascript("window.novaLinkStreamingMode && window.novaLinkStreamingMode(false)",null)
            webView.evaluateJavascript("window.novaLinkSessionTerminationProgress && window.novaLinkSessionTerminationProgress('Sending Moonlight Quit Session to Sunshine…')",null)
        }
        val sessions=activeRemoteSessions.entries.map { it.key to it.value }
        if(sessions.isEmpty()){
            if(::webView.isInitialized)webView.evaluateJavascript("window.novaLinkSessionsEnded && window.novaLinkSessionsEnded(true,'No active remote sessions were recorded.')",null)
            return
        }
        sessionControlExecutor.execute {
            val results=mutableListOf<String>()
            var allEnded=true
            sessions.forEach { (host,ports) ->
                try {
                    NovaStreamPairing(this@MainActivity).quitDesktop(host,ports.first,ports.second)
                    activeRemoteSessions.remove(host,ports)
                    results.add("$host: Moonlight session ended")
                } catch(e:Exception) {
                    allEnded=false
                    results.add("$host: ${e.message ?: "Quit Session failed"}")
                }
            }
            val message=JSONObject.quote(results.joinToString("\\n"))
            mainHandler.post {
                if(::webView.isInitialized)webView.evaluateJavascript(
                    "window.novaLinkSessionsEnded && window.novaLinkSessionsEnded($allEnded,$message)",null
                )
            }
        }
    }
    /** Sizes the phone view: a bottom-right picture-in-picture, or the whole panel. */
    private fun applyPhoneOverlayLayout() {
        if (!::phoneOverlay.isInitialized) return
        val metrics = resources.displayMetrics
        if (phoneMirrorFullscreen) {
            phoneOverlay.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            // Letterbox the picture instead of stretching it to the panel's shape.
            val (width, height) = fittedVideoSize(metrics.widthPixels, metrics.heightPixels)
            phoneSurfaceView.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        } else {
            val maxWidth = (metrics.widthPixels * 0.34f).toInt().coerceAtLeast(dp(200))
            val maxHeight = (metrics.heightPixels * 0.52f).toInt().coerceAtLeast(dp(120))
            val (width, height) = fittedVideoSize(maxWidth, maxHeight)
            phoneOverlay.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(12), dp(12), dp(12), dp(12))
            }
            phoneSurfaceView.layoutParams = FrameLayout.LayoutParams(width, height)
        }
        phoneFullscreenButton.text = if (phoneMirrorFullscreen) "\u2921" else "\u2922"
    }

    /** Largest size that keeps the phone's aspect ratio inside the given box. */
    private fun fittedVideoSize(maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
        val aspectKnown = phoneVideoWidth > 0 && phoneVideoHeight > 0
        var width = maxWidth
        var height = if (aspectKnown) (width.toLong() * phoneVideoHeight / phoneVideoWidth).toInt() else width * 9 / 16
        if (height > maxHeight) {
            height = maxHeight
            width = if (aspectKnown) (height.toLong() * phoneVideoWidth / phoneVideoHeight).toInt() else height * 16 / 9
        }
        return width.coerceAtLeast(1) to height.coerceAtLeast(1)
    }

    private fun startPhoneMirror(host: String, port: Int, maxSize: Int) {
        if (phoneClient != null) {
            NovaLinkLog.add("phone mirror ignored: one is already running")
            return
        }
        NovaLinkLog.add("phone mirror requested: $host connectPort=$port max=$maxSize")
        phoneVideoWidth = 0
        phoneVideoHeight = 0
        phoneMirrorFullscreen = false
        phoneOverlay.visibility = android.view.View.VISIBLE
        applyPhoneOverlayLayout()
        val begin = {
            var created: PhoneMirrorClient? = null
            val client = PhoneMirrorClient(
                applicationContext, host, port, maxSize, phoneSurfaceView.holder.surface,
                onState = { state, message ->
                    NovaLinkLog.add("phone mirror: $message")
                    mainHandler.post {
                        if (!::webView.isInitialized) return@post
                        // A superseded session must not tear down a newer mirror.
                        if (state == "error" && phoneClient === created) {
                            phoneClient = null
                            phoneOverlay.visibility = android.view.View.GONE
                            runCatching { created?.stop() }
                        }
                        webView.evaluateJavascript(
                            "window.novaLinkPhoneState && window.novaLinkPhoneState(" +
                                JSONObject.quote(state) + "," + JSONObject.quote(message) + ")", null
                        )
                    }
                },
                onVideoSize = { width, height ->
                    mainHandler.post {
                        phoneVideoWidth = width
                        phoneVideoHeight = height
                        applyPhoneOverlayLayout()
                    }
                }
            )
            created = client
            phoneClient = client
            client.start()
        }
        if (phoneSurfaceView.holder.surface.isValid) begin() else pendingPhoneStart = begin
    }

    private fun stopPhoneMirror() {
        val client = phoneClient
        phoneClient = null
        pendingPhoneStart = null
        runCatching { client?.stop() }
        if (::phoneOverlay.isInitialized) phoneOverlay.visibility = android.view.View.GONE
        NovaLinkLog.add("phone mirror stopped")
        if (::webView.isInitialized) webView.evaluateJavascript(
            "window.novaLinkPhoneState && window.novaLinkPhoneState('stopped','Phone mirror stopped.')", null
        )
    }

    private fun setPhoneMirrorFullscreen(fullscreen: Boolean) {
        phoneMirrorFullscreen = fullscreen
        applyPhoneOverlayLayout()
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
        // Controller buttons that reach the app while streaming are recorded, so a
        // binding that never fires shows up as a missing key in the diagnostics log.
        if (streamClient != null && event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_BACK ||
                event.keyCode == KeyEvent.KEYCODE_BUTTON_START ||
                event.keyCode in KeyEvent.KEYCODE_BUTTON_A..KeyEvent.KEYCODE_BUTTON_MODE)
        ) {
            NovaLinkLog.add(
                "key: " + KeyEvent.keyCodeToString(event.keyCode) +
                    if (event.keyCode == KeyEvent.KEYCODE_BACK) " from " + (event.device?.name ?: "?") else ""
            )
        }
        // Quest reports both the left controller's Y and the right controller's B as
        // KEYCODE_BACK; the device name separates them. Y toggles the in-session drawer
        // and must never reach onBackPressed, which used to end the stream. B falls
        // through to the right click handler below.
        val backFromRightController = event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.device?.name?.lowercase().orEmpty().contains("right")
        if (streamClient != null && streamSurfaceView.visibility == android.view.View.VISIBLE &&
            (event.keyCode == KeyEvent.KEYCODE_BUTTON_Y || event.keyCode == KeyEvent.KEYCODE_BACK) &&
            !backFromRightController) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                toggleSessionMenu(if (event.keyCode == KeyEvent.KEYCODE_BUTTON_Y) "Y button" else "Y (reported as BACK)")
            }
            return true
        }
        if (sessionMenuOpen && streamClient != null && streamSurfaceView.visibility == android.view.View.VISIBLE) {
            return super.dispatchKeyEvent(event)
        }
        // Quest Touch reports the left controller's three-line Menu button as
        // BUTTON_START on some firmware, while other Android devices report MENU.
        // Keep the Meta system button out of this path.
        val isControllerMenuButton = event.keyCode == KeyEvent.KEYCODE_MENU ||
            event.keyCode == KeyEvent.KEYCODE_BUTTON_START
        if(streamClient!=null&&streamSurfaceView.visibility==android.view.View.VISIBLE&&isControllerMenuButton){
            when(event.action){
                KeyEvent.ACTION_DOWN -> if(!menuButtonDown&&event.repeatCount==0){
                    menuButtonDown=true
                    menuLongPressTriggered=false
                    mainHandler.postDelayed(menuLongPressRunnable,900)
                }
                KeyEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(menuLongPressRunnable)
                    menuButtonDown=false
                    if(!menuLongPressTriggered&&gamepadMode){
                        gamepadButtons=gamepadButtons or GameStreamInput.START
                        sendGamepadState()
                        gamepadButtons=gamepadButtons and GameStreamInput.START.inv()
                        sendGamepadState()
                    } else if(!menuLongPressTriggered&&!gamepadMode){
                        // Quest firmware does not always report the left controller's Y
                        // button as BUTTON_Y. In Mouse Mode a short press of the left
                        // Menu button opens the same drawer; the long press still
                        // switches input mode in both directions.
                        toggleSessionMenu("Menu button")
                    }
                }
            }
            return true
        }
        if(streamClient!=null&&streamSurfaceView.visibility==android.view.View.VISIBLE&&gamepadMode){
            if(event.keyCode==KeyEvent.KEYCODE_BUTTON_L2){leftTrigger=if(event.action==KeyEvent.ACTION_DOWN)255 else 0;sendGamepadState();return true}
            if(event.keyCode==KeyEvent.KEYCODE_BUTTON_R2){rightTrigger=if(event.action==KeyEvent.ACTION_DOWN)255 else 0;sendGamepadState();return true}
            val flag=GameStreamInput.androidButtonFlag(event.keyCode);if(flag!=0){gamepadButtons=if(event.action==KeyEvent.ACTION_DOWN)gamepadButtons or flag else gamepadButtons and flag.inv();sendGamepadState()};return true}
        // Right click on the right controller's B, which Quest reports as KEYCODE_BACK.
        if(streamClient!=null&&streamSurfaceView.visibility==android.view.View.VISIBLE&&!gamepadMode&&(event.keyCode==KeyEvent.KEYCODE_BUTTON_B||backFromRightController)){
            when(event.action){KeyEvent.ACTION_DOWN->{if(event.repeatCount==0&&!mouseRightButtonDown){streamClient?.sendMouseButton(2,true);mouseRightButtonDown=true}};KeyEvent.ACTION_UP->{if(mouseRightButtonDown){streamClient?.sendMouseButton(2,false);mouseRightButtonDown=false}}}
            return true
        }
        if(streamClient!=null&&streamSurfaceView.visibility==android.view.View.VISIBLE&&!gamepadMode){val packet=GameStreamInput.keyboard(event.keyCode,event.action==KeyEvent.ACTION_DOWN,event.metaState);if(packet!=null&&event.action!=KeyEvent.ACTION_MULTIPLE){streamClient?.sendKeyboard(packet);return true}}
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (inputDiagnosticsEnabled) {
            recordInputDiagnostic(
                "MOTION action=${event.actionMasked} source=0x${event.source.toString(16)} x=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_X))} y=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_Y))} rx=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RX))} ry=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RY))} z=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_Z))} rz=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RZ))} lt=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_LTRIGGER))} rt=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_RTRIGGER))} h=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_HSCROLL))} v=${"%.2f".format(event.getAxisValue(MotionEvent.AXIS_VSCROLL))}"
            )
        }
        if (sessionMenuOpen && streamClient != null && streamSurfaceView.visibility == android.view.View.VISIBLE) {
            return super.dispatchGenericMotionEvent(event)
        }
        if(streamClient!=null&&streamSurfaceView.visibility==android.view.View.VISIBLE){
            val joystick=event.isFromSource(InputDevice.SOURCE_JOYSTICK)||event.isFromSource(InputDevice.SOURCE_GAMEPAD)
            if(gamepadMode){
                if(joystick){
                    when(controllerSide(event)){
                        -1->{leftStickX=event.getAxisValue(MotionEvent.AXIS_X);leftStickY=event.getAxisValue(MotionEvent.AXIS_Y);leftTrigger=readTrigger(event,MotionEvent.AXIS_LTRIGGER,MotionEvent.AXIS_Z,true)}
                        1->{rightStickX=event.getAxisValue(MotionEvent.AXIS_X);rightStickY=event.getAxisValue(MotionEvent.AXIS_Y);rightTrigger=readTrigger(event,MotionEvent.AXIS_RTRIGGER,MotionEvent.AXIS_Z,false)}
                        else->{leftStickX=event.getAxisValue(MotionEvent.AXIS_X);leftStickY=event.getAxisValue(MotionEvent.AXIS_Y);rightStickX=event.getAxisValue(MotionEvent.AXIS_RX);rightStickY=event.getAxisValue(MotionEvent.AXIS_RY);leftTrigger=readTrigger(event,MotionEvent.AXIS_LTRIGGER,MotionEvent.AXIS_Z,true);rightTrigger=readTrigger(event,MotionEvent.AXIS_RTRIGGER,MotionEvent.AXIS_RZ,false)}
                    }
                    val hx=event.getAxisValue(MotionEvent.AXIS_HAT_X);val hy=event.getAxisValue(MotionEvent.AXIS_HAT_Y)
                    gamepadButtons=gamepadButtons and (GameStreamInput.UP or GameStreamInput.DOWN or GameStreamInput.LEFT or GameStreamInput.RIGHT).inv()
                    if(hy<-.5f)gamepadButtons=gamepadButtons or GameStreamInput.UP
                    if(hy>.5f)gamepadButtons=gamepadButtons or GameStreamInput.DOWN
                    if(hx<-.5f)gamepadButtons=gamepadButtons or GameStreamInput.LEFT
                    if(hx>.5f)gamepadButtons=gamepadButtons or GameStreamInput.RIGHT
                    sendGamepadState()
                }
                return true
            }
            if(joystick){
                val axes=scrollStickAxes(event)
                if(axes!=null)sendStickScroll(event.getAxisValue(axes.first),event.getAxisValue(axes.second))
                return true
            }
            if(event.actionMasked==MotionEvent.ACTION_HOVER_MOVE){queueMousePosition(event.x,event.y);return true}
            if(event.actionMasked==MotionEvent.ACTION_BUTTON_PRESS||event.actionMasked==MotionEvent.ACTION_BUTTON_RELEASE){
                if(event.actionButton==MotionEvent.BUTTON_PRIMARY){
                    queueMousePosition(event.x,event.y);flushMousePosition()
                    val down=event.actionMasked==MotionEvent.ACTION_BUTTON_PRESS
                    if(down!=mouseLeftButtonDown){streamClient?.sendMouseButton(1,down);mouseLeftButtonDown=down}
                    return true
                }
            }
            // One axis unit is one wheel notch. Scaling by 120 here as well turned every
            // notch into 120 notches; the 120-unit factor belongs in the native send only.
            if(event.actionMasked==MotionEvent.ACTION_SCROLL){val v=Math.round(event.getAxisValue(MotionEvent.AXIS_VSCROLL));val h=Math.round(event.getAxisValue(MotionEvent.AXIS_HSCROLL));if(v!=0)streamClient?.sendVerticalScroll(v);if(h!=0)streamClient?.sendHorizontalScroll(h);return true}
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
        if (sessionMenuOpen && streamClient != null && streamSurfaceView.visibility == android.view.View.VISIBLE) {
            return super.dispatchTouchEvent(event)
        }
        // The phone picture-in-picture sits above the desktop stream. A tap on its
        // close or expand control must not also become a click on the PC desktop.
        if (phoneClient != null && ::phoneOverlay.isInitialized &&
            phoneOverlay.visibility == android.view.View.VISIBLE &&
            event.x >= phoneOverlay.left && event.x <= phoneOverlay.right &&
            event.y >= phoneOverlay.top && event.y <= phoneOverlay.bottom
        ) {
            return super.dispatchTouchEvent(event)
        }
        if (streamClient != null && streamSurfaceView.visibility == android.view.View.VISIBLE) {
            if (gamepadMode) return true
            if (event.pointerCount >= 2 || touchScrollActive) return handleTouchScroll(event)
            run {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        queueMousePosition(event.x, event.y)
                        flushMousePosition()
                        if (!mouseLeftButtonDown) {
                            streamClient?.sendMouseButton(1, true)
                            mouseLeftButtonDown = true
                        }
                    }
                    MotionEvent.ACTION_MOVE -> queueMousePosition(event.x, event.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        queueMousePosition(event.x, event.y)
                        flushMousePosition()
                        if (mouseLeftButtonDown) {
                            streamClient?.sendMouseButton(1, false)
                            mouseLeftButtonDown = false
                        }
                    }
                }
                return true
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Horizon OS delivers controller and pointer input only to the focused panel,
        // so record focus changes; otherwise a gap in input looks like a broken app.
        NovaLinkLog.add(
            if (hasFocus) "panel focused: controller input reaches NovaLink"
            else "panel lost focus: Horizon OS sends input to another window"
        )
        if (!hasFocus) {
            mainHandler.removeCallbacks(menuLongPressRunnable)
            menuButtonDown = false
            flushMousePosition()
            if (mouseLeftButtonDown) streamClient?.sendMouseButton(1, false)
            mouseLeftButtonDown = false
            if (mouseRightButtonDown) streamClient?.sendMouseButton(2, false)
            mouseRightButtonDown = false
            if (gamepadMode) sendNeutralGamepad()
        }
    }

    @Deprecated("Deprecated in Android API 33")
    override fun onBackPressed() {
        // Safety net: back closes the drawer before it can ever end a stream.
        if (sessionMenuOpen) { toggleSessionMenu("system back"); return }
        if (streamClient != null || streamSurfaceView.visibility == android.view.View.VISIBLE) { stopActiveStream(); return }
        super.onBackPressed()
    }

    override fun onDestroy() {
        stopDiscovery()
        mainHandler.removeCallbacks(menuLongPressRunnable)
        streamClient?.stop();streamClient=null
        stopPhoneMirror()
        discoveryExecutor.shutdownNow();networkExecutor.shutdownNow();desktopLaunchExecutor.shutdownNow();sessionControlExecutor.shutdownNow();phoneExecutor.shutdownNow()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}