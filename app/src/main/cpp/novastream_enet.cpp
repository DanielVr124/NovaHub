#include <jni.h>
#include <enet.h>
#include <cstdint>
#include <mutex>
#include <memory>

struct NovaEnetSession {
    ENetHost* host = nullptr;
    ENetPeer* peer = nullptr;
    std::mutex mutex;
};

extern "C" JNIEXPORT jint JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeInitialize(JNIEnv*, jobject) {
    return enet_initialize();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeConnect(JNIEnv* env, jobject, jstring hostName, jint port, jint channelCount, jint connectData) {
    const char* hostChars = env->GetStringUTFChars(hostName, nullptr);
    if (!hostChars) return 0;
    ENetAddress address{};
    address.port = static_cast<enet_uint16>(port);
    const int resolved = enet_address_set_host(&address, hostChars);
    env->ReleaseStringUTFChars(hostName, hostChars);
    if (resolved < 0) return 0;

    auto session = std::make_unique<NovaEnetSession>();
    session->host = enet_host_create(nullptr, 1, static_cast<size_t>(channelCount), 0, 0);
    if (!session->host) return 0;
    session->peer = enet_host_connect(session->host, &address, static_cast<size_t>(channelCount),
                                     static_cast<enet_uint32>(connectData));
    if (!session->peer) {
        enet_host_destroy(session->host);
        return 0;
    }

    ENetEvent event{};
    const enet_uint32 start = enet_time_get();
    while (enet_time_get() - start < 10000) {
        const int result = enet_host_service(session->host, &event, 100);
        if (result > 0 && event.type == ENET_EVENT_TYPE_CONNECT) {
            return reinterpret_cast<jlong>(session.release());
        }
        if (result > 0 && event.type == ENET_EVENT_TYPE_DISCONNECT) break;
    }
    enet_peer_reset(session->peer);
    enet_host_destroy(session->host);
    return 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeSend(JNIEnv* env, jobject, jlong handle, jbyteArray bytes, jint channel, jboolean reliable) {
    auto* session = reinterpret_cast<NovaEnetSession*>(handle);
    if (!session || !session->peer || !bytes) return JNI_FALSE;
    const jsize length = env->GetArrayLength(bytes);
    jbyte* data = env->GetByteArrayElements(bytes, nullptr);
    if (!data) return JNI_FALSE;
    ENetPacket* packet = enet_packet_create(data, static_cast<size_t>(length), reliable ? ENET_PACKET_FLAG_RELIABLE : 0);
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    if (!packet) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(session->mutex);
    const int result = enet_peer_send(session->peer, static_cast<enet_uint8>(channel), packet);
    if (result < 0) enet_packet_destroy(packet);
    enet_host_flush(session->host);
    return result == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeService(JNIEnv*, jobject, jlong handle, jint timeoutMs) {
    auto* session = reinterpret_cast<NovaEnetSession*>(handle);
    if (!session || !session->host) return;
    ENetEvent event{};
    std::lock_guard<std::mutex> lock(session->mutex);
    const int result = enet_host_service(session->host, &event, static_cast<enet_uint32>(timeoutMs));
    if (result > 0 && event.type == ENET_EVENT_TYPE_RECEIVE && event.packet) {
        enet_packet_destroy(event.packet);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeClose(JNIEnv*, jobject, jlong handle) {
    auto* session = reinterpret_cast<NovaEnetSession*>(handle);
    if (!session) return;
    if (session->peer) enet_peer_disconnect(session->peer, 0);
    if (session->host) {
        ENetEvent event{};
        for (int i = 0; i < 3; ++i) enet_host_service(session->host, &event, 50);
        enet_host_destroy(session->host);
    }
    delete session;
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamEnet_nativeDeinitialize(JNIEnv*, jobject) {
    enet_deinitialize();
}
