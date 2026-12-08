package com.novahub.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * First native Sunshine RTSP/RTP video path. It negotiates the three GameStream
 * transports, sends the video hole-punch ping, reconstructs complete H.264 frames
 * from data shards (FEC recovery is intentionally not enabled yet), and feeds
 * access units directly into Android's hardware MediaCodec decoder.
 */
class NovaStreamRtspClient(
    private val sessionUrl: String,
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateMbps: Int,
    private val riKey: ByteArray,
    private val onStatus: (String) -> Unit,
    private val onStats: (Long, Long) -> Unit
) {
    companion object { private const val APP_VERSION = "7.1.431.-1" }
    private val running = AtomicBoolean(false)
    private var videoSocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var decoder: MediaCodec? = null
    private var audioDecoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var audioWorker: Thread? = null
    private var audioStatus = "Audio enabled"
    private var worker: Thread? = null
    private var pingWorker: Thread? = null
    private var enetServiceWorker: Thread? = null
    private val host: String
    private val port: Int
    private val target: String
    @Volatile private var activeRtspSocket: Socket? = null
    private var sessionId = ""
    private var videoServerPort = 47998
    private var audioServerPort = 48000
    private var controlServerPort = 47999
    private var connectData = 0
    private var enetHandle = 0L
    private var controlSequence = 0
    private val controlSendLock = Any()
    private var pingPayload = ""
    private var cseq = 1
    private var packetsReceived = 0L
    private var framesDecoded = 0L
    private var bytesReceived = 0L

    init {
        val uri = java.net.URI(sessionUrl.replace("rtspenc://", "rtsp://"))
        host = uri.host ?: throw IllegalArgumentException("Invalid RTSP host URL")
        port = if (uri.port > 0) uri.port else 48010
        target = "rtsp://$host:$port/"
    }

    fun start() {
        check(running.compareAndSet(false, true)) { "Stream is already running" }
        worker = thread(name = "NovaStream-RTSP", isDaemon = true) {
            try {
                if (!running.get()) return@thread
                negotiate()
                if (!running.get()) return@thread
                startDecoder()
                if (!running.get()) return@thread
                startAudioPlayback()
                if (!running.get()) return@thread
                startPings()
                onStatus("RTSP connected — waiting for desktop video ($audioStatus)")
                receiveVideo()
            } catch (e: Exception) {
                if (running.get()) {
                    onStatus("Stream error: ${e.message ?: e.javaClass.simpleName}")
                    stop()
                }
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val teardownSession = sessionId
        try { activeRtspSocket?.close() } catch (_: Exception) {}
        try { videoSocket?.close() } catch (_: Exception) {}
        try { audioSocket?.close() } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        try { audioWorker?.interrupt() } catch (_: Exception) {}
        try { if (audioWorker !== Thread.currentThread()) audioWorker?.join(750) } catch (_: Exception) {}
        audioWorker = null
        try { pingWorker?.interrupt() } catch (_: Exception) {}
        try { if (pingWorker !== Thread.currentThread()) pingWorker?.join(500) } catch (_: Exception) {}
        try { enetServiceWorker?.interrupt() } catch (_: Exception) {}
        try { if (enetServiceWorker !== Thread.currentThread()) enetServiceWorker?.join(300) } catch (_: Exception) {}
        enetServiceWorker = null
        try { if (worker !== Thread.currentThread()) worker?.join(400) } catch (_: Exception) {}
        synchronized(controlSendLock) { if(enetHandle!=0L){try{NovaStreamEnet.nativeClose(enetHandle)}catch(_:Exception){};enetHandle=0L} }
        if (teardownSession.isNotBlank()) {
            thread(name = "NovaStream-RTSP-Teardown", isDaemon = true) {
                try {
                    request("TEARDOWN", target, mapOf("Session" to teardownSession),
                        connectTimeoutMs = 500, readTimeoutMs = 500)
                } catch (_: Exception) { }
            }
        }
        try { audioTrack?.pause() } catch (_: Exception) {}
        try { audioTrack?.flush() } catch (_: Exception) {}
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { audioDecoder?.stop() } catch (_: Exception) {}
        try { audioDecoder?.release() } catch (_: Exception) {}
        audioDecoder = null
        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
    }

    private data class RtspResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 8000
    ): RtspResponse {
        val socket = Socket()
        activeRtspSocket = socket
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val seq = cseq++
            val out = buildString {
                append("$method $path RTSP/1.0\r\n")
                append("CSeq: $seq\r\n")
                append("X-GS-ClientVersion: 14\r\n")
                append("Host: $host:$port\r\n")
                append("User-Agent: NovaLink/$APP_VERSION\r\n")
                append("Connection: close\r\n")
                headers.forEach { (key, value) -> append("$key: $value\r\n") }
                if (body.isNotEmpty()) {
                    append("Content-Type: application/sdp\r\n")
                    append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n")
                }
                append("\r\n")
                append(body)
            }
            socket.getOutputStream().write(out.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val headerBytes = ByteArrayOutputStream()
            var delimiterState = 0
            while (headerBytes.size() < 65536 && delimiterState < 4) {
                val value = input.read()
                check(value >= 0) { "Sunshine closed the RTSP connection before responding to $method" }
                headerBytes.write(value)
                delimiterState = when {
                    delimiterState == 0 && value == 13 -> 1
                    delimiterState == 1 && value == 10 -> 2
                    delimiterState == 2 && value == 13 -> 3
                    delimiterState == 3 && value == 10 -> 4
                    value == 13 -> 1
                    else -> 0
                }
            }
            check(delimiterState == 4) { "Malformed RTSP headers for $method" }
            val lines = headerBytes.toString("UTF-8").dropLast(4).split("\r\n")
            val status = Regex("RTSP/1\\.0\\s+(\\d+)").find(lines.first())
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val responseHeaders = linkedMapOf<String, String>()
            lines.drop(1).forEach { line ->
                val separator = line.indexOf(':')
                if (separator > 0) {
                    responseHeaders[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }
            val contentLength = responseHeaders["content-length"]?.toIntOrNull()
                ?.coerceIn(0, 1024 * 1024) ?: 0
            val responseBody = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val count = input.read(responseBody, offset, contentLength - offset)
                check(count > 0) { "Incomplete RTSP body for $method" }
                offset += count
            }
            check(status in 200..299) { "$method failed: RTSP $status" }
            return RtspResponse(status, responseHeaders, responseBody.toString(Charsets.UTF_8))
        } finally {
            if (activeRtspSocket === socket) activeRtspSocket = null
            try { socket.close() } catch (_: Exception) { }
        }
    }

    private fun negotiate() {
        onStatus("Negotiating Sunshine stream…")
        request("OPTIONS", target)
        val describe = request("DESCRIBE", target, mapOf("Accept" to "application/sdp"))
        // Negotiate Sunshine's encryption flags exactly as Moonlight does.
        // Sunshine normally supports CONTROL_V2 (0x01) and AUDIO (0x04),
        // and requests CONTROL_V2. NovaLink already encrypts ENet control
        // packets with AES-GCM, so ANNOUNCE must declare that encryption.
        val encryptionSupported = sdpAttribute(describe.body, "x-ss-general.encryptionSupported")
        val encryptionRequested = sdpAttribute(describe.body, "x-ss-general.encryptionRequested")
        val encryptionEnabled = if ((encryptionSupported and 0x01) != 0 ||
            (encryptionRequested and 0x01) != 0) 0x01 else 0

        audioSocket = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(0)); soTimeout = 1000 }
        videoSocket = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(0)); soTimeout = 1000 }
        controlSocket = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(0)); soTimeout = 1000 }

        val audio = request("SETUP", target + "streamid=audio/0/0",
            mapOf("Transport" to "unicast;X-GS-ClientPort=${audioSocket!!.localPort}-${audioSocket!!.localPort + 1}"))
        sessionId = audio.headers["session"]?.substringBefore(';').orEmpty()
        check(sessionId.isNotBlank()) { "Sunshine did not return an RTSP session ID" }
        audioServerPort = serverPort(audio.headers["transport"]) ?: 48000
        pingPayload = audio.headers["x-ss-ping-payload"].orEmpty()

        val video = request("SETUP", target + "streamid=video/0/0",
            mapOf("Session" to sessionId, "Transport" to "unicast;X-GS-ClientPort=${videoSocket!!.localPort}-${videoSocket!!.localPort + 1}"))
        videoServerPort = serverPort(video.headers["transport"]) ?: 47998
        if (pingPayload.isBlank()) pingPayload = video.headers["x-ss-ping-payload"].orEmpty()

        val control = request("SETUP", target + "streamid=control/13/0",
            mapOf("Session" to sessionId, "Transport" to "unicast;X-GS-ClientPort=${controlSocket!!.localPort}-${controlSocket!!.localPort + 1}"))
        controlServerPort = serverPort(control.headers["transport"]) ?: 47999
        connectData = control.headers["x-ss-connect-data"]?.toLongOrNull()?.toInt()
            ?: throw IllegalStateException("Sunshine did not provide ENet session data")

        val localIp = DatagramSocket().use { socket ->
            socket.connect(InetAddress.getByName(host), videoServerPort)
            socket.localAddress.hostAddress ?: "0.0.0.0"
        }
        val sdp = buildString {
            append("v=0\r\n")
            append("o=android 0 14 IN IP4 $localIp\r\n")
            append("s=NVIDIA Streaming Client\r\n")
            append("a=x-ml-general.featureFlags:3\r\n")
            append("a=x-ss-general.encryptionEnabled:$encryptionEnabled\r\n")
            append("a=x-nv-video[0].clientViewportWd:$width\r\n")
            append("a=x-nv-video[0].clientViewportHt:$height\r\n")
            append("a=x-nv-video[0].maxFPS:$fps\r\n")
            append("a=x-nv-video[0].packetSize:1392\r\n")
            append("a=x-nv-video[0].rateControlMode:4\r\n")
            append("a=x-nv-video[0].timeoutLengthMs:7000\r\n")
            append("a=x-nv-video[0].framesWithInvalidRefThreshold:0\r\n")
            append("a=x-nv-video[0].initialBitrateKbps:${bitrateMbps * 800}\r\n")
            append("a=x-nv-video[0].initialPeakBitrateKbps:${bitrateMbps * 800}\r\n")
            append("a=x-nv-vqos[0].bw.maximumBitrateKbps:${bitrateMbps * 1000}\r\n")
            append("a=x-ml-video.configuredBitrateKbps:${bitrateMbps * 1000}\r\n")
            append("a=x-nv-vqos[0].fec.enable:1\r\n")
            append("a=x-nv-vqos[0].fec.minRequiredFecPackets:2\r\n")
            append("a=x-nv-video[0].videoEncoderSlicesPerFrame:1\r\n")
            append("a=x-nv-video[0].maxNumReferenceFrames:1\r\n")
            append("a=x-nv-vqos[0].bitStreamFormat:0\r\n")
            append("a=x-nv-video[0].dynamicRangeMode:0\r\n")
            append("a=x-nv-video[0].encoderCscMode:2\r\n")
            append("a=x-nv-audio.surround.numChannels:2\r\n")
            append("a=x-nv-audio.surround.channelMask:3\r\n")
            append("a=x-nv-audio.surround.AudioQuality:0\r\n")
            append("a=x-nv-aqos.packetDuration:5\r\n")
            append("a=x-nv-general.useReliableUdp:13\r\n")
            append("a=x-nv-general.featureFlags:135\r\n")
            append("t=0 0\r\n")
            append("m=video ${videoSocket!!.localPort} \r\n")
        }
        request("ANNOUNCE", target + "streamid=control/13/0",
            mapOf("Session" to sessionId), sdp)
        request("PLAY", target, mapOf("Session" to sessionId))
        enetHandle = NovaStreamEnet.nativeConnect(host, controlServerPort, 0x30, connectData)
        check(enetHandle != 0L) { "Could not establish Sunshine's reliable-UDP control channel" }
        startEnetService()
        sendControl(0x0302, byteArrayOf(0, 0))
        sendControl(0x0307, byteArrayOf(0))
    }

    // Cipher.getInstance is a provider lookup and dominated the cost of a small input
    // packet; reuse the instance and key material across sends.
    private var controlCipher: javax.crypto.Cipher? = null
    private var controlKeySpec: javax.crypto.spec.SecretKeySpec? = null
    private fun sendControl(type:Int,payload:ByteArray,channel:Int=0):Boolean=synchronized(controlSendLock){
        val handle=enetHandle;if(handle==0L)return@synchronized false
        val plain=ByteBuffer.allocate(4+payload.size).order(ByteOrder.LITTLE_ENDIAN).putShort(type.toShort()).putShort(payload.size.toShort()).put(payload).array()
        val sequence=controlSequence++;val iv=ByteArray(12);ByteBuffer.wrap(iv).order(ByteOrder.LITTLE_ENDIAN).putInt(sequence);iv[10]='C'.code.toByte();iv[11]='C'.code.toByte()
        val cipher=controlCipher?:javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").also{controlCipher=it}
        val keySpec=controlKeySpec?:javax.crypto.spec.SecretKeySpec(riKey,"AES").also{controlKeySpec=it}
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,keySpec,javax.crypto.spec.GCMParameterSpec(128,iv))
        val sealed=cipher.doFinal(plain);val cipherText=sealed.copyOfRange(0,sealed.size-16);val tag=sealed.copyOfRange(sealed.size-16,sealed.size)
        val packet=ByteBuffer.allocate(8+16+cipherText.size).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort((4+16+cipherText.size).toShort()).putInt(sequence).put(tag).put(cipherText).array()
        NovaStreamEnet.nativeSend(handle,packet,channel,true)
    }
    fun sendGamepadState(buttons:Int,lt:Int,rt:Int,lx:Short,ly:Short,rx:Short,ry:Short){sendControl(GameStreamInput.INPUT_MESSAGE,GameStreamInput.multiController(buttons,lt,rt,lx,ly,rx,ry),GameStreamInput.GAMEPAD_CHANNEL)}
    fun sendMousePosition(x:Int,y:Int){sendControl(GameStreamInput.INPUT_MESSAGE,GameStreamInput.mousePosition(x,y,width,height),GameStreamInput.MOUSE_CHANNEL)}
    fun sendMouseButton(button:Int,down:Boolean){sendControl(GameStreamInput.INPUT_MESSAGE,GameStreamInput.mouseButton(button,down),GameStreamInput.MOUSE_CHANNEL)}
    fun sendVerticalScroll(amount:Int){if(amount!=0)sendControl(GameStreamInput.INPUT_MESSAGE,GameStreamInput.verticalScroll(amount),GameStreamInput.MOUSE_CHANNEL)}
    fun sendHorizontalScroll(amount:Int){if(amount!=0)sendControl(GameStreamInput.INPUT_MESSAGE,GameStreamInput.horizontalScroll(amount),GameStreamInput.MOUSE_CHANNEL)}
    fun sendKeyboard(packet:ByteArray){sendControl(GameStreamInput.INPUT_MESSAGE,packet,2)}

    private fun sdpAttribute(body: String, name: String): Int =
        Regex("(?im)^a=" + Regex.escape(name) + ":\\s*(\\d+)\\s*$")
            .find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun serverPort(transport: String?): Int? =
        transport?.let { Regex("server_port=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /**
     * Sunshine sends stereo Opus in RTP payload type 97. Audio encryption is
     * explicitly disabled in the ANNOUNCE SDP for this client. MediaCodec's
     * platform Opus decoder keeps this path hardware/platform-native.
     */
    private fun startAudioPlayback() {
        var createdCodec: MediaCodec? = null
        try {
            val format = MediaFormat.createAudioFormat("audio/opus", 48000, 2).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                    .put("OpusHead".toByteArray(Charsets.US_ASCII))
                    .put(1).put(2).putShort(312).putInt(48000).putShort(0).put(0).array()
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
                setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                    .putLong(6_500_000L).apply { rewind() })
                setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                    .putLong(80_000_000L).apply { rewind() })
            }
            val codec = MediaCodec.createDecoderByType("audio/opus")
            createdCodec = codec
            codec.configure(format, null, null, 0)
            codec.start()
            audioDecoder = codec

            val minBuffer = AudioTrack.getMinBufferSize(
                48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                .setBufferSizeInBytes(maxOf(minBuffer, 9600))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            track.play()
            audioStatus = "Opus audio active"
            audioWorker = thread(name = "NovaStream-Audio", isDaemon = true) { receiveAudio() }
        } catch (e: Exception) {
            audioStatus = "audio unavailable: ${e.message ?: e.javaClass.simpleName}"
            onStatus("Audio output unavailable; video will continue. ${e.message ?: e.javaClass.simpleName}")
            try { audioTrack?.release() } catch (_: Exception) {}
            audioTrack = null
            val failedCodec = audioDecoder ?: createdCodec
            try { failedCodec?.stop() } catch (_: Exception) {}
            try { failedCodec?.release() } catch (_: Exception) {}
            audioDecoder = null
        }
    }

    private fun receiveAudio() {
        val socket = audioSocket ?: return
        var lastSequence = -1
        var baseTimestamp = -1L
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val packetBuffer = ByteArray(2048)
                val packet = DatagramPacket(packetBuffer, packetBuffer.size)
                socket.receive(packet)
                val data = packet.data.copyOf(packet.length)
                if (data.size < 13 || (data[0].toInt() and 0xC0) != 0x80) continue
                val payloadType = data[1].toInt() and 0x7F
                if (payloadType != 97) continue // 127 is an Opus FEC parity packet
                var offset = 12 + ((data[0].toInt() and 0x0F) * 4)
                if ((data[0].toInt() and 0x10) != 0) {
                    if (data.size < offset + 4) continue
                    val extensionWords = ((data[offset + 2].toInt() and 0xFF) shl 8) or
                        (data[offset + 3].toInt() and 0xFF)
                    offset += 4 + extensionWords * 4
                }
                var end = data.size
                if ((data[0].toInt() and 0x20) != 0) {
                    val padding = data.last().toInt() and 0xFF
                    end -= padding
                }
                if (offset >= end) continue

                val sequence = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
                if (lastSequence >= 0) {
                    val delta = (sequence - lastSequence) and 0xFFFF
                    if (delta == 0 || delta > 0x8000) continue
                }
                lastSequence = sequence
                val timestamp = ((data[4].toLong() and 0xFF) shl 24) or
                    ((data[5].toLong() and 0xFF) shl 16) or
                    ((data[6].toLong() and 0xFF) shl 8) or
                    (data[7].toLong() and 0xFF)
                if (baseTimestamp < 0) baseTimestamp = timestamp
                val ptsUs = (((timestamp - baseTimestamp) and 0xFFFFFFFFL) * 1_000_000L) / 48000L

                val codec = audioDecoder ?: break
                val inputIndex = codec.dequeueInputBuffer(1000)
                if (inputIndex >= 0) {
                    val input = codec.getInputBuffer(inputIndex)
                    if (input != null) {
                        input.clear()
                        val length = end - offset
                        if (length <= input.remaining()) {
                            input.put(data, offset, length)
                            codec.queueInputBuffer(inputIndex, 0, length, ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                        }
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    }
                }
                var outputIndex = codec.dequeueOutputBuffer(info, 0)
                while (outputIndex >= 0) {
                    val output = codec.getOutputBuffer(outputIndex)
                    if (output != null && info.size > 0) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        audioTrack?.write(output, info.size, AudioTrack.WRITE_BLOCKING)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    outputIndex = codec.dequeueOutputBuffer(info, 0)
                }
            } catch (_: java.net.SocketTimeoutException) {
                // The video path remains independent if audio packets pause.
            } catch (e: Exception) {
                if (running.get()) onStatus("Audio receiver: ${e.message ?: "audio decode error"}")
                break
            }
        }
    }

    private fun startDecoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }
    }

    /**
     * ENet must be serviced continuously so ACKs and retransmissions are not
     * held until the much slower keepalive timer. A short blocking poll keeps
     * reliable mouse/gamepad input responsive without busy-spinning.
     */
    private fun startEnetService() {
        val handle = enetHandle
        enetServiceWorker = thread(name = "NovaStream-ENet-Service", isDaemon = true) {
            while (running.get() && enetHandle == handle) {
                try {
                    NovaStreamEnet.nativeService(handle, 3)
                } catch (e: Exception) {
                    if (running.get()) onStatus("ENet service error: ${e.message ?: "connection error"}")
                    break
                }
            }
        }
    }

    private fun startPings() {
        pingWorker = thread(name = "NovaStream-Ping", isDaemon = true) {
            var seq = 0
            var lastMediaPing = 0L
            val payload = ByteArray(20)
            val token = pingPayload.toByteArray(Charsets.US_ASCII).copyOf(16)
            while (running.get()) {
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastMediaPing >= 500) {
                        if (pingPayload.isNotBlank()) {
                            System.arraycopy(token, 0, payload, 0, 16)
                            ByteBuffer.wrap(payload, 16, 4).order(ByteOrder.BIG_ENDIAN).putInt(seq++)
                            videoSocket?.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), videoServerPort))
                            audioSocket?.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), audioServerPort))
                        } else {
                            val legacy = "PING".toByteArray()
                            videoSocket?.send(DatagramPacket(legacy, legacy.size, InetAddress.getByName(host), videoServerPort))
                            audioSocket?.send(DatagramPacket(legacy, legacy.size, InetAddress.getByName(host), audioServerPort))
                        }
                        lastMediaPing = now
                    }
                    if (enetHandle != 0L) {
                        sendControl(0x0200, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(4).putInt(0).array())
                    }
                    Thread.sleep(100)
                } catch (_: Exception) { if (running.get()) Thread.sleep(100) }
            }
        }
    }

    private data class VideoShard(val index: Int, val payload: ByteArray)
    private data class VideoBlock(val expected: Int, val shards: MutableMap<Int, VideoShard> = mutableMapOf())
    private data class VideoFrame(val blockCount: Int, val blocks: MutableMap<Int, VideoBlock> = mutableMapOf())

    private fun receiveVideo() {
        val frames = linkedMapOf<Int, VideoFrame>()
        val socket = videoSocket ?: return
        val packetBuffer = ByteArray(2048)
        val streamStartedAt = System.currentTimeMillis()
        var lastStats = streamStartedAt
        while (running.get()) {
            try {
                val packet = DatagramPacket(packetBuffer, packetBuffer.size)
                socket.receive(packet)
                val data = packet.data.copyOf(packet.length)
                if (data.size < 32 || (data[0].toInt() and 0x10) == 0) continue
                packetsReceived++
                bytesReceived += data.size
                val frameId = leInt(data, 20)
                val multi = data[27].toInt() and 0xff
                val blockIndex = (multi ushr 4) and 0x03
                val blockCount = ((multi ushr 6) and 0x03) + 1
                val fec = leInt(data, 28)
                val shardIndex = (fec ushr 12) and 0x3ff
                val dataShards = (fec ushr 22) and 0x3ff
                if (dataShards <= 0 || shardIndex >= dataShards) continue
                val frame = frames.getOrPut(frameId) { VideoFrame(blockCount) }
                val block = frame.blocks.getOrPut(blockIndex) { VideoBlock(dataShards) }
                block.shards[shardIndex] = VideoShard(shardIndex, data.copyOfRange(32, data.size))
                val complete = frame.blocks.size == frame.blockCount &&
                    (0 until frame.blockCount).all { index ->
                        val b = frame.blocks[index]
                        b != null && b.shards.size >= b.expected
                    }
                if (complete) {
                    val accessUnit = ByteArrayOutputStream()
                    for (index in 0 until frame.blockCount) {
                        val b = frame.blocks[index]!!
                        for (shard in 0 until b.expected) accessUnit.write(b.shards[shard]!!.payload)
                    }
                    // Each RTP packet's 32-byte transport header (RTP + extension +
                    // NV_VIDEO_PACKET) was removed before its payload was added above.
                    // The remaining bytes are already the H.264 access unit. Do not
                    // strip another 8 bytes or infer a length from H.264 payload bytes:
                    // that corrupts the start code and can make every frame undecodable.
                    val bytes = accessUnit.toByteArray()
                    if (bytes.isNotEmpty()) {
                        queueFrame(bytes, frameId)
                    }
                    frames.remove(frameId)
                }
                if (frames.size > 12) frames.remove(frames.keys.first())
                val now = System.currentTimeMillis()
                if (framesDecoded == 0L && now - streamStartedAt > 15000L) throw IllegalStateException("Video packets arrived, but no complete H.264 frame reached the decoder")
                if (now - lastStats >= 1000) {
                    onStats(packetsReceived, bytesReceived)
                    lastStats = now
                }
            } catch (_: java.net.SocketTimeoutException) {
                val now = System.currentTimeMillis()
                if (packetsReceived == 0L && now - streamStartedAt > 10000L) throw IllegalStateException("No video packets received from Sunshine. Check the PC firewall and local network.")
                if (framesDecoded == 0L && now - streamStartedAt > 15000L) throw IllegalStateException("No complete H.264 frame decoded from Sunshine")
                if (now - lastStats >= 1000) {
                    onStats(packetsReceived, bytesReceived)
                    lastStats = now
                }
            } catch (e: Exception) {
                if (e is IllegalStateException) throw e
                if (running.get()) onStatus("Video receiver: ${e.message ?: "network error"}")
            }
        }
    }

    private fun queueFrame(bytes: ByteArray, frameIndex: Int) {
        val codec = decoder ?: return
        val inputIndex = codec.dequeueInputBuffer(0)
        if (inputIndex >= 0) {
            val input = codec.getInputBuffer(inputIndex) ?: return
            input.clear()
            if (bytes.size <= input.remaining()) {
                input.put(bytes)
                val pts = frameIndex.toLong() * 1_000_000L / fps.coerceAtLeast(1)
                codec.queueInputBuffer(inputIndex, 0, bytes.size, pts, 0)
            } else {
                codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
            }
        }
        val info = MediaCodec.BufferInfo()
        var output = codec.dequeueOutputBuffer(info, 0)
        while (output >= 0) {
            codec.releaseOutputBuffer(output, true)
            framesDecoded++
            output = codec.dequeueOutputBuffer(info, 0)
        }
    }

    private fun leInt(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
