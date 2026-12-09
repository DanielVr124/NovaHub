#include <jni.h>
#include <android/log.h>
#include <Limelight.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdarg>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "NovaLink-Moonlight"

static JavaVM* g_vm = nullptr;
static jobject g_callback = nullptr;
static jmethodID g_videoSetup = nullptr;
static jmethodID g_videoStart = nullptr;
static jmethodID g_videoStop = nullptr;
static jmethodID g_videoCleanup = nullptr;
static jmethodID g_videoFrame = nullptr;
static jmethodID g_audioInit = nullptr;
static jmethodID g_audioStart = nullptr;
static jmethodID g_audioStop = nullptr;
static jmethodID g_audioCleanup = nullptr;
static jmethodID g_audioPacket = nullptr;
static jmethodID g_stageStarting = nullptr;
static jmethodID g_stageComplete = nullptr;
static jmethodID g_stageFailed = nullptr;
static jmethodID g_connectionStarted = nullptr;
static jmethodID g_connectionTerminated = nullptr;
static jmethodID g_connectionStatus = nullptr;
static jmethodID g_nativeEnded = nullptr;

static std::mutex g_connectionMutex;
static std::condition_variable g_connectionCondition;
static bool g_startPending = false;
static bool g_liStarted = false;
static std::atomic<bool> g_stopRequested{false};
static std::atomic<bool> g_active{false};

static std::string fromJString(JNIEnv* env, jstring value) {
    if (value == nullptr) return "";
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return "";
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

static JNIEnv* getEnv(bool* attached) {
    *attached = false;
    if (g_vm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    jint result = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (result == JNI_OK) return env;
    if (result != JNI_EDETACHED) return nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
    *attached = true;
    return env;
}

static void releaseEnv(bool attached) {
    if (attached && g_vm != nullptr) g_vm->DetachCurrentThread();
}

static int callInt5(jmethodID method, jint a, jint b, jint c, jint d, jint e) {
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env == nullptr || g_callback == nullptr || method == nullptr) {
        releaseEnv(attached);
        return -1;
    }
    jint result = env->CallIntMethod(g_callback, method, a, b, c, d, e);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        result = -1;
    }
    releaseEnv(attached);
    return result;
}

static void callVoid0(jmethodID method) {
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env != nullptr && g_callback != nullptr && method != nullptr) {
        env->CallVoidMethod(g_callback, method);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }
    releaseEnv(attached);
}

static void callVoid1(jmethodID method, jint value) {
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env != nullptr && g_callback != nullptr && method != nullptr) {
        env->CallVoidMethod(g_callback, method, value);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }
    releaseEnv(attached);
}

static void callVoid2(jmethodID method, jint a, jint b) {
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env != nullptr && g_callback != nullptr && method != nullptr) {
        env->CallVoidMethod(g_callback, method, a, b);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }
    releaseEnv(attached);
}

static int videoSetup(int format, int width, int height, int fps, void*, int flags) {
    return callInt5(g_videoSetup, format, width, height, fps, flags);
}
static void videoStart() { callVoid0(g_videoStart); }
static void videoStop() { callVoid0(g_videoStop); }
static void videoCleanup() { callVoid0(g_videoCleanup); }

