package com.novahub.app

import android.content.Context
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.*
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Native GameStream pairing. The Sunshine certificate is pinned before mutual-TLS verification. */
class NovaStreamPairing(private val context: Context) {
    companion object {
        private const val PREFS = "novastream_pairing"
        private const val DEVICE = "roth"
        private const val APP_VERSION = "7.1.431.-1"
        // Moonlight's baseline: H.264 plus the HEVC/AV1 capability bits it probes for.
        private const val DEFAULT_CODEC_SUPPORT = 0x00000101
        private val rng = SecureRandom()
        init { if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider()) }
    }

    data class Identity(val pair: KeyPair, val cert: X509Certificate, val pem: String, val uniqueId: String, val uuid: String)

    fun newPin(): String = "%04d".format(rng.nextInt(10000))
    fun isPaired(host: String) = context.getSharedPreferences(PREFS, 0)
        .contains("host:" + host.trim().removePrefix("[").removeSuffix("]"))

    fun pair(hostValue: String, httpPort: Int, httpsPort: Int, pin: String, onPinReady: () -> Unit = {}): JSONObject {
        require(pin.matches(Regex("\\d{4}"))) { "PIN must be four digits" }
        val host = hostValue.trim().removePrefix("[").removeSuffix("]")
        require(host.isNotBlank() && httpPort in 1..65535 && httpsPort in 1..65535)
        val id = identity()
        // Query the server generation first: GameStream before Gen 7 uses SHA-1,
        // while Gen 7 and Sunshine use SHA-256 for the PIN-derived AES key.
        val serverInfo = get(host, httpPort, "/serverinfo", mapOf("uniqueid" to id.uniqueId))
        val serverAppVersion = xml(serverInfo, "appversion")
        val serverMajor = serverAppVersion.substringBefore(".").toIntOrNull()
            ?: throw IllegalStateException("Sunshine did not report a valid appversion")
        val codecSupport = parseCodecSupport(xml(serverInfo, "ServerCodecModeSupport")) ?: DEFAULT_CODEC_SUPPORT
        // Cache the server metadata while pairing, before a desktop session is active.
        // Sunshine may not respond to /serverinfo while /launch is starting a session.
        context.getSharedPreferences(PREFS, 0).edit()
            .putString("appversion:$host", serverAppVersion)
            .putString("gfeversion:$host", xml(serverInfo, "GfeVersion"))
            .putInt("codecsupport:$host", codecSupport)
            .apply()
        val hashName = if (serverMajor >= 7) "SHA-256" else "SHA-1"
        val salt = ByteArray(16).also(rng::nextBytes)
        val aesKey = MessageDigest.getInstance(hashName)
            .digest(salt + pin.toByteArray(StandardCharsets.US_ASCII)).copyOf(16)
        val base = mapOf("uniqueid" to id.uniqueId, "uuid" to id.uuid, "devicename" to DEVICE, "updateState" to "1")

        // This request creates the pending PIN entry and stays open until approval.
        onPinReady()
        val first = get(host, httpPort, "/pair", base + mapOf(
            "phrase" to "getservercert", "salt" to salt.hex(),
            "clientcert" to id.pem.toByteArray(StandardCharsets.UTF_8).hex()
        ), timeout = 300000)
        check(xml(first, "paired") == "1") { "Sunshine rejected pairing: ${statusMessage(first).ifBlank { "No pending PIN request was accepted" }}" }
        val serverPem = hex(xml(first, "plaincert"))
        check(serverPem.isNotEmpty()) { "Sunshine returned no certificate; another pairing may already be pending." }
        val serverCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(serverPem)) as X509Certificate
        val aes = Cipher.getInstance("AES/ECB/NoPadding")
        val challenge = ByteArray(16).also(rng::nextBytes)
        fun crypt(mode: Int, bytes: ByteArray) = aes.apply { init(mode, SecretKeySpec(aesKey, "AES")) }.doFinal(bytes)

        val second = get(host, httpPort, "/pair", base + mapOf("clientchallenge" to crypt(Cipher.ENCRYPT_MODE, challenge).hex()))
        check(xml(second, "paired") == "1") { "Sunshine rejected the client challenge" }
        val response = crypt(Cipher.DECRYPT_MODE, hex(xml(second, "challengeresponse")))
        check(response.size == 48) { "Invalid Sunshine challenge response" }
        // GameStream always carries a 32-byte hash slot. SHA-1-era hosts
        // place their 20-byte digest in that slot and zero-pad the remainder.
        val serverHash = response.copyOfRange(0, 32)
        val serverChallenge = response.copyOfRange(32, 48)
        val clientSecret = ByteArray(16).also(rng::nextBytes)
        val clientHashDigest = MessageDigest.getInstance(hashName)
            .digest(serverChallenge + id.cert.signature + clientSecret)
        val clientHash = ByteArray(32).also { clientHashDigest.copyInto(it) }
        val third = get(host, httpPort, "/pair", base + mapOf(
            "serverchallengeresp" to crypt(Cipher.ENCRYPT_MODE, clientHash).hex()
        ))
        check(xml(third, "paired") == "1") { "Sunshine rejected the challenge response" }
        val pairingSecret = hex(xml(third, "pairingsecret"))
        check(pairingSecret.size > 16) { "Invalid Sunshine pairing signature" }
        val serverSecret = pairingSecret.copyOfRange(0, 16)
        val verifyServer = Signature.getInstance("SHA256withRSA").apply {
            initVerify(serverCert.publicKey); update(serverSecret)
        }
        check(verifyServer.verify(pairingSecret.copyOfRange(16, pairingSecret.size))) { "Sunshine certificate signature failed" }
        val expectedDigest = MessageDigest.getInstance(hashName).digest(challenge + serverCert.signature + serverSecret)
        val expected = ByteArray(32).also { expectedDigest.copyInto(it) }
        check(MessageDigest.isEqual(serverHash, expected)) { "Incorrect PIN or possible man-in-the-middle" }

        val signClient = Signature.getInstance("SHA256withRSA").apply { initSign(id.pair.private); update(clientSecret) }
        val fourth = get(host, httpPort, "/pair", base + mapOf(
            "clientpairingsecret" to (clientSecret + signClient.sign()).hex()
        ))
        check(xml(fourth, "paired") == "1") { "Sunshine did not authorize NovaLink" }

        // Sunshine registers the client at clientpairingsecret. Persist the already
        // cryptographically verified server certificate at this point, before the
        // optional mutual-TLS confirmation. If that final confirmation is interrupted
        // or rejected, NovaLink must still remember the client Sunshine has registered.
        context.getSharedPreferences(PREFS, 0).edit()
            .putString("host:$host", Base64.encodeToString(serverCert.encoded, Base64.NO_WRAP)).commit()

        val final = getPinned(host, httpsPort, "/pair", base + mapOf("phrase" to "pairchallenge"), serverCert, id)
        check(xml(final, "paired") == "1") { "Mutual TLS pairing verification failed" }
        return JSONObject().put("ok", true).put("paired", true).put("host", host)
            .put("message", "NovaLink successfully paired with Sunshine")
    }

    /**
     * Mirrors Moonlight's Quit Session action: stop the GameStream app on Sunshine
     * using the authenticated HTTPS /cancel endpoint, then verify currentgame is 0.
     */
    fun quitDesktop(hostValue: String, httpPort: Int, httpsPort: Int): JSONObject {
        val host = hostValue.trim().removePrefix("[").removeSuffix("]")
        val id = identity()
        val prefs = context.getSharedPreferences(PREFS, 0)
        val certBytes = prefs.getString("host:$host", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: throw IllegalStateException("This PC has not been paired with NovaLink")
        val serverCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        // Nothing running means the session is already gone. Report success rather
        // than surfacing an empty /cancel response as a Quit Session failure.
        val beforeCancel = tryServerInfo(host, httpPort, httpsPort, serverCert, id)
        if (currentGameId(beforeCancel) == 0) {
            return JSONObject().put("ok", true).put("host", host)
                .put("message", "No Sunshine session was running")
        }
        val cancelXml = authenticatedGet(host, httpsPort, "/cancel", emptyMap(), serverCert, id, timeout = 30000)
        val cancelled = xml(cancelXml, "cancel").toIntOrNull() ?: 0
        check(cancelled != 0) {
            "Sunshine did not confirm the Moonlight Quit Session request: ${statusMessage(cancelXml).ifBlank { cancelXml.take(300) }}"
        }
        val afterCancel = get(host, httpPort, "/serverinfo", mapOf("uniqueid" to id.uniqueId))
        val currentGame = xml(afterCancel, "currentgame").toIntOrNull() ?: 0
        check(currentGame == 0) {
            "Sunshine accepted /cancel but still reports an active app session (currentgame=$currentGame)"
        }
        return JSONObject().put("ok", true).put("host", host)
            .put("message", "Moonlight session terminated by Sunshine")
    }

    fun launchDesktop(hostValue: String, httpPort: Int, httpsPort: Int, width: Int, height: Int, fps: Int, bitrateMbps: Int, onProgress: (String) -> Unit = {}): JSONObject {
        val host = hostValue.trim().removePrefix("[").removeSuffix("]")
        val id = identity()
        val prefs = context.getSharedPreferences(PREFS, 0)
        val certBytes = prefs.getString("host:$host", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: throw IllegalStateException("This PC has not been paired with NovaLink yet")
        val serverCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        onProgress("Checking Sunshine's app list…")
        val appsXml = try {
            authenticatedGet(host, httpsPort, "/applist", emptyMap(), serverCert, id, timeout = 15000)
        } catch (e: Exception) {
            throw IllegalStateException("Sunshine did not answer the app-list request: ${e.message ?: e.javaClass.simpleName}", e)
        }
        val apps = Regex("<App>(.*?)</App>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(appsXml).mapNotNull { match ->
                val block = match.groupValues[1]
                val title = xml(block, "AppTitle")
                val appId = xml(block, "ID").toIntOrNull() ?: return@mapNotNull null
                if (title.isBlank() || appId <= 0) null else title to appId
            }.toList()
        val desktop = apps.firstOrNull { it.first.equals("Desktop", true) }
            ?: apps.firstOrNull { it.first.contains("desktop", true) }
            ?: throw IllegalStateException("Sunshine's app list has no Desktop entry")
        val riKey = ByteArray(16).also(rng::nextBytes)
        val riKeyId = java.nio.ByteBuffer.wrap(ByteArray(4).also(rng::nextBytes)).int and 0x7fffffff
        val params = mapOf(
            "appid" to desktop.second.toString(),
            "mode" to "${width}x${height}x${fps}",
            "additionalStates" to "1", "sops" to "0",
            "rikey" to riKey.hex(), "rikeyid" to riKeyId.toString(),
            "localAudioPlayMode" to "0", "surroundAudioInfo" to "196610",
            "remoteControllersBitmap" to "0", "gcmap" to "0", "gcpersist" to "0",
            "corever" to "0"
        )

        // Sunshine refuses /launch with status 400 "An app is already running on this
        // host" while any app is active, and only /resume can rejoin it. A session
        // left behind by a dropped connection or a Quest sleep therefore blocks every
        // later launch. Query the state first and mirror Moonlight's choice of verb.
        // This runs before /launch because Sunshine may stop answering /serverinfo
        // while it is creating the RTSP session.
        onProgress("Checking Sunshine's session state…")
        val preLaunchInfo = tryServerInfo(host, httpPort, httpsPort, serverCert, id)
        val runningGame = currentGameId(preLaunchInfo)
        val launchVerb = when {
            runningGame == 0 -> "/launch"
            runningGame == desktop.second -> "/resume"
            else -> {
                onProgress("Closing the previous Sunshine session…")
                cancelActiveSession(host, httpsPort, serverCert, id)
                "/launch"
            }
        }
        onProgress(
            if (launchVerb == "/resume") "Resuming the existing desktop session…"
            else "Requesting the desktop session from Sunshine…"
        )
        // Moonlight leaves the read timeout open for launch/resume because Sunshine
        // may take a while to create the session. Keep a long but finite timeout so a
        // stuck host cannot block every later launch on the single launch executor.
        fun requestSession(verb: String): String = try {
            authenticatedGet(host, httpsPort, verb, params, serverCert, id, timeout = 120000)
        } catch (e: Exception) {
            throw IllegalStateException(
                "Sunshine did not complete the desktop-session request: ${e.message ?: e.javaClass.simpleName}", e
            )
        }

        val launchXml = try {
            requestSession(launchVerb)
        } catch (e: IllegalStateException) {
            // The state lookup was unavailable, or the app started between the two
            // requests. Clear the stale session exactly once and retry the launch.
            if (launchVerb == "/launch" && e.message.orEmpty().contains("already running", ignoreCase = true)) {
                onProgress("Closing the previous Sunshine session…")
                cancelActiveSession(host, httpsPort, serverCert, id)
                requestSession("/launch")
            } else throw e
        }
        val sessionUrl = xml(launchXml, "sessionUrl0").trim()
        // Sunshine may return plain or encrypted RTSP URLs. Moonlight accepts
        // both; NovaStreamRtspClient normalizes rtspenc:// for the RTSP socket.
        // Include the GameStream status message when a server returns HTTP 200
        // with an empty session URL, so the actual launch rejection is visible.
        val launchStatus = Regex("<root[^>]*\\bstatus_code=\"(\\d+)\"", RegexOption.IGNORE_CASE)
            .find(launchXml)?.groupValues?.get(1)?.toIntOrNull()
        val launchMessage = statusMessage(launchXml)
        val sessionUri = try { java.net.URI(sessionUrl) } catch (_: Exception) { null }
        check(
            sessionUri != null &&
                (sessionUri.scheme.equals("rtsp", true) || sessionUri.scheme.equals("rtspenc", true)) &&
                !sessionUri.host.isNullOrBlank()
        ) {
            "Sunshine did not return a usable RTSP session URL " +
                "(GameStream status=${launchStatus ?: "unknown"}" +
                "${if (launchMessage.isNotBlank()) ", message=$launchMessage" else ""}; " +
                "sessionUrl0 was ${sessionUrl.ifBlank { "<empty>" }})"
        }
        // Prefer metadata read moments ago, fall back to what pairing cached, then to
        // Moonlight's defaults. A usable session must never be discarded because a
        // supplementary detail was missing.
        onProgress("Preparing Moonlight session details…")
        val serverAppVersion = xml(preLaunchInfo, "appversion")
            .ifBlank { prefs.getString("appversion:$host", null).orEmpty() }
            .ifBlank { APP_VERSION }
        val serverGfeVersion = xml(preLaunchInfo, "GfeVersion")
            .ifBlank { prefs.getString("gfeversion:$host", "").orEmpty() }
        val codecSupport = parseCodecSupport(xml(preLaunchInfo, "ServerCodecModeSupport"))
            ?: prefs.getInt("codecsupport:$host", DEFAULT_CODEC_SUPPORT)
        // Keep the pairing cache current so a later launch without serverinfo still
        // reports the codec set this Sunshine actually advertises.
        prefs.edit()
            .putString("appversion:$host", serverAppVersion)
            .putString("gfeversion:$host", serverGfeVersion)
            .putInt("codecsupport:$host", codecSupport)
            .apply()
        return JSONObject().put("ok", true).put("host", host).put("app", desktop.first)
            .put("appid", desktop.second).put("sessionUrl", sessionUrl)
            .put("rikey", riKey.hex()).put("rikeyid", riKeyId)
            .put("appVersion", serverAppVersion).put("gfeVersion", serverGfeVersion)
            .put("codecSupport", codecSupport)
            .put("width", width).put("height", height).put("fps", fps)
            .put("bitrateMbps", bitrateMbps)
    }

    /**
     * Reads /serverinfo before a session starts, over HTTPS when possible and over
     * Sunshine's plain-HTTP control port otherwise. Returns "" when neither answers,
     * which callers treat as "state unknown" rather than as a failure.
     */
    private fun tryServerInfo(host: String, httpPort: Int, httpsPort: Int,
                              server: X509Certificate, id: Identity): String {
        try {
            return authenticatedGet(host, httpsPort, "/serverinfo", emptyMap(), server, id, timeout = 5000)
        } catch (_: Exception) { }
        return try {
            get(host, httpPort, "/serverinfo", mapOf("uniqueid" to id.uniqueId), timeout = 4000)
        } catch (_: Exception) { "" }
    }

    /**
     * Moonlight's rule: currentgame is only meaningful while the server is busy.
     * GameStream servers keep reporting the last app id after a session ends.
     */
    private fun currentGameId(serverInfo: String): Int {
        if (serverInfo.isBlank()) return 0
        val state = xml(serverInfo, "state")
        if (!state.endsWith("_SERVER_BUSY", ignoreCase = true)) return 0
        return xml(serverInfo, "currentgame").toIntOrNull() ?: 0
    }

    /** Moonlight's Quit Session: the authenticated HTTPS /cancel endpoint. */
    private fun cancelActiveSession(host: String, httpsPort: Int, server: X509Certificate, id: Identity) {
        val cancelXml = authenticatedGet(host, httpsPort, "/cancel", emptyMap(), server, id, timeout = 30000)
        check((xml(cancelXml, "cancel").toIntOrNull() ?: 0) != 0) {
            "Sunshine could not close the previous session: ${statusMessage(cancelXml).ifBlank { cancelXml.take(240) }}"
        }
    }

    /** ServerCodecModeSupport arrives as decimal or as a 0x-prefixed hex string. */
    private fun parseCodecSupport(text: String): Int? {
        if (text.isBlank()) return null
        return text.toIntOrNull()
            ?: text.removePrefix("0x").removePrefix("0X").toLongOrNull(16)?.toInt()
    }

    private fun clientKeyManager(id: Identity): X509KeyManager = object : X509KeyManager {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?) = "novalink"
        override fun getCertificateChain(alias: String?) = if (alias == "novalink") arrayOf(id.cert) else null
        override fun getPrivateKey(alias: String?) = if (alias == "novalink") id.pair.private else null
        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf("novalink")
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) : Array<String>? = null
    }

    private fun authenticatedGet(host: String, port: Int, path: String, params: Map<String, String>,
                                 server: X509Certificate, id: Identity, timeout: Int = 7000): String {
        // Port of Moonlight Android NvHTTP's authenticated request path.
        // Moonlight creates its OkHttp clients without a socket factory, then
        // applies performAndroidTlsHack() for every request. That per-request
        // TLS initialization is important on Android to avoid SSLv3 fallback.
        val keyManager = clientKeyManager(id)

        val defaultTrustManager = run {
            val factory = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
            )
            factory.init(null as java.security.KeyStore?)
            factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IllegalStateException("No X509 trust manager found")
        }

        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw IllegalStateException("Should never be called")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                try {
                    // Match Moonlight: accept normal CA trust first.
                    defaultTrustManager.checkServerTrusted(chain, authType)
                } catch (e: java.security.cert.CertificateException) {
                    // For self-signed GameStream/Sunshine hosts, accept only the
                    // exact single certificate recorded during successful pairing.
                    if (chain.size == 1 && MessageDigest.isEqual(chain[0].encoded, server.encoded)) {
                        return
                    }
                    throw e
                }
            }
        }

        val hostnameVerifier = HostnameVerifier { hostname, session ->
            try {
                val peer = session.peerCertificates
                if (peer.size == 1 && peer[0] is X509Certificate &&
                    MessageDigest.isEqual((peer[0] as X509Certificate).encoded, server.encoded)) {
                    true
                } else {
                    HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
                }
            } catch (_: Exception) {
                false
            }
        }

        val client = OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .hostnameVerifier(hostnameVerifier)
            .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .build()

        // This mirrors NvHTTP.performAndroidTlsHack(): initialize a fresh TLS
        // context with the paired client key and pinned-server trust manager for
        // this request, rather than reusing a socket factory built earlier.
        val tls = SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        val requestClient = client.newBuilder()
            .sslSocketFactory(tls.socketFactory, trustManager)
            .build()

        val urlBuilder = HttpUrl.Builder()
            .scheme("https")
            .host(host)
            .port(port)
            .addPathSegment(path.trimStart('/'))
        params.forEach { (name, value) -> urlBuilder.addQueryParameter(name, value) }
        // Same query construction and ordering as Moonlight's getCompleteUrl().
        urlBuilder.addQueryParameter("uniqueid", id.uniqueId)
            // Moonlight Android uses UUID.randomUUID().toString() here.
            .addQueryParameter("uuid", java.util.UUID.randomUUID().toString())

        val request = Request.Builder().url(urlBuilder.build()).get().build()
        val response: okhttp3.Response = requestClient.newCall(request).execute()
        return try {
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Sunshine HTTPS ${response.code}: ${response.message}")
            }
            // GameStream endpoints often report application failures inside an
            // HTTP 200 XML response. Moonlight checks root@status_code; without
            // this check NovaLink mistakes an error document for a successful
            // launch and later reports only that sessionUrl0 is empty.
            val appStatus = Regex("<root[^>]*\\bstatus_code=\"(\\d+)\"", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)?.toIntOrNull()
            if (appStatus != null && appStatus != 200) {
                val message = statusMessage(body).ifBlank { "No status message" }
                throw IllegalStateException("Sunshine GameStream API rejected $path (status $appStatus): $message")
            }
            body
        } finally {
            response.close()
        }
    }

    private fun identity(): Identity {
        val prefs = context.getSharedPreferences(PREFS, 0)
        val keyBytes = prefs.getString("client_key", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        val certBytes = prefs.getString("client_cert", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        val kp: KeyPair
        val cert: X509Certificate
        if (keyBytes != null && certBytes != null) {
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(keyBytes))
            cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
            kp = KeyPair(cert.publicKey, privateKey)
        } else {
            val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, rng) }
            kp = gen.generateKeyPair()
            val now = System.currentTimeMillis()
            val name = X500Name("CN=NovaLink Quest")
            val builder = JcaX509v3CertificateBuilder(name, BigInteger(159, rng), Date(now - 86400000),
                Date(now + 20L * 365 * 86400000), name, kp.public)
            // Android ships a restricted provider also named "BC". Selecting it by
            // name can fail with "no such algorithm: SHA256WITHRSA". Use the
            // bundled Bouncy Castle provider instance directly for certificate signing.
            val signingProvider = BouncyCastleProvider()
            cert = JcaX509CertificateConverter().setProvider(signingProvider).getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withRSA").setProvider(signingProvider).build(kp.private)))
            prefs.edit().putString("client_key", Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
                .putString("client_cert", Base64.encodeToString(cert.encoded, Base64.NO_WRAP)).apply()
        }
        // Match Moonlight Android NvHTTP exactly: GameStream clients share this
        // stable identifier so Sunshine associates the authenticated requests with
        // the same client/session identity across reconnects and app launches.
        val unique = "0123456789ABCDEF"
        prefs.edit().putString("unique_id", unique).apply()
        val storedUuid = prefs.getString("uuid", null)
        val uuid = if (storedUuid != null && storedUuid.matches(
                Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}")
            )) {
            storedUuid
        } else {
            java.util.UUID.randomUUID().toString().uppercase().also { prefs.edit().putString("uuid", it).apply() }
        }
        return Identity(kp, cert, pem(cert), unique, uuid)
    }

    private fun get(host: String, port: Int, path: String, params: Map<String, String>, timeout: Int = 8000): String {
        val requestParams = params + ("uuid" to java.util.UUID.randomUUID().toString().uppercase())
        val url = URL("http://${urlHost(host)}:$port$path?${query(requestParams)}")
        val c = url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = timeout; c.requestMethod = "GET"
        c.setRequestProperty("User-Agent", "NovaLink/$APP_VERSION")
        return try {
            val status = c.responseCode
            val body = (if (status in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText().take(65536) }.orEmpty()
            check(status in 200..299) { "Sunshine HTTP $status at $host:$port: ${statusMessage(body).ifBlank { "No response details" }}" }
            val appStatus = Regex("<root[^>]*status_code=\"(\\d+)\"", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)?.toIntOrNull()
            check(appStatus == null || appStatus == 200) {
                "Sunshine pairing API rejected the request (status $appStatus): ${statusMessage(body).ifBlank { "No status message" }}"
            }
            body
        } finally { c.disconnect() }
    }

    private fun getPinned(host: String, port: Int, path: String, params: Map<String, String>,
                          server: X509Certificate, id: Identity): String {
        // Match Moonlight Android: always present the paired client certificate.
        // The platform KeyManagerFactory may decline a self-signed client cert
        // when Sunshine's TLS CertificateRequest has an empty CA issuer list.
        val km = clientKeyManager(id)
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = arrayOf(server)
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
                check(chain.any { MessageDigest.isEqual(it.encoded, server.encoded) }) { "Sunshine certificate changed after pairing" }
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(trust), rng) }
        val requestParams = params + ("uuid" to java.util.UUID.randomUUID().toString().uppercase())
        val c = URL("https://${urlHost(host)}:$port$path?${query(requestParams)}").openConnection(java.net.Proxy.NO_PROXY) as HttpsURLConnection
        c.sslSocketFactory = tls.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, session ->
            try {
                session.peerCertificates.firstOrNull()?.let { peer ->
                    peer is X509Certificate && MessageDigest.isEqual(peer.encoded, server.encoded)
                } == true
            } catch (_: Exception) { false }
        }
        c.connectTimeout = 6000; c.readTimeout = 8000
        c.requestMethod = "GET"; c.setRequestProperty("User-Agent", "NovaLink/$APP_VERSION")
        return try {
            val status = c.responseCode
            val body = (if (status in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText().take(65536) }.orEmpty()
            check(status in 200..299) { "Sunshine HTTPS $status: ${xml(body, "status_message")}" }
            body
        } finally { c.disconnect() }
    }

    private fun pem(cert: X509Certificate) = "-----BEGIN CERTIFICATE-----\n" +
        Base64.encodeToString(cert.encoded, Base64.NO_WRAP).chunked(64).joinToString("\n") +
        "\n-----END CERTIFICATE-----\n"
    private fun statusMessage(body: String): String =
        Regex("status_message=\\\"([^\\\"]*)\\\"", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
            ?.replace("&quot;", "\\\"")?.replace("&lt;", "<")?.replace("&gt;", ">")
            .orEmpty().ifBlank { xml(body, "status_message") }

    private fun xml(body: String, tag: String) = Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(body)?.groupValues?.get(1)?.trim().orEmpty()
    private fun query(p: Map<String, String>) = p.entries.joinToString("&") {
        URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
    }
    private fun urlHost(h: String) = if (h.contains(":") && !h.startsWith("[")) "[$h]" else h
    private fun randomHex(n: Int) = ByteArray(n).also(rng::nextBytes).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun hex(s: String): ByteArray {
        val v = s.trim()
        require(v.length % 2 == 0 && v.matches(Regex("[0-9a-fA-F]*"))) { "Invalid hexadecimal response from Sunshine" }
        return ByteArray(v.length / 2) { i -> v.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}