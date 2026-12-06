package com.novahub.app

/** Thin JNI binding to the MIT-licensed ENet reliable-UDP transport. */
object NovaStreamEnet {
    init {
        System.loadLibrary("novastream_enet")
        check(nativeInitialize() == 0) { "ENet initialization failed" }
    }
    external fun nativeInitialize(): Int
    external fun nativeConnect(host: String, port: Int, channelCount: Int, connectData: Int): Long
    external fun nativeSend(handle: Long, bytes: ByteArray, channel: Int, reliable: Boolean): Boolean
    external fun nativeService(handle: Long, timeoutMs: Int)
    external fun nativeClose(handle: Long)
    external fun nativeDeinitialize()
}
