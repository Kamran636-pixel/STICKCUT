#include <jni.h>
#include <atomic>
#include <string>
#include "whisper.h"

// Step 90: proves that the whisper.cpp library is inside the app and loads.
// Step 92: offline speech recognition (model + audio samples -> words with times).

static std::atomic<bool> g_cancel(false);
static std::atomic<int> g_progress(0);

static bool abort_callback_fn(void * /*user_data*/) {
    return g_cancel.load();
}

static void progress_callback_fn(struct whisper_context * /*ctx*/,
                                 struct whisper_state * /*state*/,
                                 int progress,
                                 void * /*user_data*/) {
    g_progress.store(progress);
}

static jbyteArray makeBytes(JNIEnv *env, const std::string &s) {
    jbyteArray array = env->NewByteArray(static_cast<jsize>(s.size()));
    if (array != nullptr && !s.empty()) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(s.size()),
                                reinterpret_cast<const jbyte *>(s.data()));
    }
    return array;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_kamran_stickcut_WhisperNative_systemInfo(JNIEnv *env, jobject /* this */) {
    const char *info = whisper_print_system_info();
    return env->NewStringUTF(info != nullptr ? info : "(no info)");
}

extern "C" JNIEXPORT void JNICALL
Java_com_kamran_stickcut_WhisperEngine_nativeCancel(JNIEnv * /*env*/, jobject /* this */) {
    g_cancel.store(true);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_kamran_stickcut_WhisperEngine_nativeProgress(JNIEnv * /*env*/, jobject /* this */) {
    return static_cast<jint>(g_progress.load());
}

// Returns UTF-8 bytes. Each line: start_centiseconds TAB end_centiseconds TAB text.
// On a problem the bytes start with "ERROR:".
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_kamran_stickcut_WhisperEngine_nativeTranscribe(JNIEnv *env,
                                                        jobject /* this */,
                                                        jstring jModel,
                                                        jfloatArray jSamples,
                                                        jstring jLang,
                                                        jint threads) {
    g_cancel.store(false);
    g_progress.store(0);

    std::string modelPath;
    if (jModel != nullptr) {
        const char *chars = env->GetStringUTFChars(jModel, nullptr);
        if (chars != nullptr) {
            modelPath = chars;
            env->ReleaseStringUTFChars(jModel, chars);
        }
    }
    std::string lang;
    if (jLang != nullptr) {
        const char *chars = env->GetStringUTFChars(jLang, nullptr);
        if (chars != nullptr) {
            lang = chars;
            env->ReleaseStringUTFChars(jLang, chars);
        }
    }
    if (lang.empty()) lang = "auto";

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(modelPath.c_str(), cparams);
    if (ctx == nullptr) {
        return makeBytes(env,
                         "ERROR:The model file could not be loaded (the file may be damaged, or there is not enough memory).");
    }

    jsize count = env->GetArrayLength(jSamples);
    jfloat *samples = env->GetFloatArrayElements(jSamples, nullptr);
    if (samples == nullptr) {
        whisper_free(ctx);
        return makeBytes(env, "ERROR:Not enough memory for the audio.");
    }

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = static_cast<int>(threads);
    params.language = lang.c_str();
    params.translate = false;
    params.detect_language = false;
    params.print_special = false;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    // One word per segment, with word times (this is marked "experimental" by whisper.cpp).
    params.token_timestamps = true;
    params.max_len = 1;
    params.split_on_word = true;
    params.progress_callback = progress_callback_fn;
    params.progress_callback_user_data = nullptr;
    params.abort_callback = abort_callback_fn;
    params.abort_callback_user_data = nullptr;

    int rc = whisper_full(ctx, params, samples, static_cast<int>(count));
    env->ReleaseFloatArrayElements(jSamples, samples, JNI_ABORT);

    if (g_cancel.load()) {
        whisper_free(ctx);
        return makeBytes(env, "ERROR:Cancelled.");
    }
    if (rc != 0) {
        whisper_free(ctx);
        return makeBytes(env, "ERROR:The recognition failed (code " + std::to_string(rc) + ").");
    }

    std::string out;
    int n = whisper_full_n_segments(ctx);
    for (int i = 0; i < n; i++) {
        long long t0 = static_cast<long long>(whisper_full_get_segment_t0(ctx, i));
        long long t1 = static_cast<long long>(whisper_full_get_segment_t1(ctx, i));
        const char *text = whisper_full_get_segment_text(ctx, i);
        std::string body = text != nullptr ? text : "";
        for (char &c : body) {
            if (c == '\t' || c == '\n' || c == '\r') c = ' ';
        }
        out += std::to_string(t0);
        out += '\t';
        out += std::to_string(t1);
        out += '\t';
        out += body;
        out += '\n';
    }
    whisper_free(ctx);
    return makeBytes(env, out);
}
