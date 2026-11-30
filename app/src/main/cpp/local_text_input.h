// Text-only counterpart of pinned libmtmd's typed-parts tokenizer/evaluator.
// Keep each control/plain boundary: joining strings would parse user control tokens.
#pragma once
#include <cstdint>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "llama.h"

template <typename Part>
std::vector<llama_token> tokenize_text_parts(const llama_vocab * vocab, const std::vector<Part> & parts, bool add_special = true) {
    std::vector<llama_token> result;
    if (add_special && llama_vocab_get_add_bos(vocab)) result.push_back(llama_vocab_bos(vocab));
    for (const auto & part : parts) {
        if (part.value.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max()))
            throw std::runtime_error("Local AI input is too large.");
        // Match mtmd_tokenize_from_parts(add_special=true): tokenize each part
        // without BOS/EOS, then apply the vocabulary's sequence tokens just once.
        std::vector<llama_token> tokens(part.value.size());
        int count = llama_tokenize(vocab, part.value.data(), static_cast<int32_t>(part.value.size()),
                                  tokens.data(), static_cast<int32_t>(tokens.size()), false, part.special);
        if (count == std::numeric_limits<int32_t>::min()) throw std::runtime_error("Local text tokenization failed.");
        if (count < 0) {
            tokens.resize(static_cast<size_t>(-count));
            count = llama_tokenize(vocab, part.value.data(), static_cast<int32_t>(part.value.size()),
                                   tokens.data(), static_cast<int32_t>(tokens.size()), false, part.special);
            if (count < 0 || static_cast<size_t>(count) > tokens.size()) throw std::runtime_error("Local text tokenization failed.");
        }
        result.insert(result.end(), tokens.begin(), tokens.begin() + count);
    }
    if (add_special && llama_vocab_get_add_eos(vocab)) result.push_back(llama_vocab_eos(vocab));
    return result;
}

template <typename CheckCancelled>
llama_pos eval_text_tokens(llama_context * context, const std::vector<llama_token> & tokens,
                           CheckCancelled check_cancelled) {
    std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(llama_batch_ext_init(context), llama_batch_ext_free);
    if (!batch) throw std::bad_alloc();
    llama_pos position = 0;
    size_t offset = 0;
    while (offset < tokens.size()) {
        check_cancelled();
        llama_batch_ext_clear(batch.get());
        for (int added = 0; offset < tokens.size() && added < 512; ++added, ++offset) {
            const int index = llama_batch_ext_add_token(batch.get(), 0, tokens[offset]);
            if (index < 0 || !llama_batch_ext_set_pos(batch.get(), index, &position) ||
                (offset + 1 == tokens.size() && !llama_batch_ext_set_output_logits(batch.get(), index, true)))
                throw std::runtime_error("Could not prepare local text input.");
            ++position;
        }
        const int status = llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch.get());
        check_cancelled();
        if (status) throw std::runtime_error("Local AI could not read this request. Try a shorter message.");
    }
    return position;
}