static int submitDecodeUnit(PDECODE_UNIT unit) {
    if (unit == nullptr || unit->fullLength <= 0 || unit->fullLength > 16 * 1024 * 1024) return DR_NEED_IDR;
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env == nullptr || g_callback == nullptr || g_videoFrame == nullptr) {
        releaseEnv(attached);
        return DR_NEED_IDR;
    }

    std::vector<jbyte> bytes(static_cast<size_t>(unit->fullLength));
    std::vector<jint> lengths;
    std::vector<jint> types;
    size_t offset = 0;
    for (PLENTRY entry = unit->bufferList; entry != nullptr; entry = entry->next) {
        if (entry->length <= 0 || entry->data == nullptr) {
            releaseEnv(attached);
            return DR_NEED_IDR;
        }
        const size_t count = static_cast<size_t>(entry->length);
        if (count > bytes.size() - offset) {
            releaseEnv(attached);
            return DR_NEED_IDR;
        }
        std::memcpy(bytes.data() + offset, entry->data, count);
        offset += count;
        lengths.push_back(static_cast<jint>(count));
        types.push_back(static_cast<jint>(entry->bufferType));
    }
    if (offset != bytes.size() || lengths.empty()) {
        releaseEnv(attached);
        return DR_NEED_IDR;
    }

    jbyteArray frame = env->NewByteArray(static_cast<jsize>(bytes.size()));
    jintArray bufferLengths = env->NewIntArray(static_cast<jsize>(lengths.size()));
    jintArray bufferTypes = env->NewIntArray(static_cast<jsize>(types.size()));
    if (frame == nullptr || bufferLengths == nullptr || bufferTypes == nullptr) {
        if (frame != nullptr) env->DeleteLocalRef(frame);
        if (bufferLengths != nullptr) env->DeleteLocalRef(bufferLengths);
        if (bufferTypes != nullptr) env->DeleteLocalRef(bufferTypes);
        releaseEnv(attached);
        return DR_NEED_IDR;
    }
    env->SetByteArrayRegion(frame, 0, static_cast<jsize>(bytes.size()), bytes.data());
    env->SetIntArrayRegion(bufferLengths, 0, static_cast<jsize>(lengths.size()), lengths.data());
    env->SetIntArrayRegion(bufferTypes, 0, static_cast<jsize>(types.size()), types.data());
    jint result = env->CallIntMethod(g_callback, g_videoFrame, frame, bufferLengths, bufferTypes,
        unit->frameNumber, unit->frameType, static_cast<jlong>(unit->presentationTimeUs));
    env->DeleteLocalRef(frame);
    env->DeleteLocalRef(bufferLengths);
    env->DeleteLocalRef(bufferTypes);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        result = DR_NEED_IDR;
    }
    releaseEnv(attached);
    return result;
}

static int audioInit(int, const POPUS_MULTISTREAM_CONFIGURATION config, void*, int) {
    if (config == nullptr || config->channelCount < 1 || config->channelCount > AUDIO_CONFIGURATION_MAX_CHANNEL_COUNT) return -1;
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env == nullptr || g_callback == nullptr || g_audioInit == nullptr) {
        releaseEnv(attached);
        return -1;
    }
    jbyteArray mapping = env->NewByteArray(config->channelCount);
    if (mapping == nullptr) {
        releaseEnv(attached);
        return -1;
    }
    env->SetByteArrayRegion(mapping, 0, config->channelCount, reinterpret_cast<const jbyte*>(config->mapping));
    jint result = env->CallIntMethod(g_callback, g_audioInit,
        config->sampleRate, config->channelCount, config->samplesPerFrame,
        config->streams, config->coupledStreams, mapping);
    env->DeleteLocalRef(mapping);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        result = -1;
    }
    releaseEnv(attached);
    return result;
}

static void audioStart() { callVoid0(g_audioStart); }
static void audioStop() { callVoid0(g_audioStop); }
static void audioCleanup() { callVoid0(g_audioCleanup); }

static void audioPacket(char* data, int length) {
    if (data == nullptr || length <= 0 || length > 65536) return;
    bool attached;
    JNIEnv* env = getEnv(&attached);
    if (env == nullptr || g_callback == nullptr || g_audioPacket == nullptr) {
        releaseEnv(attached);
        return;
    }
    jbyteArray packet = env->NewByteArray(length);
    if (packet != nullptr) {
        env->SetByteArrayRegion(packet, 0, length, reinterpret_cast<const jbyte*>(data));
        env->CallVoidMethod(g_callback, g_audioPacket, packet);
        env->DeleteLocalRef(packet);
    }
    if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    releaseEnv(attached);
}

static void stageStarting(int stage) { callVoid1(g_stageStarting, stage); }
static void stageComplete(int stage) { callVoid1(g_stageComplete, stage); }
static void stageFailed(int stage, int error) { callVoid2(g_stageFailed, stage, error); }
static void connectionStarted() { callVoid0(g_connectionStarted); }
static void connectionTerminated(int error) { callVoid1(g_connectionTerminated, error); }
static void connectionStatus(int status) { callVoid1(g_connectionStatus, status); }
static void logMessage(const char* format, ...) {
    if (format == nullptr) return;
    va_list args;
    va_start(args, format);
    __android_log_vprint(ANDROID_LOG_INFO, LOG_TAG, format, args);
    va_end(args);
}

