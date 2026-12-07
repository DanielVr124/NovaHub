package com.novahub.app

/**
 * JNI boundary for Moonlight's GPL-3.0 moonlight-common-c streaming engine.
 *
 * The native target is built independently from the legacy ENet experiment so
 * the migration can be validated without disturbing the existing connection
 * path. Streaming entry points will be added here as the Surface/MediaCodec
 * callbacks are connected.
 */
internal object NovaStreamMoonlight {
    init {
        System.loadLibrary("novastream_moonlight")
    }

    external fun nativeCoreInfo(): String
    external fun nativeStopConnection()

    fun coreInfo(): String = nativeCoreInfo()
    fun stopConnection() = nativeStopConnection()
}
