#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <cstring>
#include <cstdio>
#include <malloc.h>
#include <sys/stat.h>
#include "llama.h"

#define TAG "VoxAgentJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

struct LlamaEngineState {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    std::mutex mtx;
};

static LlamaEngineState g_state;
static std::atomic<bool> g_backend_ready{false};

static void purge_native_heap() {
#if defined(__ANDROID__)
    mallopt(M_PURGE, 0);
#endif
}

static void ensure_backend_initialized() {
    bool expected = false;
    if (g_backend_ready.compare_exchange_strong(expected, true)) {
        llama_backend_init();
        LOGI("llama_backend_init completed");
    }
}

static void free_engine_locked() {
    if (g_state.ctx) {
        llama_free(g_state.ctx);
        g_state.ctx = nullptr;
    }
    if (g_state.model) {
        llama_model_free(g_state.model);
        g_state.model = nullptr;
    }
    purge_native_heap();
}

static void batch_set_tokens(
        llama_batch_ext* batch,
        const llama_token* tokens,
        int32_t n_tokens,
        llama_pos pos_0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    if (n_tokens > 0) {
        llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
    }
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeInitBackend(JNIEnv*, jobject) {
    ensure_backend_initialized();
}

JNIEXPORT jboolean JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeLoadModelPath(
        JNIEnv* env, jobject, jstring jModelPath, jint nCtx, jint nThreads) {
    std::lock_guard<std::mutex> lock(g_state.mtx);
    ensure_backend_initialized();
    free_engine_locked();

    if (!jModelPath) return JNI_FALSE;
    const char* rawPath = env->GetStringUTFChars(jModelPath, nullptr);
    std::string path(rawPath ? rawPath : "");
    if (rawPath) env->ReleaseStringUTFChars(jModelPath, rawPath);

    struct stat st {};
    if (stat(path.c_str(), &st) != 0 || st.st_size <= 0) {
        LOGE("Cannot access GGUF file: %s", path.c_str());
        return JNI_FALSE;
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;

    g_model_load:
    g_state.model = llama_model_load_from_file(path.c_str(), mparams);
    if (!g_state.model) {
        LOGE("llama_model_load_from_file failed for: %s", path.c_str());
        return JNI_FALSE;
    }

    int safeThreads = std::clamp(static_cast<int>(nThreads), 1, 4);
    int safeCtx = std::max(512, static_cast<int>(nCtx));

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(safeCtx);
    cparams.n_batch = 256;
    cparams.n_ubatch = 256;
    cparams.n_threads = safeThreads;
    cparams.n_threads_batch = safeThreads;

    g_state.ctx = llama_init_from_model(g_state.model, cparams);
    if (!g_state.ctx) {
        LOGE("Failed to create llama_context");
        llama_model_free(g_state.model);
        g_state.model = nullptr;
        purge_native_heap();
        return JNI_FALSE;
    }

    LOGI("Loaded GGUF successfully (n_ctx=%d, threads=%d)", safeCtx, safeThreads);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeUnloadModel(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_state.mtx);
    free_engine_locked();
    LOGI("Unloaded GGUF model and purged heap");
}

JNIEXPORT void JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeResetKvCache(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_state.mtx);
    if (g_state.ctx) {
        llama_memory_clear(llama_get_memory(g_state.ctx), true);
    }
}

JNIEXPORT jstring JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeApplyChatTemplate(
        JNIEnv* env, jobject, jobjectArray roles, jobjectArray contents) {
    std::lock_guard<std::mutex> lock(g_state.mtx);
    if (!g_state.model) return env->NewStringUTF("");

    jsize count = env->GetArrayLength(roles);
    std::vector<std::string> role_strs(count);
    std::vector<std::string> content_strs(count);
    std::vector<llama_chat_message> msgs(count);

    for (jsize i = 0; i < count; ++i) {
        auto jrole = (jstring) env->GetObjectArrayElement(roles, i);
        auto jcont = (jstring) env->GetObjectArrayElement(contents, i);
        const char* r = env->GetStringUTFChars(jrole, nullptr);
        const char* c = env->GetStringUTFChars(jcont, nullptr);
        role_strs[i] = r;
        content_strs[i] = c;
        msgs[i] = {role_strs[i].c_str(), content_strs[i].c_str()};
        env->ReleaseStringUTFChars(jrole, r);
        env->ReleaseStringUTFChars(jcont, c);
    }

    const char* tmpl = llama_model_chat_template(g_state.model, nullptr);
    int32_t needed = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, nullptr, 0);
    if (needed <= 0) {
        std::string fallback;
        for (const auto& m : msgs) {
            fallback += "<|im_start|>" + std::string(m.role) + "\n" + m.content + "<|im_end|>\n";
        }
        fallback += "<|im_start|>assistant\n";
        return env->NewStringUTF(fallback.c_str());
    }

    std::vector<char> buf(needed + 1, 0);
    llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), buf.size());
    return env->NewStringUTF(buf.data());
}

