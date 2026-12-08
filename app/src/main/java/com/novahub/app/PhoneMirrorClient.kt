package com.novahub.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.shell.AdbShellPacketV2
import com.flyfishxu.kadb.shell.AdbShellStream
import com.flyfishxu.kadb.stream.AdbStream
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.Random

/**
 * Mirrors an Android phone's screen into NovaLink over the phone's own wireless
 * debugging channel.
 *
 * adb has no video primitive, so the phone needs a device-side helper. NovaLink
 * pushes scrcpy's server jar (Apache-2.0) to /data/local/tmp and runs it with
 * app_process under the adb shell user. That server captures the display and
 * encodes H.264 with the phone's hardware encoder. It then listens on the
 * abstract socket scrcpy_<scid>; this class opens that socket through adb, parses
 * scrcpy's packet framing and feeds the NAL units to a second MediaCodec decoder
 * that renders onto the phone SurfaceView.
 *
 * The scrcpy framing used here is the 5.x format:
 *   64 bytes  device name (UTF-8, NUL padded)
 *    4 bytes  video codec id, big-endian ("h264" = 0x68323634); 0/1 mean the
 *             phone disabled the stream
 *   12 bytes  session metadata: flags (MSB set), width, height
 *   12 bytes  per packet: pts + flags (8 bytes), payload size (4 bytes)
 *  Packet flag bit 62 marks codec config (SPS/PPS), bit 61 a key frame.
 */
