#include <jni.h>
#include <algorithm>
#include <string>
#include <vector>
#include "whisper.h"

extern "C"
JNIEXPORT jlong JNICALL
Java_com_jarvis_assistant_voice_asr_WhisperCppNative_nativeInit(
    JNIEnv *env, jobject, jstring model_path) {
    if (model_path == nullptr) return 0;
    const char *path = env->GetStringUTFChars(model_path, nullptr);
    if (path == nullptr) return 0;

    whisper_context_params context_params = whisper_context_default_params();
    context_params.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(path, context_params);
    env->ReleaseStringUTFChars(model_path, path);
    return reinterpret_cast<jlong>(ctx);
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_voice_asr_WhisperCppNative_nativeTranscribe(
    JNIEnv *env, jobject, jlong handle, jfloatArray audio) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr || audio == nullptr) {
        return env->NewStringUTF("Whisper n'est pas initialisé.");
    }

    const jsize count = env->GetArrayLength(audio);
    if (count <= 0 || count > 16000 * 45) {
        return env->NewStringUTF("Durée audio invalide pour Whisper (maximum 45 secondes).");
    }

    std::vector<float> samples(static_cast<size_t>(count));
    env->GetFloatArrayRegion(audio, 0, count, samples.data());

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = 2;
    params.language = "fr";
    params.translate = false;
    params.no_context = true;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.single_segment = false;

    const int result = whisper_full(ctx, params, samples.data(), count);
    if (result != 0) {
        return env->NewStringUTF("Whisper n'a pas réussi à transcrire cette phrase.");
    }

    std::string transcript;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *part = whisper_full_get_segment_text(ctx, i);
        if (part != nullptr) transcript += part;
    }
    return env->NewStringUTF(transcript.c_str());
}

extern "C"
JNIEXPORT void JNICALL
Java_com_jarvis_assistant_voice_asr_WhisperCppNative_nativeFree(
    JNIEnv *, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx != nullptr) whisper_free(ctx);
}
