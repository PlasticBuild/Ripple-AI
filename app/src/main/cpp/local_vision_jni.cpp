// CTS local image/text inference. llama.cpp and libmtmd are MIT licensed.
// No sockets, subprocesses, model downloading, or external service are used here.
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "local_text_input.h"
#include "local_chat_template.h"

namespace {
constexpr int kContext = 4096;
constexpr int kMaxAnswerTokens = 1024;
constexpr int kImageEdge = 768;
constexpr int kImages = 4;
constexpr size_t kTextBytes = 64 * 1024;
std::mutex engine_mutex;
std::atomic<int64_t> cancelled_through{0};

bool cancelled(int64_t request) { return request <= cancelled_through.load(std::memory_order_relaxed); }
void check_cancelled(int64_t request) {
    if (cancelled(request)) throw std::runtime_error("Local AI request cancelled.");
}
void mute_log(ggml_log_level, const char *, void *) {
    // Upstream model logs contain paths and token data. Do not expose private chat in logcat.
}
bool abort_decode(void * data) { return cancelled(*static_cast<int64_t *>(data)); }
bool continue_loading(float, void * data) { return !abort_decode(data); }
bool observe_vision(ggml_tensor *, bool ask, void * data) {
    // Request a completion callback, then stop the next compute segment on cancellation.
    return ask || !abort_decode(data);
}

struct Engine {
    std::string model_path, projector_path;
    llama_model * model = nullptr;
    llama_context * context = nullptr;
    mtmd_context * vision = nullptr;
    int threads = 1;
    CtsChatFormat chat_format = CtsChatFormat::Qwen35;
    int64_t request = 0;
    ~Engine() {
        if (vision) mtmd_free(vision);
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};
std::unique_ptr<Engine> engine;

std::string bytes(JNIEnv * env, jbyteArray value, size_t limit) {
    if (!value) throw std::runtime_error("Missing local AI input.");
    const auto n = env->GetArrayLength(value);
    if (n < 0 || static_cast<size_t>(n) > limit) throw std::runtime_error("Local AI input is too large.");
    std::string result(static_cast<size_t>(n), '\0');
    if (n) env->GetByteArrayRegion(value, 0, n, reinterpret_cast<jbyte *>(result.data()));
    if (env->ExceptionCheck()) throw std::runtime_error("Could not read local AI input.");
    return result;
}
jbyteArray java_bytes(JNIEnv * env, const std::string & value) {
    auto result = env->NewByteArray(static_cast<jsize>(value.size()));
    if (result && !value.empty()) env->SetByteArrayRegion(result, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte *>(value.data()));
    return result;
}
void throw_java(JNIEnv * env, const char * message) {
    if (env->ExceptionCheck()) return;
    auto type = env->FindClass("java/lang/IllegalStateException");
    if (type) { env->ThrowNew(type, message); env->DeleteLocalRef(type); }
}

std::string model_metadata(llama_model * model, const char * key) {
    std::vector<char> value(16384);
    const int size = llama_model_meta_val_str(model, key, value.data(), value.size());
    if (size < 0) return {};
    if (static_cast<size_t>(size) >= value.size()) throw std::runtime_error("Unsupported local model metadata.");
    return std::string(value.data(), static_cast<size_t>(size));
}

Engine & load_engine(const std::string & model_path, const std::string & projector_path, int64_t request) {
    check_cancelled(request);
    if (engine && engine->model_path == model_path && engine->projector_path == projector_path) {
        engine->request = request;
        llama_memory_clear(llama_get_memory(engine->context), true);
        return *engine;
    }
    engine.reset();
    static std::once_flag init;
    std::call_once(init, [] { llama_log_set(mute_log, nullptr); mtmd_helper_log_set(mute_log, nullptr); llama_backend_init(); });
    auto next = std::make_unique<Engine>();
    next->request = request;
    next->model_path = model_path;
    next->projector_path = projector_path;
    auto model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
    model_params.progress_callback = continue_loading;
    model_params.progress_callback_user_data = &next->request;
    next->model = llama_model_load_from_file(model_path.c_str(), model_params);
    check_cancelled(request);
    if (!next->model) throw std::runtime_error("Could not load the local AI model. Verify or download the model again.");
    const auto architecture = model_metadata(next->model, "general.architecture");
    next->chat_format = select_cts_chat_format(architecture, model_metadata(next->model, "general.name"),
        architecture == "qwen35" ? "" : model_metadata(next->model, "tokenizer.chat_template"));

    const int threads = static_cast<int>(std::min(4u, std::max(1u, std::thread::hardware_concurrency())));
    next->threads = threads;
    auto context_params = llama_context_default_params();
    context_params.n_ctx = kContext;
    context_params.n_batch = 512;
    context_params.n_ubatch = 256;
    context_params.n_seq_max = 1;
    context_params.n_threads = threads;
    context_params.n_threads_batch = threads;
    context_params.abort_callback = abort_decode;
    context_params.abort_callback_data = &next->request;
    context_params.offload_kqv = false;
    context_params.op_offload = false;
    context_params.no_perf = true;
    next->context = llama_init_from_model(next->model, context_params);
    check_cancelled(request);
    if (!next->context) throw std::runtime_error("Not enough memory to start local AI. Close other apps and retry.");

    engine = std::move(next);
    return *engine;
}

void ensure_vision(Engine & state) {
    if (state.vision) return;
    check_cancelled(state.request);
    auto vision_params = mtmd_context_params_default();
    vision_params.use_gpu = false;
    vision_params.n_threads = state.threads;
    vision_params.print_timings = false;
    vision_params.warmup = false;
    vision_params.image_min_tokens = 64;
    vision_params.image_max_tokens = 256;
    vision_params.progress_callback = continue_loading;
    vision_params.progress_callback_user_data = &state.request;
    vision_params.cb_eval = observe_vision;
    vision_params.cb_eval_user_data = &state.request;
    std::unique_ptr<mtmd_context, decltype(&mtmd_free)> vision(
        mtmd_init_from_file(state.projector_path.c_str(), state.model, vision_params), mtmd_free);
    check_cancelled(state.request);
    if (!vision || !mtmd_support_vision(vision.get())) throw std::runtime_error("Could not load the local AI vision pack. Download both model files again.");
    state.vision = vision.release();
}

// Preserve complete UTF-8 code points while streaming token byte fragments.
size_t complete_utf8(const std::string & value) {
    size_t pos = 0;
    while (pos < value.size()) {
        const auto c = static_cast<unsigned char>(value[pos]);
        const size_t count = c < 0x80 ? 1 : (c & 0xe0) == 0xc0 ? 2 : (c & 0xf0) == 0xe0 ? 3 : (c & 0xf8) == 0xf0 ? 4 : 1;
        if (pos + count > value.size()) break;
        pos += count;
    }
    return pos;
}
struct BitmapDeleter { void operator()(mtmd_bitmap * value) const { mtmd_bitmap_free(value); } };
struct ChunksDeleter { void operator()(mtmd_input_chunks * value) const { mtmd_input_chunks_free(value); } };
struct SamplerDeleter { void operator()(llama_sampler * value) const { llama_sampler_free(value); } };
struct BatchDeleter { void operator()(llama_batch_ext * value) const { llama_batch_ext_free(value); } };
using BitmapPtr = std::unique_ptr<mtmd_bitmap, BitmapDeleter>;

struct Part {
    std::string value;
    bool special;
    const mtmd_bitmap * bitmap;
};

std::string generate(JNIEnv * env, Engine & state, jbyteArray system_prompt,
                     jobjectArray texts, jintArray roles, jintArray image_counts,
                     jobjectArray image_rgb, jintArray image_widths, jintArray image_heights,
                     int answer_tokens, jobject callback) {
    if (answer_tokens < 1 || answer_tokens > kMaxAnswerTokens) throw std::runtime_error("Invalid local AI output limit.");
    if (!texts || !roles || !image_counts || !image_rgb || !image_widths || !image_heights || !callback)
        throw std::runtime_error("Missing local AI input.");
    const int count = env->GetArrayLength(texts);
    const int image_count = env->GetArrayLength(image_rgb);
    if (count < 1 || count > 48 || image_count > kImages || env->GetArrayLength(roles) != count ||
        env->GetArrayLength(image_counts) != count || env->GetArrayLength(image_widths) != image_count ||
        env->GetArrayLength(image_heights) != image_count) throw std::runtime_error("Too much local chat history. Start a new conversation.");
    std::vector<jint> role(count), n_images(count), widths(image_count), heights(image_count);
    env->GetIntArrayRegion(roles, 0, count, role.data());
    env->GetIntArrayRegion(image_counts, 0, count, n_images.data());
    if (image_count) {
        env->GetIntArrayRegion(image_widths, 0, image_count, widths.data());
        env->GetIntArrayRegion(image_heights, 0, image_count, heights.data());
    }
    if (env->ExceptionCheck()) throw std::runtime_error("Could not read local AI input.");
    if (role.back() != 0) throw std::runtime_error("Local chat must end with a user message.");
    int assigned_images = 0;
    for (int i = 0; i < count; ++i) {
        if ((role[i] != 0 && role[i] != 1) || n_images[i] < 0 || n_images[i] > kImages || (role[i] == 1 && n_images[i]))
            throw std::runtime_error("Invalid local chat message.");
        assigned_images += n_images[i];
    }
    if (assigned_images != image_count) throw std::runtime_error("A chat attachment is missing. Attach the image again.");
    std::vector<BitmapPtr> bitmaps;
    bitmaps.reserve(image_count);
    for (int i = 0; i < image_count; ++i) {
        check_cancelled(state.request);
        if (widths[i] < 1 || widths[i] > kImageEdge || heights[i] < 1 || heights[i] > kImageEdge)
            throw std::runtime_error("Invalid local image dimensions.");
        auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(image_rgb, i));
        auto rgb = bytes(env, array, kImageEdge * kImageEdge * 3);
        env->DeleteLocalRef(array);
        if (rgb.size() != static_cast<size_t>(widths[i] * heights[i] * 3)) throw std::runtime_error("Invalid local image data.");
        bitmaps.emplace_back(mtmd_bitmap_init(widths[i], heights[i], reinterpret_cast<const unsigned char *>(rgb.data())));
        if (!bitmaps.back()) throw std::runtime_error("Could not prepare the image for local AI.");
    }