static void clearCallback(JNIEnv* env) {
    if (g_callback != nullptr) {
        env->DeleteGlobalRef(g_callback);
        g_callback = nullptr;
    }
    g_videoSetup = g_videoStart = g_videoStop = g_videoCleanup = g_videoFrame = nullptr;
    g_audioInit = g_audioStart = g_audioStop = g_audioCleanup = g_audioPacket = nullptr;
    g_stageStarting = g_stageComplete = g_stageFailed = nullptr;
    g_connectionStarted = g_connectionTerminated = g_connectionStatus = g_nativeEnded = nullptr;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeStartConnection(
    JNIEnv* env, jobject, jobject callback,
    jstring host, jstring appVersion, jstring gfeVersion, jstring sessionUrl,
    jint codecSupport, jint width, jint height, jint fps, jint bitrate,
    jbyteArray riKey, jint riKeyId, jboolean remote) {

    if (callback == nullptr || host == nullptr || appVersion == nullptr || sessionUrl == nullptr || riKey == nullptr) return -1;
    if (env->GetArrayLength(riKey) != 16) return -1;

    const std::string hostValue = fromJString(env, host);
    const std::string appValue = fromJString(env, appVersion);
    const std::string gfeValue = fromJString(env, gfeVersion);
    const std::string urlValue = fromJString(env, sessionUrl);
    std::array<jbyte, 16> key{};
    env->GetByteArrayRegion(riKey, 0, 16, key.data());
    if (env->ExceptionCheck()) { env->ExceptionClear(); return -1; }

    {
        std::lock_guard<std::mutex> lock(g_connectionMutex);
        if (g_startPending || g_active.load()) return -2;
        g_startPending = true;
        g_stopRequested.store(false);
        g_callback = env->NewGlobalRef(callback);
        if (g_callback == nullptr) {
            g_startPending = false;
            return -3;
        }
        jclass cls = env->GetObjectClass(callback);
        g_videoSetup = env->GetMethodID(cls, "onVideoSetup", "(IIIII)I");
        g_videoStart = env->GetMethodID(cls, "onVideoStart", "()V");
        g_videoStop = env->GetMethodID(cls, "onVideoStop", "()V");
        g_videoCleanup = env->GetMethodID(cls, "onVideoCleanup", "()V");
        g_videoFrame = env->GetMethodID(cls, "onVideoFrame", "([B[I[IIIJ)I");
        g_audioInit = env->GetMethodID(cls, "onAudioInit", "(IIIII[B)I");
        g_audioStart = env->GetMethodID(cls, "onAudioStart", "()V");
        g_audioStop = env->GetMethodID(cls, "onAudioStop", "()V");
        g_audioCleanup = env->GetMethodID(cls, "onAudioCleanup", "()V");
        g_audioPacket = env->GetMethodID(cls, "onAudioPacket", "([B)V");
        g_stageStarting = env->GetMethodID(cls, "onConnectionStageStarting", "(I)V");
        g_stageComplete = env->GetMethodID(cls, "onConnectionStageComplete", "(I)V");
        g_stageFailed = env->GetMethodID(cls, "onConnectionStageFailed", "(II)V");
        g_connectionStarted = env->GetMethodID(cls, "onConnectionStarted", "()V");
        g_connectionTerminated = env->GetMethodID(cls, "onConnectionTerminated", "(I)V");
        g_connectionStatus = env->GetMethodID(cls, "onConnectionStatusUpdate", "(I)V");
        g_nativeEnded = env->GetMethodID(cls, "onNativeEnded", "(I)V");
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck() || g_videoSetup == nullptr || g_videoFrame == nullptr ||
            g_audioInit == nullptr || g_audioPacket == nullptr || g_connectionStarted == nullptr) {
            env->ExceptionClear();
            clearCallback(env);
            g_startPending = false;
            return -4;
        }
    }

    try {
        std::thread([hostValue, appValue, gfeValue, urlValue, codecSupport, width, height, fps, bitrate, riKeyId, key, remote]() {
            int result = -1;
            {
                std::unique_lock<std::mutex> lock(g_connectionMutex);
                if (!g_stopRequested.load()) {
                    g_active.store(true);
                    SERVER_INFORMATION serverInfo;
                    LiInitializeServerInformation(&serverInfo);
                    serverInfo.address = hostValue.c_str();
                    serverInfo.serverInfoAppVersion = appValue.c_str();
                    serverInfo.serverInfoGfeVersion = gfeValue.empty() ? nullptr : gfeValue.c_str();
                    serverInfo.rtspSessionUrl = urlValue.c_str();
                    serverInfo.serverCodecModeSupport = codecSupport;

                    STREAM_CONFIGURATION streamConfig;
                    LiInitializeStreamConfiguration(&streamConfig);
                    streamConfig.width = width;
                    streamConfig.height = height;
                    streamConfig.fps = fps;
                    streamConfig.bitrate = bitrate * 1000;
                    // Mobile-data sessions need the Internet profile: a smaller
                    // packet size avoids fragmentation on the way through the
                    // router, and the host lowers its own streaming limits.
                    streamConfig.packetSize = remote != 0 ? 1024 : 1392;
                    streamConfig.streamingRemotely = remote != 0 ? STREAM_CFG_REMOTE : STREAM_CFG_AUTO;
                    streamConfig.audioConfiguration = AUDIO_CONFIGURATION_STEREO;
                    streamConfig.supportedVideoFormats = VIDEO_FORMAT_H264;
                    streamConfig.clientRefreshRateX100 = fps * 100;
                    streamConfig.encryptionFlags = ENCFLG_AUDIO;
                    std::memcpy(streamConfig.remoteInputAesKey, key.data(), 16);
                    std::memset(streamConfig.remoteInputAesIv, 0, 16);
                    streamConfig.remoteInputAesIv[0] = static_cast<char>((riKeyId >> 24) & 0xff);
                    streamConfig.remoteInputAesIv[1] = static_cast<char>((riKeyId >> 16) & 0xff);
                    streamConfig.remoteInputAesIv[2] = static_cast<char>((riKeyId >> 8) & 0xff);
                    streamConfig.remoteInputAesIv[3] = static_cast<char>(riKeyId & 0xff);

                    CONNECTION_LISTENER_CALLBACKS connectionCallbacks;
                    LiInitializeConnectionCallbacks(&connectionCallbacks);
                    connectionCallbacks.stageStarting = stageStarting;
                    connectionCallbacks.stageComplete = stageComplete;
                    connectionCallbacks.stageFailed = stageFailed;
                    connectionCallbacks.connectionStarted = connectionStarted;
                    connectionCallbacks.connectionTerminated = connectionTerminated;
                    connectionCallbacks.logMessage = logMessage;
                    connectionCallbacks.connectionStatusUpdate = connectionStatus;

                    DECODER_RENDERER_CALLBACKS videoCallbacks;
                    LiInitializeVideoCallbacks(&videoCallbacks);
                    videoCallbacks.setup = videoSetup;
                    videoCallbacks.start = videoStart;
                    videoCallbacks.stop = videoStop;
                    videoCallbacks.cleanup = videoCleanup;
                    videoCallbacks.submitDecodeUnit = submitDecodeUnit;

                    AUDIO_RENDERER_CALLBACKS audioCallbacks;
                    LiInitializeAudioCallbacks(&audioCallbacks);
                    audioCallbacks.init = audioInit;
                    audioCallbacks.start = audioStart;
                    audioCallbacks.stop = audioStop;
                    audioCallbacks.cleanup = audioCleanup;
                    audioCallbacks.decodeAndPlaySample = audioPacket;
                    audioCallbacks.capabilities = CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION;

                    result = LiStartConnection(&serverInfo, &streamConfig, &connectionCallbacks,
                        &videoCallbacks, &audioCallbacks, nullptr, 0, nullptr, 0);
                    // LiStartConnection() returns after the stream is initialized,
                    // not when the user ends streaming. Keep the callback global
                    // reference and mark the core active until nativeStopConnection().
                    g_liStarted = (result == 0);
                    g_active.store(result == 0);
                }

                // Complete failed-start cleanup before releasing the start lock.
                // This prevents a new start from replacing the callback while the
                // previous worker is still reporting its failure.
                if (result != 0) {
                    bool attached;
                    JNIEnv* callbackEnv = getEnv(&attached);
                    if (callbackEnv != nullptr) {
                        if (g_callback != nullptr && g_nativeEnded != nullptr) {
                            callbackEnv->CallVoidMethod(g_callback, g_nativeEnded, result);
                            if (callbackEnv->ExceptionCheck()) { callbackEnv->ExceptionDescribe(); callbackEnv->ExceptionClear(); }
                        }
                        if (g_callback != nullptr) clearCallback(callbackEnv);
                    }
                    releaseEnv(attached);
                }
                g_startPending = false;
                lock.unlock();
                g_connectionCondition.notify_all();
            }
        }).detach();
    } catch (...) {
        std::lock_guard<std::mutex> lock(g_connectionMutex);
        g_startPending = false;
        clearCallback(env);
        g_connectionCondition.notify_all();
        return -5;
    }

    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeStopConnection(JNIEnv* env, jobject) {
    // Match Moonlight Android: interrupt a pending start, then serialize stop
    // with start. LiStopConnection() is required after a successful start.
    g_stopRequested.store(true);
    LiInterruptConnection();
    std::unique_lock<std::mutex> lock(g_connectionMutex);
    g_connectionCondition.wait(lock, [] { return !g_startPending; });
    if (g_liStarted) {
        LiStopConnection();
        g_liStarted = false;
    }
    g_active.store(false);
    if (g_callback != nullptr) {
        clearCallback(env);
    }
    g_stopRequested.store(false);
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendMousePosition(JNIEnv*, jobject, jint x, jint y, jint width, jint height) {
    if (g_active.load()) LiSendMousePositionEvent(static_cast<short>(x), static_cast<short>(y),
        static_cast<short>(width), static_cast<short>(height));
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendMouseButton(JNIEnv*, jobject, jint button, jboolean down) {
    if (g_active.load()) LiSendMouseButtonEvent(down ? 0x07 : 0x08, static_cast<unsigned char>(button));
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendGamepad(JNIEnv*, jobject, jint buttons, jint leftTrigger,
    jint rightTrigger, jshort leftX, jshort leftY, jshort rightX, jshort rightY) {
    if (g_active.load()) LiSendMultiControllerEvent(0, 1, buttons,
        static_cast<unsigned char>(leftTrigger), static_cast<unsigned char>(rightTrigger),
        leftX, leftY, rightX, rightY);
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendVerticalScroll(JNIEnv*, jobject, jint amount) {
    if (g_active.load()) LiSendHighResScrollEvent(static_cast<short>(amount * 120));
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendHorizontalScroll(JNIEnv*, jobject, jint amount) {
    if (g_active.load()) LiSendHighResHScrollEvent(static_cast<short>(amount * 120));
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeSendKeyboard(JNIEnv*, jobject, jshort key, jbyte action, jbyte modifiers, jbyte flags) {
    if (g_active.load()) LiSendKeyboardEvent2(key, action, modifiers, flags);
}

// Read-only counters for the in-session diagnostics overlay: ENet round trip and
// the RTP video/FEC packet totals. LiGet*Stats() is only valid while a connection
// is live, so the whole read is skipped when the core is idle.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeGetStreamStats(JNIEnv* env, jobject) {
    jint values[7] = {0, 0, 0, 0, 0, 0, 0};
    if (g_active.load()) {
        uint32_t rtt = 0;
        uint32_t variance = 0;
        if (LiGetEstimatedRttInfo(&rtt, &variance)) {
            values[0] = static_cast<jint>(std::min<uint32_t>(rtt, 60000));
            values[1] = static_cast<jint>(std::min<uint32_t>(variance, 60000));
        }
        const RTP_VIDEO_STATS* stats = LiGetRTPVideoStats();
        if (stats != nullptr) {
            values[2] = static_cast<jint>(stats->packetCountVideo & 0x7fffffffU);
            values[3] = static_cast<jint>(stats->packetCountFec & 0x7fffffffU);
            values[4] = static_cast<jint>(stats->packetCountFecFailed & 0x7fffffffU);
            values[5] = static_cast<jint>(stats->packetCountOOS & 0x7fffffffU);
            values[6] = static_cast<jint>(stats->packetCountInvalid & 0x7fffffffU);
        }
    }
    jintArray result = env->NewIntArray(7);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 7, values);
    return result;
}