JNIEXPORT jstring JNICALL
Java_com_voxagent_ai_llm_LlamaEngine_nativeGenerate(
        JNIEnv* env, jobject, jstring jPrompt, jstring jGrammar,
        jfloat temp, jfloat topP, jint maxTokens) {
    std::lock_guard<std::mutex> lock(g_state.mtx);
    if (!g_state.model || !g_state.ctx) {
        return env->NewStringUTF("{\"action\":\"NONE\",\"spoken_reply\":\"No model loaded.\"}");
    }

    const char* prompt_c = env->GetStringUTFChars(jPrompt, nullptr);
    const char* grammar_c = jGrammar ? env->GetStringUTFChars(jGrammar, nullptr) : nullptr;
    std::string prompt(prompt_c);
    std::string grammar(grammar_c ? grammar_c : "");
    env->ReleaseStringUTFChars(jPrompt, prompt_c);
    if (grammar_c) env->ReleaseStringUTFChars(jGrammar, grammar_c);

    const llama_vocab* vocab = llama_model_get_vocab(g_state.model);
    int n_prompt_tokens = -llama_tokenize(vocab, prompt.c_str(), prompt.size(), nullptr, 0, true, true);
    if (n_prompt_tokens <= 0) return env->NewStringUTF("");

    std::vector<llama_token> tokens(n_prompt_tokens);
    llama_tokenize(vocab, prompt.c_str(), prompt.size(), tokens.data(), tokens.size(), true, true);

    llama_memory_clear(llama_get_memory(g_state.ctx), true);
    uint32_t n_ctx = llama_n_ctx(g_state.ctx);
    if ((uint32_t)tokens.size() >= n_ctx - 16) {
        tokens.erase(tokens.begin(), tokens.begin() + (tokens.size() - (n_ctx - 64)));
    }

    llama_batch_ext* batch = llama_batch_ext_init(g_state.ctx);
    if (!batch) return env->NewStringUTF("");

    llama_pos cur_pos = 0;
    const int32_t n_batch = static_cast<int32_t>(llama_n_batch(g_state.ctx));
    for (size_t offset = 0; offset < tokens.size(); offset += n_batch) {
        const int32_t chunk = static_cast<int32_t>(std::min<size_t>(n_batch, tokens.size() - offset));
        batch_set_tokens(batch, tokens.data() + offset, chunk, cur_pos);
        cur_pos += chunk;
        if (llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            llama_batch_ext_free(batch);
            return env->NewStringUTF("");
        }
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (!grammar.empty()) {
        llama_sampler* g_smpl = llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
        if (g_smpl) llama_sampler_chain_add(smpl, g_smpl);
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string output;
    int generated = 0;

    while (generated < maxTokens && cur_pos < static_cast<llama_pos>(n_ctx)) {
        llama_token new_token = llama_sampler_sample(smpl, g_state.ctx, -1);
        if (llama_vocab_is_eog(vocab, new_token)) break;

        char piece[256];
        int n = llama_token_to_piece(vocab, new_token, piece, sizeof(piece), 0, true);
        if (n > 0) output.append(piece, n);

        batch_set_tokens(batch, &new_token, 1, cur_pos);
        cur_pos += 1;

        if (llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) break;
        generated++;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);
    return env->NewStringUTF(output.c_str());
}

} // extern "C"

