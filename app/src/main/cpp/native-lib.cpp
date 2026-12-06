#include <jni.h>
#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

namespace {
std::once_flag backend_once;
std::mutex model_mutex;
llama_model * loaded_model = nullptr;
// Lu sans verrou : l'écran peut vérifier l'état du modèle pendant une génération
// (qui garde model_mutex plusieurs secondes) sans se figer.
std::atomic<bool> model_ready{false};

std::string from_jstring(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

// NewStringUTF exige de l'UTF-8 « modifié » : un emoji (4 octets) ou un caractère
// accentué coupé par la limite de tokens peut faire planter l'application.
// On passe donc par new String(bytes, "UTF-8"), qui accepte tout et remplace
// les octets invalides au lieu de planter.
jstring to_jstring_utf8(JNIEnv *env, const std::string &value) {
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(value.size()));
    if (bytes == nullptr) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(value.size()),
                            reinterpret_cast<const jbyte *>(value.data()));
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID constructor = string_class != nullptr
        ? env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V") : nullptr;
    if (constructor == nullptr) {
        env->ExceptionClear();
        env->DeleteLocalRef(bytes);
        if (string_class != nullptr) env->DeleteLocalRef(string_class);
        return env->NewStringUTF("");
    }
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(string_class, constructor, bytes, charset));
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(string_class);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    return result;
}
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_LocalLlamaNative_nativeVersion(JNIEnv *env, jobject /* thiz */) {
    std::call_once(backend_once, []() { llama_backend_init(); });
    const char *version = llama_version();
    return env->NewStringUTF(version != nullptr ? version : "version inconnue");
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_LocalLlamaNative_nativeLoadModel(JNIEnv *env, jobject /* thiz */, jstring path_value) {
    const std::string path = from_jstring(env, path_value);
    if (path.empty()) return env->NewStringUTF("Chemin du modèle vide.");

    std::call_once(backend_once, []() { llama_backend_init(); });
    std::lock_guard<std::mutex> lock(model_mutex);

    model_ready.store(false);
    if (loaded_model != nullptr) {
        llama_model_free(loaded_model);
        loaded_model = nullptr;
    }

    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0; // CPU uniquement : compatibilité avec le Kirin 710.
    loaded_model = llama_model_load_from_file(path.c_str(), params);
    if (loaded_model == nullptr) {
        return env->NewStringUTF("Impossible de charger ce fichier GGUF. Vérifie qu'il s'agit d'un modèle compatible et complet.");
    }
    model_ready.store(true);
    return nullptr; // null = succès
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_LocalLlamaNative_nativeGenerate(JNIEnv *env, jobject /* thiz */, jstring prompt_value, jint max_tokens) {
    const std::string prompt = from_jstring(env, prompt_value);
    if (prompt.empty()) return env->NewStringUTF("Écris d'abord une demande.");
    std::lock_guard<std::mutex> lock(model_mutex);
    if (loaded_model == nullptr) return env->NewStringUTF("Aucun modèle local n'est chargé.");

    llama_context_params context_params = llama_context_default_params();
    // Profil prudent pour les téléphones Android à mémoire limitée.
    // Le contexte plus court réduit le pic RAM pendant chaque tour.
    context_params.n_ctx = 1024;
    // n_batch doit pouvoir accepter le prompt complet (jusqu'à 800 tokens).
    // n_ubatch conserve un prétraitement par petits lots pour limiter la RAM.
    context_params.n_batch = 1024;
    context_params.n_ubatch = 128;
    context_params.n_threads = 2;
    context_params.n_threads_batch = 2;

    llama_context * ctx = llama_init_from_model(loaded_model, context_params);
    if (ctx == nullptr) return env->NewStringUTF("Mémoire insuffisante pour démarrer le cerveau local.");

    std::string answer;
    llama_sampler * sampler = nullptr;
    try {
        const llama_vocab * vocab = llama_model_get_vocab(loaded_model);
        std::string formatted_prompt;
        const char * chat_template = llama_model_chat_template(loaded_model, nullptr);
        if (chat_template != nullptr) {
            const llama_chat_message messages[] = {
                {"system", "Tu es JARVIS, un assistant personnel utile. Réponds en français simple, clairement et avec des étapes. Pour les exercices, explique le raisonnement et n'invente jamais les données manquantes."},
                {"user", prompt.c_str()}
            };
            std::vector<char> chat_buffer(8192, '\0');
            int32_t formatted_size = llama_chat_apply_template(
                chat_template, messages, 2, true, chat_buffer.data(), static_cast<int32_t>(chat_buffer.size())
            );
            if (formatted_size < 0) {
                llama_free(ctx);
                return env->NewStringUTF("Le format de conversation de ce modèle n'est pas pris en charge.");
            }
            if (formatted_size >= static_cast<int32_t>(chat_buffer.size())) {
                chat_buffer.resize(static_cast<size_t>(formatted_size) + 1);
                formatted_size = llama_chat_apply_template(
                    chat_template, messages, 2, true, chat_buffer.data(), static_cast<int32_t>(chat_buffer.size())
                );
            }
            if (formatted_size <= 0 || formatted_size >= static_cast<int32_t>(chat_buffer.size())) {
                llama_free(ctx);
                return env->NewStringUTF("Impossible de préparer le format de conversation du modèle.");
            }
            formatted_prompt.assign(chat_buffer.data(), static_cast<size_t>(formatted_size));
        } else {
            formatted_prompt = "System: Tu es JARVIS, assistant personnel. Réponds en français simple.\nUser: " + prompt + "\nAssistant:";
        }

        std::vector<llama_token> tokens(8192);
        const int32_t token_count = llama_tokenize(
            vocab, formatted_prompt.c_str(), static_cast<int32_t>(formatted_prompt.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()), true, true
        );
        // Keep room for the generated answer inside the 1024-token context.
        if (token_count <= 0 || token_count > 800) {
            llama_free(ctx);
            return env->NewStringUTF("La conversation est trop longue pour le contexte local de 1024 tokens. Raccourcis la demande ou démarre une nouvelle discussion.");
        }

        llama_batch batch = llama_batch_get_one(tokens.data(), token_count);
        if (llama_decode(ctx, batch) != 0) {
            llama_free(ctx);
            return env->NewStringUTF("Le modèle n'a pas pu traiter la demande.");
        }

        sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

        const llama_token eos = llama_vocab_eos(vocab);
        const llama_token eot = llama_vocab_eot(vocab);
        const int limit = std::max(1, std::min(static_cast<int>(max_tokens), 160));
        for (int i = 0; i < limit; ++i) {
            const llama_token token = llama_sampler_sample(sampler, ctx, -1);
            llama_sampler_accept(sampler, token);
            if (token == eos || token == eot) break;

            char piece[512];
            const int32_t piece_size = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
            if (piece_size > 0) answer.append(piece, static_cast<size_t>(piece_size));

            llama_token next = token;
            llama_batch next_batch = llama_batch_get_one(&next, 1);
            if (llama_decode(ctx, next_batch) != 0) break;
        }
    } catch (...) {
        if (sampler != nullptr) llama_sampler_free(sampler);
        llama_free(ctx);
        return env->NewStringUTF("Une erreur est survenue pendant la génération locale.");
    }

    if (sampler != nullptr) llama_sampler_free(sampler);
    llama_free(ctx);
    if (answer.empty()) answer = "Le modèle local n'a généré aucune réponse. Essaie une demande plus courte.";
    return to_jstring_utf8(env, answer);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_jarvis_assistant_LocalLlamaNative_nativeIsModelLoaded(JNIEnv *, jobject /* thiz */) {
    return model_ready.load() ? JNI_TRUE : JNI_FALSE;
}