class PhoneMirrorClient(
    private val context: Context,
    private val host: String,
    private val port: Int,
    private val maxSize: Int,
    private val surface: Surface,
    private val onState: (state: String, message: String) -> Unit,
    private val onVideoSize: (width: Int, height: Int) -> Unit
) {
    companion object {
        private const val SERVER_VERSION = "5.0.1"
        private const val ASSET_JAR = "scrcpy-server.jar"
        private const val REMOTE_JAR = "/data/local/tmp/novalink-scrcpy.jar"
        private const val CERT_FILE = "adb-cert.pem"
        private const val KEY_FILE = "adb-key.pem"
        private const val MIN_JAR_BYTES = 500_000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val CODEC_ID_H264 = 0x68323634
        private const val FLAG_SESSION = 1L shl 63
        private const val FLAG_CONFIG = 1L shl 62
        private const val FLAG_KEY_FRAME = 1L shl 61
        private const val PTS_MASK = FLAG_KEY_FRAME - 1
        private const val MAX_PACKET_BYTES = 8 * 1024 * 1024
        private const val MIME_TYPE = "video/avc"
        private const val TEN_YEARS_MS = 10L * 365 * 24 * 60 * 60 * 1000

        /**
         * NovaLink keeps one adb identity. The first pairing stores the phone's
         * trust for this key, so later sessions connect without pairing again.
         */
        @Synchronized
        fun ensureIdentity(context: Context) {
            val certFile = File(context.filesDir, CERT_FILE)
            val keyFile = File(context.filesDir, KEY_FILE)
            if (certFile.exists() && keyFile.exists()) {
                val cert = certFile.readBytes()
                // KadbCert.set() stores the certificate before validating it, so an
                // expired identity must be rejected here or KadbCert.get() would keep
                // returning it instead of generating a fresh one.
                if (certificateIsValid(cert)) {
                    try {
                        KadbCert.set(cert, keyFile.readBytes())
                        return
                    } catch (t: Throwable) {
                        NovaLinkLog.add("phone mirror: stored adb key unusable (${t.message}); generating a new one")
                    }
                } else {
                    NovaLinkLog.add("phone mirror: stored adb certificate expired; generating a new one")
                }
            }
            val identity = KadbCert.get(notAfter = System.currentTimeMillis() + TEN_YEARS_MS, cn = "NovaLink")
            certFile.writeBytes(identity.first)
            keyFile.writeBytes(identity.second)
            NovaLinkLog.add("phone mirror: generated a new adb identity")
        }

        private fun certificateIsValid(pem: ByteArray): Boolean = try {
            val certificate = java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(pem.inputStream()) as java.security.cert.X509Certificate
            certificate.checkValidity()
            true
        } catch (_: Throwable) {
            false
        }

        /** Pairs with the phone's wireless-debugging pairing port using its 6-digit code. */
        fun pair(context: Context, host: String, port: Int, code: String) {
            ensureIdentity(context)
            runBlocking { Kadb.pair(host, port, code) }
        }
    }

    @Volatile private var stopped = false
    private var worker: Thread? = null
    private var kadb: Kadb? = null
    private var shell: AdbShellStream? = null
    private var shellThread: Thread? = null
    private var video: AdbStream? = null
    private var decoder: MediaCodec? = null
    private var codecConfig: ByteArray? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var loggedShellLines = 0
    @Volatile private var shellFailure: String? = null
    @Volatile private var failed = false

    fun start() {
        if (worker != null) return
        stopped = false
        worker = Thread({ runSession() }, "novalink-phone-mirror").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        // Closing these from any thread unblocks the worker's reads.
        runCatching { video?.close() }
        runCatching { shell?.close() }
        runCatching { kadb?.close() }
        worker?.interrupt()
        // Kadb's reader parks on a shared message queue, where closing the socket
        // is not enough to wake the thread that drains the helper's output.
        shellThread?.interrupt()
    }

    private fun runSession() {
        try {
            onState("starting", "Preparing NovaLink's adb identity…")
            ensureIdentity(context)

            val localJar = File(context.filesDir, ASSET_JAR)
            if (!localJar.exists() || localJar.length() < MIN_JAR_BYTES) {
                context.assets.open(ASSET_JAR).use { input ->
                    localJar.outputStream().use { output -> input.copyTo(output) }
                }
            }

            onState("starting", "Connecting to $host:$port — if the phone asks, tap Allow.")
            val connection = Kadb.create(host, port, CONNECT_TIMEOUT_MS, 0)
            kadb = connection

            onState("starting", "Uploading the phone-side capture helper…")
            connection.push(localJar, REMOTE_JAR, 420, System.currentTimeMillis())

            val scid = Random().nextInt() and 0x7FFFFFFF
            val scidHex = String.format("%08x", scid)
            val bitRate = if (maxSize >= 1920) 12_000_000 else 8_000_000
            val command = "CLASSPATH=$REMOTE_JAR app_process / com.genymobile.scrcpy.Server $SERVER_VERSION " +
                "scid=$scidHex log_level=info video=true audio=false control=false " +
                "tunnel_forward=true send_dummy_byte=false send_device_meta=true " +
                "send_frame_meta=true send_stream_meta=true cleanup=true power_on=false " +
                "stay_awake=false max_size=$maxSize max_fps=60 video_bit_rate=$bitRate"
            NovaLinkLog.add("phone mirror: starting helper scid=$scidHex max=$maxSize")

            val shellStream = connection.openShell(command)
            shell = shellStream
            val shellDrain = Thread({ drainShell(shellStream) }, "novalink-phone-shell")
            shellDrain.isDaemon = true
            shellThread = shellDrain
            shellDrain.start()

            onState("starting", "Waiting for the phone's screen encoder…")
            val videoStream = openVideo(connection, scidHex)
            video = videoStream
            readVideo(videoStream)
        } catch (t: Throwable) {
            if (!stopped) {
                failed = true
                val message = describeFailure(t)
                NovaLinkLog.error("phone mirror failed: $message")
                onState("error", message)
            }
        } finally {
            releaseDecoder()
            runCatching { video?.close() }
            video = null
            runCatching { shell?.close() }
            shell = null
            runCatching { kadb?.close() }
            kadb = null
            if (!stopped && !failed) onState("stopped", "Phone mirror stopped.")
        }
    }

    /**
     * The helper needs a moment to start listening on its abstract socket. adb
     * refuses the OPEN until then, so retry briefly instead of failing the mirror.
     */
    private fun openVideo(connection: Kadb, scidHex: String): AdbStream {
        var last: Throwable? = null
        for (attempt in 0 until 40) {
            if (stopped) throw IOException("stopped")
            try {
                return connection.open("localabstract:scrcpy_$scidHex")
            } catch (t: Throwable) {
                last = t
                shellFailure?.let { throw IOException(it) }
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    throw IOException("stopped")
                }
            }
        }
        throw IOException(
            "the phone did not open the screen stream" +
                (last?.message?.let { " ($it)" } ?: "")
        )
    }

    private fun readVideo(stream: AdbStream) {
        val source = stream.source
        val header = ByteArray(12)
        val deviceName = ByteArray(64)
        source.readFully(deviceName)

        val codecId = source.readInt()
        if (codecId != CODEC_ID_H264) {
            throw IOException(
                when (codecId) {
                    0, 1 -> "the phone could not start screen capture (code $codecId)"
                    else -> "the phone chose an unsupported codec (0x" + Integer.toHexString(codecId) + ")"
                }
            )
        }

        source.readFully(header)
        if ((header[0].toInt() and 0x80) == 0) throw IOException("unexpected phone stream header")
        videoWidth = readInt(header, 4)
        videoHeight = readInt(header, 8)
        if (videoWidth <= 0 || videoHeight <= 0) throw IOException("the phone reported an invalid screen size")
        onVideoSize(videoWidth, videoHeight)
        onState("streaming", "Mirroring $videoWidth × $videoHeight from the phone.")

        while (!stopped) {
            source.readFully(header)
            if ((header[0].toInt() and 0x80) != 0) {
                // Session packet: the phone resized or rotated its display.
                val width = readInt(header, 4)
                val height = readInt(header, 8)
                if (width > 0 && height > 0 && (width != videoWidth || height != videoHeight || decoder == null)) {
                    videoWidth = width
                    videoHeight = height
                    onVideoSize(width, height)
                    // The next frame reconfigures; keep the cached codec config for it.
                    releaseDecoder()
                }
                continue
            }

            val ptsAndFlags = readLong(header, 0)
            val size = readInt(header, 8)
            if (size <= 0 || size > MAX_PACKET_BYTES) throw IOException("invalid phone frame size $size")
            val data = ByteArray(size)
            source.readFully(data)

            if ((ptsAndFlags and FLAG_CONFIG) != 0L) {
                codecConfig = data
                configureDecoder(data)
                continue
            }
            if (decoder == null) configureDecoder(codecConfig ?: data)
            feedFrame(data, ptsAndFlags and PTS_MASK, (ptsAndFlags and FLAG_KEY_FRAME) != 0L)
        }
    }

    private fun configureDecoder(config: ByteArray) {
        releaseDecoder()
        if (videoWidth <= 0 || videoHeight <= 0) return

        val format = MediaFormat.createVideoFormat(MIME_TYPE, videoWidth, videoHeight)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        val units = splitNalUnits(config)
        val sps = units.firstOrNull { nalUnitType(it) == 7 }
        val pps = units.firstOrNull { nalUnitType(it) == 8 }
        if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        if (sps == null) format.setByteBuffer("csd-0", ByteBuffer.wrap(config))

        val codec = MediaCodec.createDecoderByType(MIME_TYPE)
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
        } catch (t: Throwable) {
            // Never leak a half-configured decoder: they are a scarce global resource.
            runCatching { codec.release() }
            throw t
        }
        decoder = codec
        NovaLinkLog.add("phone mirror: decoder ready ${videoWidth}x$videoHeight")
    }

    private fun feedFrame(data: ByteArray, presentationTimeUs: Long, keyFrame: Boolean) {
        val codec = decoder ?: return
        try {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null || buffer.capacity() < data.size) {
                    // Never truncate a frame: queue it empty and let the decoder skip it.
                    codec.queueInputBuffer(index, 0, 0, presentationTimeUs, 0)
                } else {
                    buffer.clear()
                    buffer.put(data)
                    codec.queueInputBuffer(
                        index, 0, data.size, presentationTimeUs,
                        if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    )
                }
            }
            drainDecoder(codec)
        } catch (e: IllegalStateException) {
            NovaLinkLog.add("phone mirror: decoder rejected a frame (${e.message})")
        }
    }

    private fun drainDecoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                codec.releaseOutputBuffer(index, true)
            } else {
                return
            }
        }
    }

    private fun releaseDecoder() {
        val codec = decoder ?: return
        decoder = null
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun drainShell(shellStream: AdbShellStream) {
        val text = StringBuilder()
        try {
            while (!stopped) {
                val packet = shellStream.read()
                when (packet.id) {
                    AdbShellPacketV2.ID_EXIT -> {
                        // Kadb's shell-v2 exit packet carries the status as one raw
                        // byte, so decoding it as text produced a control character.
                        val status = packet.payload.firstOrNull()?.toInt()?.and(0xff) ?: -1
                        NovaLinkLog.add("phone mirror: phone-side helper exited (status $status)")
                        if (shellFailure == null) shellFailure = "the phone-side helper exited (status $status)"
                        return
                    }
                    AdbShellPacketV2.ID_STDOUT, AdbShellPacketV2.ID_STDERR -> Unit
                    else -> continue
                }
                text.append(String(packet.payload, Charsets.UTF_8))
                while (true) {
                    val newline = text.indexOf("\n")
                    if (newline < 0) break
                    val line = text.substring(0, newline).trim()
                    text.delete(0, newline + 1)
                    if (line.isNotEmpty() && loggedShellLines < 60) {
                        loggedShellLines++
                        NovaLinkLog.add("phone${if (packet.id == AdbShellPacketV2.ID_STDERR) "-err" else ""}: ${line.take(200)}")
                    }
                }
                if (text.length > 4096) text.setLength(0)
            }
        } catch (_: Throwable) {
            // The stream closes when the mirror stops; nothing to report.
        }
    }

    private fun describeFailure(t: Throwable): String {
        shellFailure?.let { return it }
        val message = t.message.orEmpty()
        return when {
            t is UnknownHostException -> "Could not resolve $host. Check the phone's address."
            t is ConnectException || t is SocketTimeoutException ->
                "Could not reach $host:$port. Turn on Wireless debugging and confirm the connect port."
            t is java.io.EOFException ->
                "The phone closed the screen stream. Keep its screen on and unlocked, then try again."
            message.contains("Connection failed", ignoreCase = true) ->
                "The phone refused the adb connection. Confirm Wireless debugging is on and allow NovaLink on the phone."
            message.contains("AUTH", ignoreCase = true) ||
                message.contains("authentication", ignoreCase = true) ->
                "The phone did not accept NovaLink's adb key. Pair again, then start the mirror."
            t is IOException && message.isNotBlank() -> message
            message.isNotBlank() -> message
            else -> t.javaClass.simpleName
        }
    }

    /** Splits an Annex-B buffer into NAL units, keeping each unit's start code. */
    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var index = 0
        while (index + 3 < data.size) {
            if (data[index] == 0.toByte() && data[index + 1] == 0.toByte()) {
                if (data[index + 2] == 1.toByte()) {
                    starts.add(index)
                    index += 3
                    continue
                }
                if (index + 3 < data.size && data[index + 2] == 0.toByte() && data[index + 3] == 1.toByte()) {
                    starts.add(index)
                    index += 4
                    continue
                }
            }
            index++
        }
        if (starts.isEmpty()) return listOf(data)
        return starts.mapIndexed { position, start ->
            val end = if (position + 1 < starts.size) starts[position + 1] else data.size
            data.copyOfRange(start, end)
        }
    }

    private fun nalUnitType(unit: ByteArray): Int {
        val startCode = if (unit.size > 2 && unit[2] == 1.toByte()) 3 else 4
        if (unit.size <= startCode) return -1
        return unit[startCode].toInt() and 0x1f
    }

    private fun readInt(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xff) shl 24) or
            ((buffer[offset + 1].toInt() and 0xff) shl 16) or
            ((buffer[offset + 2].toInt() and 0xff) shl 8) or
            (buffer[offset + 3].toInt() and 0xff)

    private fun readLong(buffer: ByteArray, offset: Int): Long {
        var value = 0L
        for (position in 0 until 8) {
            value = (value shl 8) or (buffer[offset + position].toLong() and 0xff)
        }
        return value
    }
}