    // Only the catalog model's verified format is used. Typed parts prevent
    // user text from masquerading as control tokens or consuming image markers.
    const auto framing = cts_chat_framing(state.chat_format);
    std::vector<Part> parts;
    auto control = [&](const std::string & value) { parts.push_back({value, true, nullptr}); };
    auto plain = [&](const std::string & value) { parts.push_back({value, false, nullptr}); };
    auto system = bytes(env, system_prompt, kTextBytes);
    size_t text_bytes = system.size();
    if (*framing.prefix) control(framing.prefix);
    control(framing.system_open);
    plain(system);
    control(framing.turn_end);
    int image_index = 0;
    for (int i = 0; i < count; ++i) {
        control(role[i] == 0 ? (n_images[i] ? framing.image_user_open : framing.user_open) : framing.assistant_open);
        for (int j = 0; j < n_images[i]; ++j) parts.push_back({{}, false, bitmaps[image_index++].get()});
        auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(texts, i));
        auto text = bytes(env, array, kTextBytes);
        env->DeleteLocalRef(array);
        text_bytes += text.size();
        if (text_bytes > kTextBytes) throw std::runtime_error("Too much local chat history. Start a new conversation.");
        plain(text);
        control(framing.turn_end);
    }
    control(framing.generation);
    llama_pos position = 0;
    if (image_count == 0) {
        // No projector weights, vision allocations or mtmd preprocessing for text.
        const auto tokens = tokenize_text_parts(llama_model_get_vocab(state.model), parts, framing.add_vocab_special);
        if (tokens.empty() || tokens.size() + answer_tokens + 8 > kContext)
            throw std::runtime_error("This conversation is too long for local AI. Start a new chat or send less text.");
        position = eval_text_tokens(state.context, tokens, [&] { check_cancelled(state.request); });
    } else {
        ensure_vision(state);
        std::vector<mtmd_input_text> input_texts(parts.size());
        std::vector<mtmd_input_part> input_parts(parts.size());
        std::vector<const mtmd_input_part *> pointers;
        pointers.reserve(parts.size());
        for (size_t i = 0; i < parts.size(); ++i) {
            if (parts[i].bitmap) input_parts[i] = {nullptr, parts[i].bitmap};
            else {
                input_texts[i] = {parts[i].value.data(), parts[i].value.size(), false, parts[i].special};
                input_parts[i] = {&input_texts[i], nullptr};
            }
            pointers.push_back(&input_parts[i]);
        }
        std::unique_ptr<mtmd_input_chunks, ChunksDeleter> chunks(mtmd_input_chunks_init());
        if (mtmd_tokenize_from_parts(state.vision, chunks.get(), pointers.data(), pointers.size(), framing.add_vocab_special))
            throw std::runtime_error("The local model could not prepare this request.");
        const size_t tokens = mtmd_helper_get_n_tokens(chunks.get());
        if (tokens + answer_tokens + 8 > kContext) throw std::runtime_error("This conversation is too long for local AI. Start a new chat or send less text.");
        check_cancelled(state.request);
        const int status = mtmd_helper_eval_chunks(state.vision, state.context, chunks.get(), 0, 0, 512, true, &position);
        check_cancelled(state.request);
        if (status) throw std::runtime_error("Local AI could not read this request. Try a smaller image or restart the chat.");
    }
    bitmaps.clear();

