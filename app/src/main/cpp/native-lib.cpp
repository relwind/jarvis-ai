#include <jni.h>
#include <mutex>
#include "llama.h"

namespace {
std::once_flag backend_once;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_LocalLlamaNative_nativeVersion(JNIEnv *env, jobject /* thiz */) {
    std::call_once(backend_once, []() {
        llama_backend_init();
    });

    const char *version = llama_version();
    return env->NewStringUTF(version != nullptr ? version : "version inconnue");
}
