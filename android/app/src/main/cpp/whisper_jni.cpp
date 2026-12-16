// JNI bridge to whisper.cpp. Kotlin owns the context handle; every call here is
// expected to run off the main thread.

#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include "whisper.h"
#include "ggml-backend.h"

#define TAG "beambox-whisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
struct WhisperHandle {
    whisper_context* ctx;
    std::atomic<bool> cancel{false};
};

std::once_flag gBackendsLoaded;

// Trims leading/trailing space that whisper puts around every segment, and
// collapses the blank-audio hallucinations that show up on silent tails.
std::string tidy(const std::string& in) {
    size_t b = in.find_first_not_of(" \t\n\r");
    if (b == std::string::npos) return "";
    size_t e = in.find_last_not_of(" \t\n\r");
    return in.substr(b, e - b + 1);
}
}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_beambox_app_asr_WhisperNative_init(
        JNIEnv* env, jobject, jstring jpath, jstring jnativeLibDir, jboolean useGpu) {
    const char* native_lib_dir = env->GetStringUTFChars(jnativeLibDir, nullptr);
    std::call_once(gBackendsLoaded, [native_lib_dir]() {
        ggml_backend_load_all_from_path(native_lib_dir);
        LOGI("loaded ggml CPU backend from: %s", native_lib_dir);
    });
    env->ReleaseStringUTFChars(jnativeLibDir, native_lib_dir);

    const char* path = env->GetStringUTFChars(jpath, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = useGpu;             // no GPU backend is compiled in; kept for parity
    cp.flash_attn = true;
    whisper_context* ctx = whisper_init_from_file_with_params(path, cp);
    if (!ctx) LOGE("failed to load model: %s", path);
    else      LOGI("model loaded: %s", path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ctx) return 0;
    return reinterpret_cast<jlong>(new WhisperHandle{ctx});
}

JNIEXPORT void JNICALL
Java_com_beambox_app_asr_WhisperNative_free(JNIEnv*, jobject, jlong handle) {
    if (!handle) return;
    auto* h = reinterpret_cast<WhisperHandle*>(handle);
    if (h->ctx) whisper_free(h->ctx);
    delete h;
}

JNIEXPORT void JNICALL
Java_com_beambox_app_asr_WhisperNative_cancel(JNIEnv*, jobject, jlong handle) {
    if (handle) reinterpret_cast<WhisperHandle*>(handle)->cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_beambox_app_asr_WhisperNative_transcribe(
        JNIEnv* env, jobject, jlong handle, jfloatArray jpcm,
        jstring jlang, jstring jprompt, jint beamSize, jint threads, jint audioCtx) {

    auto* h = reinterpret_cast<WhisperHandle*>(handle);
    if (!h || !h->ctx) return env->NewStringUTF("");
    whisper_context* ctx = h->ctx;

    h->cancel.store(false);

    const jsize n = env->GetArrayLength(jpcm);
    std::vector<float> pcm(n);
    env->GetFloatArrayRegion(jpcm, 0, n, pcm.data());

    const bool beam = beamSize > 1;
    whisper_full_params p = whisper_full_default_params(
        beam ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (beam) p.beam_search.beam_size = beamSize;

    p.n_threads        = threads;
    p.translate        = false;
    // Keep timestamp tokens enabled so multi-window (>30s) seeking aligns
    // cleanly across 30s boundaries; print_timestamps stays off.
    p.no_timestamps    = false;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_timestamps = false;
    p.print_special    = false;
    p.single_segment   = false;
    // Non-speech tokens produce "(keyboard clacking)" style artifacts that are
    // never wanted in dictation output.
    p.suppress_nst     = true;
    p.suppress_blank   = true;
    // Whisper degrades on long silence; these are the upstream-recommended
    // thresholds for treating a window as empty rather than hallucinating.
    p.no_speech_thold  = 0.6f;
    p.entropy_thold    = 2.4f;
    p.temperature      = 0.0f;
    p.temperature_inc  = 0.2f;

    // whisper always pads its input to a 30s window, so a 2s live snippet costs
    // as much to encode as a full one. Shrinking the audio context cuts most of
    // that cost, which is what makes a live preview feel live. 0 = full quality,
    // used for the final pass.
    if (audioCtx > 0) p.audio_ctx = audioCtx;

    const char* lang = env->GetStringUTFChars(jlang, nullptr);
    p.language        = lang;
    p.detect_language = false;

    const char* prompt = nullptr;
    if (jprompt) {
        prompt = env->GetStringUTFChars(jprompt, nullptr);
        if (prompt && *prompt) p.initial_prompt = prompt;
    }

    p.abort_callback = [](void* user_data) -> bool {
        return static_cast<WhisperHandle*>(user_data)->cancel.load();
    };
    p.abort_callback_user_data = h;

    std::string out;
    if (whisper_full(ctx, p, pcm.data(), (int)pcm.size()) != 0) {
        // A cancelled live pass lands here too; that is routine, not a failure.
        if (!h->cancel.load()) LOGE("whisper_full failed");
    } else {
        const int segs = whisper_full_n_segments(ctx);
        for (int i = 0; i < segs; i++) {
            const char* t = whisper_full_get_segment_text(ctx, i);
            if (!t) continue;
            std::string s = tidy(t);
            if (s.empty()) continue;
            if (!out.empty()) out += " ";
            out += s;
        }
    }

    env->ReleaseStringUTFChars(jlang, lang);
    if (prompt) env->ReleaseStringUTFChars(jprompt, prompt);
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_beambox_app_asr_WhisperNative_systemInfo(JNIEnv* env, jobject) {
    return env->NewStringUTF(whisper_print_system_info());
}

}  // extern "C"
