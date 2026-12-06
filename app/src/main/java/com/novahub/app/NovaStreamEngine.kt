package com.novahub.app

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** NovaStream's device-side decoder capability inspector. */
object NovaStreamEngine {
    private data class CodecSpec(val label: String, val mime: String)
    private val specs = listOf(
        CodecSpec("AV1", "video/av01"),
        CodecSpec("HEVC", "video/hevc"),
        CodecSpec("H.264", "video/avc"),
        CodecSpec("VP9", "video/x-vnd.on2.vp9")
    )

    fun inspectDevice(): JSONObject {
        val result = JSONObject().put("engine", "NovaStream")
            .put("platform", "Android MediaCodec").put("apiLevel", Build.VERSION.SDK_INT)
        val infos = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }
        catch (e: Exception) {
            return result.put("ok", false).put("message", e.message ?: "Unable to inspect codecs")
        }
        val codecs = JSONArray()
        val summaries = mutableListOf<JSONObject>()
        for (spec in specs) {
            val decoders = infos.mapNotNull { info ->
                if (info.isEncoder || info.supportedTypes.none { it.equals(spec.mime, true) }) null
                else describe(info, spec.mime)
            }.sortedWith(compareByDescending<JSONObject> { it.optBoolean("hardwareAccelerated") }
                .thenByDescending { it.optBoolean("supports4k60") })
            val item = JSONObject().put("label", spec.label).put("mime", spec.mime)
                .put("available", decoders.isNotEmpty()).put("decoders", JSONArray(decoders))
            if (decoders.isNotEmpty()) item.put("preferredDecoder", decoders.first())
            codecs.put(item)
            summaries.add(item)
        }
        val best = summaries.firstOrNull { it.optJSONObject("preferredDecoder")?.optBoolean("hardwareAccelerated") == true }
            ?: summaries.firstOrNull { it.optBoolean("available") }
        return result.put("ok", true).put("codecs", codecs)
            .put("recommendedCodec", best?.optString("label") ?: "H.264")
            .put("hardwareDecoderAvailable", summaries.any {
                it.optJSONObject("preferredDecoder")?.optBoolean("hardwareAccelerated") == true
            })
            .put("message", if (best == null) "No supported video decoder was reported" else "Device decoder capabilities inspected")
    }

    private fun describe(info: MediaCodecInfo, mime: String): JSONObject? = try {
        val caps = info.getCapabilitiesForType(mime)
        val video = caps.videoCapabilities
        val hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
            else !info.name.contains("google", true)
        val maxFps = try { video.getSupportedFrameRatesFor(1920, 1080).upper.toInt() }
            catch (_: Exception) { 0 }
        JSONObject().put("name", info.name).put("hardwareAccelerated", hardware)
            .put("supports720p60", video.areSizeAndRateSupported(1280, 720, 60.0))
            .put("supports1080p60", video.areSizeAndRateSupported(1920, 1080, 60.0))
            .put("supports4k60", video.areSizeAndRateSupported(3840, 2160, 60.0))
            .put("maxInstances", caps.maxSupportedInstances).put("max1080pFps", maxFps)
    } catch (_: Exception) { null }
}
