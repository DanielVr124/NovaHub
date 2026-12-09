package com.novahub.app

/**
 * JNI bridge to Moonlight's moonlight-common-c protocol engine.
 * The callback object is a NovaStreamMoonlightClient instance.
 */
internal object NovaStreamMoonlight {
    init {
        System.loadLibrary("novastream_moonlight")
    }

    external fun nativeStartConnection(
        callback: Any,
        host: String,
        appVersion: String,
        gfeVersion: String,
        sessionUrl: String,
        codecSupport: Int,
        width: Int,
        height: Int,
        fps: Int,
        bitrateMbps: Int,
        riKey: ByteArray,
        riKeyId: Int,
        remote: Boolean
    ): Int

    external fun nativeStopConnection()
    external fun nativeSendMousePosition(x: Int, y: Int, width: Int, height: Int)
    external fun nativeSendMouseButton(button: Int, down: Boolean)
    external fun nativeSendGamepad(
        buttons: Int,
        leftTrigger: Int,
        rightTrigger: Int,
        leftX: Short,
        leftY: Short,
        rightX: Short,
        rightY: Short
    )
    external fun nativeSendVerticalScroll(amount: Int)
    external fun nativeSendHorizontalScroll(amount: Int)
    external fun nativeSendKeyboard(key: Short, action: Byte, modifiers: Byte, flags: Byte)

    /**
     * Native diagnostics counters. Returns [rtt ms, rtt variance ms, video packets,
     * FEC packets, FEC groups that could not be recovered, out-of-order packets,
     * invalid packets]. All zeros while no connection is live.
     */
    external fun nativeGetStreamStats(): IntArray
}