    auto callback_class = env->GetObjectClass(callback);
    auto on_token = env->GetMethodID(callback_class, "onToken", "([B)Z");
    env->DeleteLocalRef(callback_class);
    if (!on_token) throw std::runtime_error("Local AI callback is unavailable.");
    const auto vocab = llama_model_get_vocab(state.model);
    std::unique_ptr<llama_sampler, SamplerDeleter> sampler(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 128, 1.08f, 0.0f, 0.25f));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_k(20));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_temp(0.55f));
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    std::unique_ptr<llama_batch_ext, BatchDeleter> batch(llama_batch_ext_init(state.context));
    if (!batch) throw std::bad_alloc();
    std::string response, pending;
    // Reuse token scratch within this request; no buffer is retained by the engine.
    std::vector<char> piece(256);
    for (int i = 0; i < answer_tokens; ++i) {
        check_cancelled(state.request);
        const auto token = llama_sampler_sample(sampler.get(), state.context, -1);
        // llama_sampler_sample already accepts the selected token. Accepting it
        // again would duplicate the penalty history and halve its useful span.
        if (llama_vocab_is_eog(vocab, token)) break;
        int length = llama_token_to_piece(vocab, token, piece.data(), static_cast<int>(piece.size()), 0, false);
        if (length < 0) { piece.resize(static_cast<size_t>(-length)); length = llama_token_to_piece(vocab, token, piece.data(), static_cast<int>(piece.size()), 0, false); }
        if (length < 0) throw std::runtime_error("The local model returned invalid text.");
        pending.append(piece.data(), length);
        const size_t complete = complete_utf8(pending);
        if (complete) {
            auto text = pending.substr(0, complete);
            pending.erase(0, complete);
            response += text;
            auto chunk = java_bytes(env, text);
            if (!chunk) throw std::bad_alloc();
            auto keep_going = env->CallBooleanMethod(callback, on_token, chunk);
            env->DeleteLocalRef(chunk);
            if (env->ExceptionCheck()) return {};
            if (!keep_going) throw std::runtime_error("Local AI request cancelled.");
        }
        if (i + 1 == answer_tokens) break;
        // Image M-RoPE positions differ from the number of tokens in the KV cache.
        // Continue from mtmd's position rather than an implicit token-count position.
        llama_batch_ext_clear(batch.get());
        const int index = llama_batch_ext_add_token(batch.get(), 0, token);
        if (index < 0 || !llama_batch_ext_set_pos(batch.get(), index, &position) ||
            !llama_batch_ext_set_output_logits(batch.get(), index, true))
            throw std::runtime_error("Could not prepare a local response token.");
        if (llama_process(state.context, LLAMA_PROCESS_TYPE_DECODE, batch.get())) { check_cancelled(state.request); throw std::runtime_error("Local AI could not finish its response."); }
        ++position;
    }
    if (response.empty()) throw std::runtime_error("The local model returned no answer. Try rephrasing the request.");
    return response;
}
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_plasticbuild_ripple_LocalVisionNative_generate(JNIEnv * env, jobject, jlong request,
    jbyteArray model_path, jbyteArray projector_path, jbyteArray system_prompt,
    jobjectArray texts, jintArray roles, jintArray image_counts, jobjectArray image_rgb,
    jintArray image_widths, jintArray image_heights, jint answer_tokens, jobject callback) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    try {
        if (answer_tokens < 1 || answer_tokens > kMaxAnswerTokens) throw std::runtime_error("Invalid local AI output limit.");
        auto model = bytes(env, model_path, 4096);
        auto projector = bytes(env, projector_path, 4096);
        if (model.empty() || projector.empty() || model.find('\0') != std::string::npos || projector.find('\0') != std::string::npos)
            throw std::runtime_error("Invalid local model path.");
        auto & state = load_engine(model, projector, request);
        auto result = generate(env, state, system_prompt, texts, roles, image_counts, image_rgb, image_widths, image_heights, answer_tokens, callback);
        // No private prompt or image survives in the KV cache between requests.
        llama_memory_clear(llama_get_memory(state.context), true);
        return env->ExceptionCheck() ? nullptr : java_bytes(env, result);
    } catch (const std::bad_alloc &) {
        engine.reset();
        throw_java(env, "Not enough memory for local AI. Close other apps and retry.");
    } catch (const std::exception & error) {
        if (engine && engine->context) llama_memory_clear(llama_get_memory(engine->context), true);
        throw_java(env, error.what());
    }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_plasticbuild_ripple_LocalVisionNative_cancel(JNIEnv *, jobject, jlong request) {
    auto current = cancelled_through.load(std::memory_order_relaxed);
    while (current < request && !cancelled_through.compare_exchange_weak(current, request, std::memory_order_relaxed)) {}
}

extern "C" JNIEXPORT void JNICALL
Java_com_plasticbuild_ripple_LocalVisionNative_release(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(engine_mutex);
    engine.reset();
}
