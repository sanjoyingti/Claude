#include <android/log.h>
#include <jni.h>

#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <string>
#include <vector>

#include "ggml-backend.h"
#include "whisper.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "arinwhisper", __VA_ARGS__)

static void quiet(ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) LOGE("%s", text);
}

// In the background Android allows fewer processor cores; more threads than that would only wait for each other.
static int usable_threads() {
    cpu_set_t set;
    CPU_ZERO(&set);
    int n = sched_getaffinity(0, sizeof set, &set) == 0 ? CPU_COUNT(&set) : 4;
    return std::max(1, std::min(5, n > 4 ? n - 2 : n));
}

// Number of bytes at the end of s that are the start of an unfinished UTF-8 character.
static size_t unfinished_utf8(const std::string &s) {
    for (size_t back = 1; back <= std::min<size_t>(3, s.size()); back++) {
        auto c = (unsigned char) s[s.size() - back];
        if ((c & 0xC0) == 0x80) continue;
        size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        return need > back ? back : 0;
    }
    return 0;
}

static void append_clean(std::string &out, const std::string &text) {
    for (char c : text) out += (c == '\n' || c == '\r') ? ' ' : c;
}

extern "C" JNIEXPORT void JNICALL
Java_com_arin_player_engine_WhisperLib_loadBackends(JNIEnv *env, jobject, jstring dir) {
    whisper_log_set(quiet, nullptr);
    static bool loaded = false;
    if (loaded) return;
    loaded = true;
    const char *d = env->GetStringUTFChars(dir, nullptr);
    ggml_backend_load_all_from_path(d);
    env->ReleaseStringUTFChars(dir, d);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_arin_player_engine_WhisperLib_initContext(JNIEnv *env, jobject, jstring path, jint aheads) {
    if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) == nullptr) {
        LOGE("no CPU backend");
        return 0;
    }
    whisper_context_params p = whisper_context_default_params();
    p.use_gpu = false;
    if (aheads > 0) {
        p.flash_attn = false;  // exact word times need the attention weights
        p.dtw_token_timestamps = true;
        p.dtw_aheads_preset = (whisper_alignment_heads_preset) aheads;
    }
    const char *f = env->GetStringUTFChars(path, nullptr);
    whisper_context *ctx = whisper_init_from_file_with_params(f, p);
    env->ReleaseStringUTFChars(path, f);
    return (jlong) ctx;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_arin_player_engine_WhisperLib_language(JNIEnv *env, jobject, jlong ptr, jfloatArray samples) {
    auto *ctx = (whisper_context *) ptr;
    if (!whisper_is_multilingual(ctx)) return nullptr;
    std::vector<float> pcm(std::min<jsize>(env->GetArrayLength(samples), 30 * WHISPER_SAMPLE_RATE));
    env->GetFloatArrayRegion(samples, 0, (jsize) pcm.size(), pcm.data());
    const int threads = usable_threads();
    if (whisper_pcm_to_mel(ctx, pcm.data(), (int) pcm.size(), threads) != 0) return nullptr;
    std::vector<float> probs(whisper_lang_max_id() + 1);
    const int id = whisper_lang_auto_detect(ctx, 0, threads, probs.data());
    if (id < 0) return nullptr;
    char out[64];
    snprintf(out, sizeof out, "%s\t%.3f", whisper_lang_str(id), probs[id]);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT void JNICALL
Java_com_arin_player_engine_WhisperLib_freeContext(JNIEnv *, jobject, jlong ptr) {
    whisper_free((whisper_context *) ptr);
}

// Returns null when recognition failed, so a failure is never mistaken for silence.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_arin_player_engine_WhisperLib_transcribe(JNIEnv *env, jobject, jlong ptr, jfloatArray samples,
                                                  jboolean translate, jstring lang, jint attempt) {
    auto *ctx = (whisper_context *) ptr;
    const char *l = env->GetStringUTFChars(lang, nullptr);
    std::string language = l;
    env->ReleaseStringUTFChars(lang, l);

    // The normal way is the quick one. A part that is made again is searched more widely.
    const bool careful = attempt > 0;
    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    p.beam_search.beam_size = careful ? 5 : 2;
    p.greedy.best_of = careful ? 3 : 2;
    p.n_threads = usable_threads();
    p.temperature_inc = 0.4f;
    p.translate = translate;
    p.language = language.c_str();
    p.detect_language = false;
    p.no_context = true;
    p.single_segment = false;
    p.token_timestamps = true;
    p.print_progress = p.print_realtime = p.print_timestamps = p.print_special = false;
    p.temperature = std::min(0.2f * (float) attempt, 0.6f);
    // Never skip 30 seconds only because the model thinks nobody speaks: that decision is made later, line by line.
    p.no_speech_thold = 1.01f;

    std::vector<float> pcm(env->GetArrayLength(samples));
    env->GetFloatArrayRegion(samples, 0, (jsize) pcm.size(), pcm.data());
    // nothing may hang for ever
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(180);
    p.abort_callback = [](void *d) { return std::chrono::steady_clock::now() > *(std::chrono::steady_clock::time_point *) d; };
    p.abort_callback_user_data = &deadline;
    // the picture, the sound and the buttons go first
    const int tid = gettid();
    const int nice = getpriority(PRIO_PROCESS, tid);
    setpriority(PRIO_PROCESS, tid, 8);
    int rc = whisper_full(ctx, p, pcm.data(), (int) pcm.size());
    setpriority(PRIO_PROCESS, tid, nice);
    if (rc != 0) {
        LOGE("whisper_full failed: %d", rc);
        return nullptr;
    }

    std::string out = whisper_lang_str(whisper_full_lang_id(ctx));
    out += '\n';
    char head[128];
    const whisper_token eot = whisper_token_eot(ctx);
    const int n = whisper_full_n_segments(ctx);
    for (int s = 0; s < n; s++) {
        const int nt = whisper_full_n_tokens(ctx, s);
        float sum = 0;
        int count = 0;
        for (int t = 0; t < nt; t++) {
            auto d = whisper_full_get_token_data(ctx, s, t);
            if (d.id >= eot) continue;
            sum += d.plog;
            count++;
        }
        snprintf(head, sizeof head, "S\t%lld\t%lld\t%.3f\t%.3f\t", (long long) whisper_full_get_segment_t0(ctx, s) * 10,
                 (long long) whisper_full_get_segment_t1(ctx, s) * 10, whisper_full_get_segment_no_speech_prob(ctx, s),
                 count ? sum / (float) count : 0.f);
        out += head;
        append_clean(out, whisper_full_get_segment_text(ctx, s));
        out += '\n';

        // one character can be spread over several tokens: wait until it is complete
        std::string pending;
        long long at = 0;
        for (int t = 0; t < nt; t++) {
            auto d = whisper_full_get_token_data(ctx, s, t);
            if (d.id >= eot) continue;
            if (pending.empty()) at = (d.t_dtw >= 0 ? d.t_dtw : d.t0) * 10;
            pending += whisper_full_get_token_text(ctx, s, t);
            if (unfinished_utf8(pending) > 0) continue;
            snprintf(head, sizeof head, "T\t%lld\t", at);
            out += head;
            append_clean(out, pending);
            out += '\n';
            pending.clear();
        }
    }
    jbyteArray result = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(result, 0, (jsize) out.size(), (const jbyte *) out.data());
    return result;
}
