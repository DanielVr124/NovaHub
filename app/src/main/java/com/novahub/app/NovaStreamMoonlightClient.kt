package com.novahub.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One diagnostics sample for the in-session overlay. Frame rates and bitrate are
 * measured over a sampling window; RTT and packet counters come from Moonlight's
 * native core.
 */
internal data class StreamMetrics(
    val width: Int,
    val height: Int,
    val fps: Int,
    val renderFps: Float,
    val decodeFps: Float,
    val bitrateMbps: Float,
    val rttMs: Int,
    val packetLossPercent: Float
)

/**
 * GameStream client backed by Moonlight's native protocol engine. Moonlight
 * owns RTSP, RTP/FEC, encryption, packet ordering, and reliable input; Android
 * MediaCodec and AudioTrack handle device-side rendering.
 */
internal class NovaStreamMoonlightClient(
    private val host: String,
    private val appVersion: String,
    private val gfeVersion: String,
    private val sessionUrl: String,
    private val codecSupport: Int,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateMbps: Int,
    private val remote: Boolean,
    private val riKey: ByteArray,
    private val riKeyId: Int,
    private val surface: Surface,
    private val onStatus: (String) -> Unit,
    private val onStats: (Long, Long) -> Unit
) {
    companion object {
        private const val DR_OK = 0
        private const val DR_NEED_IDR = -1
        private const val MAX_QUEUED_FRAMES = 24
    }

    private val running = AtomicBoolean(false)
    @Volatile private var videoCodec: MediaCodec? = null
    @Volatile private var audioCodec: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private val spsBuffers = ArrayList<ByteArray>()
    private val ppsBuffers = ArrayList<ByteArray>()
    @Volatile private var lastVideoFrameNumber = -1
    @Volatile private var csdSubmitted = false
    @Volatile private var videoOutputFrames = 0L
    @Volatile private var decodedBytes = 0L
    @Volatile private var firstVideoDataReported = false
    @Volatile private var firstVideoOutputReported = false
    // Diagnostics sampling: host frames that arrived, device frames that decoded,
    // decoded payload bytes, all counted over a window of at least 400 ms so a
    // 90 Hz stream reports a steady rate instead of the gap between two frames.
    private val framesReceived = AtomicLong(0L)
    private val metricsLock = Any()
    @Volatile private var metricsWindowStartedAt = 0L
    private var windowFramesReceived = 0L
    private var windowFramesRendered = 0L
    private var windowBytes = 0L
    @Volatile private var decodedWidth = width
    @Volatile private var decodedHeight = height
    @Volatile private var decodedFps = fps
    @Volatile private var lastMetrics = StreamMetrics(width, height, fps, 0f, 0f, 0f, 0, 0f)

    // Video is decoded on its own thread. Submitting each frame on Moonlight's
    // network thread blocked that thread for up to 10 ms, so the core refused
    // frames and asked Sunshine for new keyframes; the picture then ran at a low
    // and uneven frame rate. The worker drops the oldest picture when the decoder
    // falls behind, which keeps latency low instead of dropping every frame.
    private val decodeQueue = LinkedBlockingDeque<PendingFrame>(MAX_QUEUED_FRAMES)
    private val decodeRunning = AtomicBoolean(false)
    @Volatile private var decodeThread: Thread? = null
    private val decodeDropped = AtomicLong(0L)
    @Volatile private var codecConfig: ByteArray? = null

    private class PendingFrame(val picture: ByteArray, val config: ByteArray?, val pts: Long)

    fun start() {
        check(running.compareAndSet(false, true)) { "Moonlight stream is already running" }
        check(surface.isValid) { "The video surface is not ready" }
        onStatus("Starting Moonlight streaming core…")
        val result = NovaStreamMoonlight.nativeStartConnection(
            this, host, appVersion, gfeVersion, sessionUrl, codecSupport,
            width, height, fps, bitrateMbps, riKey, riKeyId, remote
        )
        if (result != 0) {
            running.set(false)
            throw IllegalStateException("Moonlight could not start the stream (native error " + result + ")")
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { NovaStreamMoonlight.nativeStopConnection() } catch (_: Exception) { }
        releaseVideo()
        releaseAudio()
    }

    fun sendGamepadState(buttons: Int, leftTrigger: Int, rightTrigger: Int,
                         leftX: Short, leftY: Short, rightX: Short, rightY: Short) {
        if (running.get()) NovaStreamMoonlight.nativeSendGamepad(
            buttons, leftTrigger, rightTrigger, leftX, leftY, rightX, rightY
        )
    }

    fun sendMousePosition(x: Int, y: Int) {
        if (running.get()) NovaStreamMoonlight.nativeSendMousePosition(x, y, width, height)
    }

    fun sendMouseButton(button: Int, down: Boolean) {
        if (running.get()) NovaStreamMoonlight.nativeSendMouseButton(button, down)
    }

    fun sendVerticalScroll(amount: Int) {
        if (running.get() && amount != 0) NovaStreamMoonlight.nativeSendVerticalScroll(amount)
    }

    fun sendHorizontalScroll(amount: Int) {
        if (running.get() && amount != 0) NovaStreamMoonlight.nativeSendHorizontalScroll(amount)
    }

    fun sendKeyboard(packet: ByteArray) {
        if (!running.get() || packet.size < 14) return
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val action = buffer.getInt(4)
        val key = buffer.getShort(9)
        val modifiers = packet[11]
        NovaStreamMoonlight.nativeSendKeyboard(key, if (action == 3) 0x03 else 0x04, modifiers, 0)
    }

    // Called by the Moonlight common-core JNI callbacks.
    fun onVideoSetup(videoFormat: Int, streamWidth: Int, streamHeight: Int, redrawRate: Int, flags: Int): Int {
        return try {
            releaseVideo()
            spsBuffers.clear()
            ppsBuffers.clear()
            lastVideoFrameNumber = -1
            csdSubmitted = false
            videoOutputFrames = 0
            decodedBytes = 0
            firstVideoDataReported = false
            firstVideoOutputReported = false
            framesReceived.set(0L)
            decodedWidth = streamWidth
            decodedHeight = streamHeight
            decodedFps = redrawRate.coerceAtLeast(1)
            synchronized(metricsLock) {
                metricsWindowStartedAt = 0L
                windowFramesReceived = 0L
                windowFramesRendered = 0L
                windowBytes = 0L
            }
            lastMetrics = StreamMetrics(decodedWidth, decodedHeight, decodedFps, 0f, 0f, 0f, 0, 0f)
            val mime = when {
                (videoFormat and 0x000f) != 0 -> "video/avc"
                (videoFormat and 0x0f00) != 0 -> "video/hevc"
                (videoFormat and 0xf000) != 0 -> "video/av01"
                else -> throw IllegalArgumentException("Unsupported Moonlight video format " + videoFormat.toString(16))
            }
            val codec = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, streamWidth, streamHeight).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (streamWidth * streamHeight).coerceAtMost(16 * 1024 * 1024))
                setInteger(MediaFormat.KEY_FRAME_RATE, redrawRate.coerceAtLeast(1))
                // Low-latency mode stops the decoder holding finished frames back
                // to smooth playback, which shows up as a lower frame rate here.
                if (android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            codec.configure(format, surface, null, 0)
            codec.start()
            videoCodec = codec
            onStatus("Video decoder ready: " + codec.name + " · " + mime.substringAfterLast('/').uppercase() +
                " " + streamWidth + "×" + streamHeight + " @ " + redrawRate + " FPS; waiting for video data")
            DR_OK
        } catch (e: Exception) {
            onStatus("Stream error: video decoder setup failed — " + (e.message ?: e.javaClass.simpleName))
            DR_NEED_IDR
        }
    }

    fun onVideoStart() {
        onStatus("Video pipeline started; waiting for Sunshine frames…")
    }

    fun onVideoStop() {
        try { videoCodec?.flush(); csdSubmitted = false } catch (_: Exception) { }
    }

    fun onVideoCleanup() { releaseVideo() }

    // Preserve Moonlight's per-buffer types: SPS/PPS are codec configuration,
    // not picture data, and must be submitted with BUFFER_FLAG_CODEC_CONFIG.
    fun onVideoFrame(
        data: ByteArray,
        bufferLengths: IntArray,
        bufferTypes: IntArray,
        frameNumber: Int,
        frameType: Int,
        presentationTimeUs: Long
    ): Int {
        // Count arrival even when the decoder has no buffer yet: this is the rate the
        // host produces frames at, not the rate the device manages to decode.
        framesReceived.incrementAndGet()
        if (videoCodec == null) return DR_NEED_IDR
        if (bufferLengths.size != bufferTypes.size) return DR_NEED_IDR
        var totalLength = 0L
        for (length in bufferLengths) {
            if (length <= 0) return DR_NEED_IDR
            totalLength += length.toLong()
        }
        if (totalLength != data.size.toLong()) return DR_NEED_IDR

        return try {
            if (frameType == 1 && frameNumber != lastVideoFrameNumber) {
                spsBuffers.clear()
                ppsBuffers.clear()
            }
            lastVideoFrameNumber = frameNumber
            var offset = 0
            val pictureParts = ArrayList<ByteArray>()
            for (i in bufferLengths.indices) {
                val length = bufferLengths[i]
                val part = data.copyOfRange(offset, offset + length)
                offset += length
                when (bufferTypes[i]) {
                    1 -> spsBuffers.add(part)
                    2 -> ppsBuffers.add(part)
                    3 -> { /* VPS is not expected for the negotiated H.264 stream. */ }
                    else -> pictureParts.add(part)
                }
            }
            if (pictureParts.isEmpty()) return DR_OK
            if (!firstVideoDataReported) {
                firstVideoDataReported = true
                onStatus("Sunshine video data received; preparing the first decoded frame…")
            }

            if (spsBuffers.isNotEmpty() || ppsBuffers.isNotEmpty()) {
                val joined = ByteArray(spsBuffers.sumOf { it.size } + ppsBuffers.sumOf { it.size })
                var at = 0
                (spsBuffers + ppsBuffers).forEach { part -> part.copyInto(joined, at); at += part.size }
                codecConfig = joined
            }

            val pictureSize = pictureParts.sumOf { it.size }
            val picture = ByteArray(pictureSize)
            var at = 0
            pictureParts.forEach { part -> part.copyInto(picture, at); at += part.size }
            val pts = if (presentationTimeUs > 0L) presentationTimeUs
                else frameNumber.toLong().coerceAtLeast(0L) * 1_000_000L / fps.coerceAtLeast(1)
            decodedBytes += pictureSize
            enqueueFrame(PendingFrame(picture, codecConfig, pts))
            DR_OK
        } catch (e: Exception) {
            onStatus("Stream error: video decode submission failed — " + (e.message ?: e.javaClass.simpleName))
            DR_NEED_IDR
        }
    }

    /** Hands one picture to the decode worker without blocking Moonlight's network thread. */
    private fun enqueueFrame(frame: PendingFrame) {
        if (decodeRunning.compareAndSet(false, true)) {
            val worker = Thread({ decodeLoop() }, "NovaLink-VideoDecode").apply {
                priority = Thread.NORM_PRIORITY + 1
            }
            decodeThread = worker
            worker.start()
        }
        if (!decodeQueue.offerLast(frame)) {
            decodeQueue.pollFirst()
            decodeDropped.incrementAndGet()
            decodeQueue.offerLast(frame)
        }
    }

    private fun decodeLoop() {
        while (decodeRunning.get()) {
            val frame = try {
                decodeQueue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue
            val codec = videoCodec ?: continue
            try {
                submitPicture(codec, frame)
            } catch (e: Exception) {
                onStatus("Stream error: video decode failed — " + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun submitPicture(codec: MediaCodec, frame: PendingFrame) {
        if (!csdSubmitted) {
            val config = frame.config
            if (config != null && config.isNotEmpty()) {
                val configIndex = codec.dequeueInputBuffer(20_000)
                if (configIndex < 0) { decodeDropped.incrementAndGet(); return }
                val configInput = codec.getInputBuffer(configIndex)
                if (configInput == null) return
                if (config.size > configInput.capacity()) {
                    codec.queueInputBuffer(configIndex, 0, 0, 0, 0)
                    onStatus("Stream error: H.264 codec configuration exceeds decoder input buffer")
                    return
                }
                configInput.clear()
                configInput.put(config)
                codec.queueInputBuffer(configIndex, 0, config.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                csdSubmitted = true
                onStatus("H.264 SPS/PPS configured; submitting video frames…")
            }
        }
        val inputIndex = codec.dequeueInputBuffer(20_000)
        if (inputIndex < 0) {
            // Drop this picture rather than asking for a keyframe: a keyframe
            // request here would freeze the picture for a whole GOP.
            decodeDropped.incrementAndGet()
            return
        }
        val input = codec.getInputBuffer(inputIndex) ?: return
        input.clear()
        if (frame.picture.size > input.remaining()) {
            codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
            onStatus("Stream error: video frame exceeds decoder input buffer")
            return
        }
        input.put(frame.picture)
        codec.queueInputBuffer(inputIndex, 0, frame.picture.size, frame.pts, 0)
        drainVideo(codec)
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index >= 0 -> {
                    codec.releaseOutputBuffer(index, true)
                    videoOutputFrames++
                    if (!firstVideoOutputReported) {
                        firstVideoOutputReported = true
                        onStatus("Video is decoding and rendering on the Quest display")
                    }
                    if (videoOutputFrames % 30L == 0L) onStats(videoOutputFrames, decodedBytes)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    val w = runCatching { format.getInteger("width") }.getOrDefault(0)
                    val h = runCatching { format.getInteger("height") }.getOrDefault(0)
                    onStatus("Video decoder output: " + if (w > 0 && h > 0) w.toString() + "×" + h else "configured")
                }
                index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> { }
                else -> break
            }
        }
    }

    fun onAudioInit(sampleRate: Int, channels: Int, samplesPerFrame: Int,
                    streams: Int, coupledStreams: Int, mapping: ByteArray): Int {
        return try {
            releaseAudio()
            val safeChannels = channels.coerceIn(1, 2)
            val codec = MediaCodec.createDecoderByType("audio/opus")
            val opusHead = ByteBuffer.allocate(19)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".toByteArray(Charsets.US_ASCII))
                .put(1)
                .put(safeChannels.toByte())
                .putShort(312)
                .putInt(sampleRate)
                .putShort(0)
                .put(0)
                .array()
            val format = MediaFormat.createAudioFormat("audio/opus", sampleRate, safeChannels).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
                setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                    .putLong(6_500_000L).apply { flip() })
                setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                    .putLong(80_000_000L).apply { flip() })
            }
            codec.configure(format, null, null, 0)
            codec.start()
            audioCodec = codec

            val channelMask = if (safeChannels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(samplesPerFrame * safeChannels * 2)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build())
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
            track.play()
            audioTrack = track
            0
        } catch (e: Exception) {
            onStatus("Audio decoder unavailable: " + (e.message ?: e.javaClass.simpleName))
            -1
        }
    }

    fun onAudioStart() {
        try { audioTrack?.play() } catch (_: Exception) { }
    }

    fun onAudioStop() {
        try { audioTrack?.pause() } catch (_: Exception) { }
        try { audioTrack?.flush() } catch (_: Exception) { }
    }

    fun onAudioCleanup() { releaseAudio() }

    fun onAudioPacket(packet: ByteArray) {
        val codec = audioCodec ?: return
        try {
            val inputIndex = codec.dequeueInputBuffer(0)
            if (inputIndex >= 0) {
                val input = codec.getInputBuffer(inputIndex) ?: return
                input.clear()
                if (packet.size <= input.remaining()) {
                    input.put(packet)
                    codec.queueInputBuffer(inputIndex, 0, packet.size, 0, 0)
                } else {
                    codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                }
            }
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outputIndex = codec.dequeueOutputBuffer(info, 0)
                if (outputIndex < 0) break
                val output = codec.getOutputBuffer(outputIndex)
                if (output != null && info.size > 0) {
                    val pcm = ByteArray(info.size)
                    output.position(info.offset)
                    output.limit(info.offset + info.size)
                    output.get(pcm)
                    audioTrack?.write(pcm, 0, pcm.size)
                }
                codec.releaseOutputBuffer(outputIndex, false)
            }
        } catch (_: Exception) { }
    }

    fun onConnectionStageStarting(stage: Int) {
        onStatus("Moonlight connection setup: stage " + stage + "…")
    }
    fun onConnectionStageComplete(stage: Int) {
        onStatus("Moonlight connection setup stage " + stage + " complete")
    }
    fun onConnectionStageFailed(stage: Int, error: Int) {
        onStatus("Stream error: Moonlight setup failed at stage " + stage + " (code " + error + ")")
    }
    fun onConnectionStarted() {
        onStatus("Sunshine connection established; waiting for video stream…")
    }
    fun onConnectionTerminated(error: Int) {
        if (running.get()) onStatus("Stream error: Sunshine ended the stream (code " + error + ")")
    }
    fun onConnectionStatusUpdate(status: Int) {
        if (status != 0) onStatus("Moonlight reports a degraded network connection")
    }
    fun onNativeEnded(result: Int) {
        if (running.get() && result != 0) {
            onStatus("Stream error: Moonlight streaming core stopped (code " + result + ")")
        }
    }

    /**
     * Returns one diagnostics sample for the overlay. Frame rates and bitrate cover
     * the window since the last full sample; RTT and packet loss are read from the
     * native core each time.
     */
    fun sampleMetrics(): StreamMetrics {
        val now = System.nanoTime()
        var render = 0f
        var decode = 0f
        var mbps = 0f
        var windowComplete = false
        synchronized(metricsLock) {
            if (metricsWindowStartedAt == 0L) {
                metricsWindowStartedAt = now
                windowFramesReceived = framesReceived.get()
                windowFramesRendered = videoOutputFrames
                windowBytes = decodedBytes
            } else {
                val elapsedSeconds = (now - metricsWindowStartedAt) / 1_000_000_000.0
                if (elapsedSeconds >= 0.4) {
                    render = ((framesReceived.get() - windowFramesReceived) / elapsedSeconds).toFloat()
                    decode = ((videoOutputFrames - windowFramesRendered) / elapsedSeconds).toFloat()
                    mbps = ((decodedBytes - windowBytes) * 8.0 / elapsedSeconds / 1_000_000.0).toFloat()
                    metricsWindowStartedAt = now
                    windowFramesReceived = framesReceived.get()
                    windowFramesRendered = videoOutputFrames
                    windowBytes = decodedBytes
                    windowComplete = true
                }
            }
        }
        val stats = nativeStats()
        val previous = lastMetrics
        val next = StreamMetrics(
            width = decodedWidth,
            height = decodedHeight,
            fps = decodedFps,
            renderFps = if (windowComplete) render else previous.renderFps,
            decodeFps = if (windowComplete) decode else previous.decodeFps,
            bitrateMbps = if (windowComplete) mbps else previous.bitrateMbps,
            rttMs = stats?.getOrNull(0) ?: previous.rttMs,
            packetLossPercent = if (stats == null) previous.packetLossPercent else packetLossPercent(stats)
        )
        lastMetrics = next
        return next
    }

    private fun nativeStats(): IntArray? = try {
        if (running.get()) NovaStreamMoonlight.nativeGetStreamStats() else null
    } catch (_: Throwable) { null }

    /**
     * Unrecoverable video packets as a share of every video and FEC packet seen so
     * far. Moonlight counts FEC groups rather than individual lost packets, so this
     * is the closest real loss figure the protocol core exposes.
     */
    private fun packetLossPercent(stats: IntArray): Float {
        if (stats.size < 7) return 0f
        val total = stats[2].toLong() + stats[3].toLong()
        if (total <= 0L) return 0f
        val lost = stats[4].toLong() + stats[6].toLong()
        return (lost * 100.0 / total).toFloat()
    }

    private fun releaseVideo() {
        decodeRunning.set(false)
        decodeQueue.clear()
        try { decodeThread?.join(400) } catch (_: InterruptedException) { }
        decodeThread = null
        csdSubmitted = false
        codecConfig = null
        decodeDropped.set(0L)
        val codec = videoCodec
        videoCodec = null
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
    }

    private fun releaseAudio() {
        val codec = audioCodec
        audioCodec = null
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
        val track = audioTrack
        audioTrack = null
        try { track?.pause() } catch (_: Exception) { }
        try { track?.flush() } catch (_: Exception) { }
        try { track?.stop() } catch (_: Exception) { }
        try { track?.release() } catch (_: Exception) { }
    }
}
