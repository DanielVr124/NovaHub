#include <jni.h>
#include <Limelight.h>

extern "C" JNIEXPORT jstring JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeCoreInfo(JNIEnv* env, jobject) {
    const char* parameters = LiGetLaunchUrlQueryParameters();
    if (parameters == nullptr) {
        return env->NewStringUTF("Moonlight common core loaded");
    }
    return env->NewStringUTF(parameters);
}

extern "C" JNIEXPORT void JNICALL
Java_com_novahub_app_NovaStreamMoonlight_nativeStopConnection(JNIEnv*, jobject) {
    LiInterruptConnection();
    LiStopConnection();
}
