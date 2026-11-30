// Restricted formats for the application's hash-verified model catalog.
// SmolVLM template verified from the pinned ggml-org GGUF header:
// 256M b9e4379657e1450d04d02eec8e345667265b0a00
#pragma once
#include <stdexcept>
#include <string>
#include "local_lfm_template.h"
#include "local_lfm3b_template.h"

enum class CtsChatFormat { Qwen35, SmolVlm, Lfm25 };

inline const std::string & smolvlm_catalog_template() {
    static const std::string value =
        "<|im_start|>{% for message in messages %}{{message['role'] | capitalize}}{% if message['content'][0]['type'] == 'image' %}{{':'}}{% else %}{{': '}}{% endif %}{% for line in message['content'] %}{% if line['type'] == 'text' %}{{line['text']}}{% elif line['type'] == 'image' %}{{ '<image>' }}{% endif %}{% endfor %}<end_of_utterance>\n{% endfor %}{% if add_generation_prompt %}{{ 'Assistant:' }}{% endif %}";
    return value;
}

inline CtsChatFormat select_cts_chat_format(const std::string & architecture,
                                           const std::string & name,
                                           const std::string & chat_template) {
    // Preserve the existing Qwen3.5 path. File authenticity/pairing is verified
    // by LocalModelManager before either path can be passed to JNI.
    if (architecture == "qwen35") return CtsChatFormat::Qwen35;
    if (architecture == "lfm2" && name == "LFM2.5-VL-450M-new-chat-template-3" &&
        chat_template == lfm25_catalog_template()) return CtsChatFormat::Lfm25;
    if (architecture == "lfm2" && name == "LFM2.5-VL-3B" &&
        chat_template == lfm3b_catalog_template()) return CtsChatFormat::Lfm25;
    if (architecture == "llama" && name == "SmolVLM 256M Instruct" &&
        chat_template == smolvlm_catalog_template()) return CtsChatFormat::SmolVlm;
    throw std::runtime_error("This local model is unsupported. Install a model from the app's model list.");
}

struct CtsChatFraming {
    const char * prefix;
    const char * system_open;
    const char * user_open;
    const char * image_user_open;
    const char * assistant_open;
    const char * turn_end;
    const char * generation;
    bool add_vocab_special;
};

inline CtsChatFraming cts_chat_framing(CtsChatFormat format) {
    if (format == CtsChatFormat::Lfm25) {
        // Catalog template without tools/thinking: explicit BOS, plain ChatML.
        return {"<|startoftext|>", "<|im_start|>system\n", "<|im_start|>user\n", "<|im_start|>user\n",
                "<|im_start|>assistant\n", "<|im_end|>\n", "<|im_start|>assistant\n", false};
    }
    if (format == CtsChatFormat::SmolVlm) {
        // Exactly one explicit BOS. Do not let tokenizer defaults add a second
        // BOS/EOS; capitalized role labels and image spacing are significant.
        return {"<|im_start|>", "System: ", "User: ", "User:", "Assistant: ",
                "<end_of_utterance>\n", "Assistant:", false};
    }
    return {"", "<|im_start|>system\n", "<|im_start|>user\n", "<|im_start|>user\n",
            "<|im_start|>assistant\n", "<|im_end|>\n",
            "<|im_start|>assistant\n<think>\n\n</think>\n\n", true};
}
