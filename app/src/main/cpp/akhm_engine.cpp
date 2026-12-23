#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "AKHM"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct EngineState {
    std::mutex mtx;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    std::atomic<bool> stop_flag{false};
    int n_ctx = 4096;
    int n_threads = 4;
    float temp = 0.1f;
    int top_k = 50;
    float repeat_penalty = 1.1f;
    std::string loaded_path;
};

EngineState g_engine;

void free_locked() {
    if (g_engine.ctx) {
        llama_free(g_engine.ctx);
        g_engine.ctx = nullptr;
    }
    if (g_engine.model) {
        llama_model_free(g_engine.model);
        g_engine.model = nullptr;
    }
    g_engine.vocab = nullptr;
    g_engine.loaded_path.clear();
}

std::string jstring_to_std(JNIEnv* env, jstring js) {
    if (!js) return "";
    const char* chars = env->GetStringUTFChars(js, nullptr);
    if (!chars) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(js, chars);
    return out;
}

bool emit_token(JNIEnv* env, jobject callback, jmethodID on_token, const std::string& piece) {
    if (piece.empty()) return true;
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(piece.size()));
    if (!bytes) return false;
    env->SetByteArrayRegion(
        bytes, 0, static_cast<jsize>(piece.size()),
        reinterpret_cast<const jbyte*>(piece.data())
    );
    env->CallVoidMethod(callback, on_token, bytes);
    env->DeleteLocalRef(bytes);
    return !env->ExceptionCheck();
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmEngine_nativeLoad(
    JNIEnv* env, jobject /*thiz*/,
    jstring jmodel_path,
    jint n_ctx,
    jint n_threads,
    jfloat temp,
    jint top_k,
    jfloat repeat_penalty
) {
    std::lock_guard<std::mutex> lock(g_engine.mtx);
    free_locked();

    const std::string model_path = jstring_to_std(env, jmodel_path);
    LOGI("Loading model (no mmap): %s", model_path.c_str());

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    mparams.use_mmap = false;   // Critical: prevents Android FUSE / storage SIGSEGV
    mparams.use_mlock = false;
    mparams.n_gpu_layers = 0;

    llama_model* model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (!model) {
        LOGE("Failed to load model: %s", model_path.c_str());
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(n_ctx > 256 ? n_ctx : 4096);
    cparams.n_batch = 512;
    cparams.n_ubatch = 256;
    cparams.n_threads = n_threads > 0 ? n_threads : 4;
    cparams.n_threads_batch = cparams.n_threads;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("Failed to create llama_context");
        llama_model_free(model);
        return JNI_FALSE;
    }

    g_engine.model = model;
    g_engine.ctx = ctx;
    g_engine.vocab = llama_model_get_vocab(model);
    g_engine.n_ctx = static_cast<int>(cparams.n_ctx);
    g_engine.n_threads = cparams.n_threads;
    g_engine.temp = temp;
    g_engine.top_k = top_k;
    g_engine.repeat_penalty = repeat_penalty;
    g_engine.loaded_path = model_path;

    LOGI("Model loaded successfully. ctx=%d threads=%d", g_engine.n_ctx, g_engine.n_threads);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmEngine_nativeUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_engine.mtx);
    free_locked();
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmEngine_nativeStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.stop_flag.store(true);
}

JNIEXPORT jfloat JNICALL
Java_com_akhm_app_AkhmEngine_nativeGenerate(
    JNIEnv* env, jobject /*thiz*/,
    jstring jprompt,
    jint max_tokens,
    jobject callback
) {
    std::lock_guard<std::mutex> lock(g_engine.mtx);
    if (!g_engine.model || !g_engine.ctx || !g_engine.vocab) {
        LOGE("Generate called before model loaded");
        return -1.0f;
    }

    jclass cb_cls = env->GetObjectClass(callback);
    jmethodID on_token = env->GetMethodID(cb_cls, "onTokenUtf8", "([B)V");
    if (!on_token) {
        LOGE("Missing callback method onTokenUtf8([B)V");
        return -1.0f;
    }

    g_engine.stop_flag.store(false);

    // Clear previous KV/state so each turn evaluates the full clean prompt deterministically
    llama_memory_clear(llama_get_memory(g_engine.ctx), true);

    const std::string prompt = jstring_to_std(env, jprompt);
    const int n_prompt_est = -llama_tokenize(
        g_engine.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        nullptr, 0, true, true
    );
    if (n_prompt_est <= 0) {
        LOGE("Tokenize size estimation failed: %d", n_prompt_est);
        return -1.0f;
    }

    std::vector<llama_token> tokens(static_cast<size_t>(n_prompt_est));
    const int n_prompt = llama_tokenize(
        g_engine.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        tokens.data(), static_cast<int32_t>(tokens.size()), true, true
    );
    if (n_prompt < 0) {
        LOGE("Tokenize failed: %d", n_prompt);
        return -1.0f;
    }
    tokens.resize(static_cast<size_t>(n_prompt));

    // Keep within context window
    const int max_ctx_prompt = g_engine.n_ctx - 64;
    if (static_cast<int>(tokens.size()) > max_ctx_prompt) {
        const size_t drop = tokens.size() - static_cast<size_t>(max_ctx_prompt);
        tokens.erase(tokens.begin(), tokens.begin() + static_cast<std::ptrdiff_t>(drop));
    }

    // Prefill prompt in chunks of 512
    const int n_chunk = 512;
    for (int i = 0; i < static_cast<int>(tokens.size()); i += n_chunk) {
        if (g_engine.stop_flag.load()) return 0.0f;
        const int count = std::min(n_chunk, static_cast<int>(tokens.size()) - i);
        llama_batch batch = llama_batch_get_one(tokens.data() + i, count);
        if (llama_decode(g_engine.ctx, batch) != 0) {
            LOGE("Prefill llama_decode failed at offset %d", i);
            return -1.0f;
        }
    }

    // Build sampler matching user config: repeat_penalty, top_k, temp
    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, g_engine.repeat_penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(g_engine.top_k));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(g_engine.temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const auto t_start = std::chrono::steady_clock::now();
    int generated = 0;
    const int limit = max_tokens > 0 ? max_tokens : 512;
    const int max_total = g_engine.n_ctx - static_cast<int>(tokens.size());
    const int steps = std::min(limit, max_total);

    char piece_buf[256];
    for (int i = 0; i < steps; ++i) {
        if (g_engine.stop_flag.load()) break;

        llama_token new_tok = llama_sampler_sample(smpl, g_engine.ctx, -1);
        if (llama_vocab_is_eog(g_engine.vocab, new_tok)) break;

        const int n_bytes = llama_token_to_piece(
            g_engine.vocab, new_tok, piece_buf, sizeof(piece_buf), 0, true
        );
        if (n_bytes > 0) {
            std::string piece(piece_buf, static_cast<size_t>(n_bytes));
            if (!emit_token(env, callback, on_token, piece)) break;
        }

        generated++;
        llama_batch next_batch = llama_batch_get_one(&new_tok, 1);
        if (llama_decode(g_engine.ctx, next_batch) != 0) {
            LOGE("Decode step failed at %d", i);
            break;
        }
    }

    llama_sampler_free(smpl);
    env->DeleteLocalRef(cb_cls);

    const auto t_end = std::chrono::steady_clock::now();
    const double secs = std::chrono::duration<double>(t_end - t_start).count();
    const float tps = (secs > 0.001 && generated > 0) ? static_cast<float>(generated / secs) : 0.0f;
    LOGI("Generated %d tokens in %.2fs (%.1f tok/s)", generated, secs, tps);
    return tps;
}

}  // extern "C"
