#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>
#include <string>
#include <cmath>
#include <algorithm>

namespace {
struct Session {
    whisper_context* context = nullptr;
    std::atomic<bool> cancelled{false};
    std::mutex inference;
    ~Session() { if (context) whisper_free(context); }
};
std::mutex registryMutex;
std::unordered_map<jlong, std::shared_ptr<Session>> sessions;
jlong nextId = 1;
struct UtfChars {
    JNIEnv* env; jstring value; const char* data;
    UtfChars(JNIEnv* env, jstring value) : env(env), value(value), data(env->GetStringUTFChars(value, nullptr)) {}
    ~UtfChars() { if (data) env->ReleaseStringUTFChars(value, data); }
};
std::shared_ptr<Session> find(jlong id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    auto i = sessions.find(id);
    return i == sessions.end() ? nullptr : i->second;
}
bool abortInference(void* data) { return static_cast<Session*>(data)->cancelled.load(); }
void quietLog(ggml_log_level, const char*, void*) {}
jstring text(JNIEnv* env, const std::string& value) {
    // Decode standard UTF-8 rather than JNI's modified UTF-8 for multilingual text.
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(value.size()));
    if (!bytes) return nullptr;
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte*>(value.data()));
    if (env->ExceptionCheck()) return nullptr;
    jclass cls = env->FindClass("java/lang/String");
    if (!cls) return nullptr;
    jmethodID init = env->GetMethodID(cls, "<init>", "([BLjava/lang/String;)V");
    if (!init) return nullptr;
    jstring utf8 = env->NewStringUTF("UTF-8");
    if (!utf8) return nullptr;
    auto result = static_cast<jstring>(env->NewObject(cls, init, bytes, utf8));
    env->DeleteLocalRef(bytes); env->DeleteLocalRef(utf8); env->DeleteLocalRef(cls);
    return result;
}
}

extern "C" JNIEXPORT jlong JNICALL Java_com_plasticbuild_ripple_WhisperNative_load(JNIEnv* env, jobject, jstring path) {
    try {
    if (!path) return 0;
    UtfChars file(env, path);
    if (!file.data) return 0;
    auto session = std::make_shared<Session>();
    whisper_log_set(quietLog, nullptr);
    auto options = whisper_context_default_params();
    options.use_gpu = false;
    session->context = whisper_init_from_file_with_params(file.data, options);
    if (!session->context) return 0;
    std::lock_guard<std::mutex> lock(registryMutex);
    const jlong id = nextId++;
    sessions[id] = session;
    return id;
    } catch (...) { return 0; } // Native allocation/backend failures must not terminate the app.
}

extern "C" JNIEXPORT jstring JNICALL Java_com_plasticbuild_ripple_WhisperNative_transcribe(JNIEnv* env, jobject, jlong id, jfloatArray input, jstring language) {
    try {
    auto session = find(id);
    if (!session || !input || session->cancelled.load()) return text(env, "");
    const auto length = env->GetArrayLength(input);
    if (length < 1600 || length > 16000 * 30) return text(env, "");
    std::vector<float> audio(length);
    env->GetFloatArrayRegion(input, 0, length, audio.data());
    if (env->ExceptionCheck()) return nullptr;
    for (float& sample : audio) { if (!std::isfinite(sample)) return text(env, ""); sample = std::max(-1.0f, std::min(1.0f, sample)); }
    std::string lang;
    if (language) {
        UtfChars code(env, language);
        if (!code.data) return nullptr;
        lang = code.data;
    }
    if (!lang.empty() && lang != "auto" && whisper_lang_id(lang.c_str()) < 0) return text(env, "");
    std::lock_guard<std::mutex> lock(session->inference);
    if (session->cancelled.load()) return text(env, "");
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = 2;
    params.translate = false;
    params.no_context = true;
    params.no_timestamps = true;
    params.single_segment = true;
    params.print_progress = false; params.print_realtime = false; params.print_timestamps = false; params.print_special = false;
    params.language = lang.empty() ? "auto" : lang.c_str();
    params.suppress_blank = true; params.suppress_nst = true;
    params.abort_callback = abortInference; params.abort_callback_user_data = session.get();
    if (whisper_full(session->context, params, audio.data(), length) != 0 || session->cancelled.load()) return text(env, "");
    std::string result;
    for (int i = 0; i < whisper_full_n_segments(session->context); ++i) {
        const char* segment = whisper_full_get_segment_text(session->context, i);
        if (segment) result += segment;
        if (result.size() > 16000) break;
    }
    return text(env, result);
    } catch (...) { return env->ExceptionCheck() ? nullptr : text(env, ""); }
}

extern "C" JNIEXPORT void JNICALL Java_com_plasticbuild_ripple_WhisperNative_cancel(JNIEnv*, jobject, jlong id) {
    if (auto session = find(id)) session->cancelled.store(true);
}
extern "C" JNIEXPORT void JNICALL Java_com_plasticbuild_ripple_WhisperNative_release(JNIEnv*, jobject, jlong id) {
    std::shared_ptr<Session> session;
    { std::lock_guard<std::mutex> lock(registryMutex); auto i = sessions.find(id); if (i == sessions.end()) return; session = i->second; sessions.erase(i); }
    session->cancelled.store(true);
    // An in-flight call owns its shared_ptr; its final return safely frees the context.
}
