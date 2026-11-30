// Opt-in Android executable: template/architecture safety, no inference or files.
#include "local_chat_template.h"
#include <iostream>

void require(bool condition, const char * message) { if (!condition) throw std::runtime_error(message); }
bool unsupported(const std::string & arch, const std::string & name, const std::string & format) {
    try { select_cts_chat_format(arch, name, format); return false; }
    catch (const std::runtime_error &) { return true; }
}
std::string text_conversation(CtsChatFormat format) {
    const auto f = cts_chat_framing(format);
    return std::string(f.prefix) + f.system_open + "Be concise." + f.turn_end +
        f.user_open + "Remember pineapple." + f.turn_end + f.assistant_open + "pineapple" +
        f.turn_end + f.user_open + "What word?" + f.turn_end + f.generation;
}
std::string image_conversation(CtsChatFormat format) {
    const auto f = cts_chat_framing(format);
    return std::string(f.prefix) + f.system_open + "Be concise." + f.turn_end +
        f.image_user_open + "<image>Describe it." + f.turn_end + f.generation;
}
int main() {
    try {
        require(select_cts_chat_format("qwen35", "Qwen3.5-0.8B", "") == CtsChatFormat::Qwen35, "Qwen architecture changed");
        require(select_cts_chat_format("llama", "SmolVLM 256M Instruct", smolvlm_catalog_template()) == CtsChatFormat::SmolVlm, "Catalog Fast model rejected");
        require(unsupported("llama", "SmolVLM 500M Instruct", smolvlm_catalog_template()), "Replaced Balanced model admitted");
        require(select_cts_chat_format("lfm2", "LFM2.5-VL-450M-new-chat-template-3", lfm25_catalog_template()) == CtsChatFormat::Lfm25, "Catalog Balanced model rejected");
        const auto high = select_cts_chat_format("lfm2", "LFM2.5-VL-3B", lfm3b_catalog_template());
        require(high == CtsChatFormat::Lfm25, "Catalog High Quality model rejected");
        require(unsupported("lfm2", "LFM2.5-VL-3B", lfm25_catalog_template()), "Balanced template admitted for High Quality");
        require(unsupported("lfm2", "LFM2.5-VL-450M-new-chat-template-3", lfm3b_catalog_template()), "High Quality template admitted for Balanced");
        require(unsupported("lfm2", "LFM2.5-VL-3B", ""), "Missing High Quality template admitted");
        require(unsupported("lfm2", "LFM2.5-VL-3B", lfm3b_catalog_template()+"changed"), "Changed High Quality template admitted");
        require(unsupported("llama", "LFM2.5-VL-3B", lfm3b_catalog_template()), "High Quality wrong architecture admitted");
        require(unsupported("lfm2", "LFM2.5-VL-1.6B", lfm3b_catalog_template()), "Uncataloged LFM model admitted");
        require(unsupported("lfm2", "LFM2-VL-450M", lfm25_catalog_template()), "Different LFM model admitted");
        require(unsupported("llama", "LFM2.5-VL-450M-new-chat-template-3", lfm25_catalog_template()), "LFM wrong architecture admitted");
        require(unsupported("lfm2", "LFM2.5-VL-450M-new-chat-template-3", ""), "Missing LFM template admitted");
        require(unsupported("lfm2", "LFM2.5-VL-450M-new-chat-template-3", lfm25_catalog_template()+"changed"), "Changed LFM template admitted");
        require(unsupported("llama", "Another model", smolvlm_catalog_template()), "Arbitrary llama model admitted");
        require(unsupported("llama", "SmolVLM 2B Instruct", smolvlm_catalog_template()), "Uncataloged SmolVLM admitted");
        require(unsupported("other", "SmolVLM 256M Instruct", smolvlm_catalog_template()), "Wrong architecture admitted");
        require(unsupported("llama", "SmolVLM 256M Instruct", ""), "Missing template admitted");
        require(unsupported("llama", "SmolVLM 256M Instruct", smolvlm_catalog_template()+"changed"), "Changed template admitted");
        require(text_conversation(CtsChatFormat::Qwen35) ==
            "<|im_start|>system\nBe concise.<|im_end|>\n<|im_start|>user\nRemember pineapple.<|im_end|>\n"
            "<|im_start|>assistant\npineapple<|im_end|>\n<|im_start|>user\nWhat word?<|im_end|>\n"
            "<|im_start|>assistant\n<think>\n\n</think>\n\n", "Qwen typed-part framing changed");
        require(text_conversation(CtsChatFormat::SmolVlm) ==
            "<|im_start|>System: Be concise.<end_of_utterance>\nUser: Remember pineapple.<end_of_utterance>\n"
            "Assistant: pineapple<end_of_utterance>\nUser: What word?<end_of_utterance>\nAssistant:", "SmolVLM history framing changed");
        const auto smol = cts_chat_framing(CtsChatFormat::SmolVlm);
        require(std::string(smol.image_user_open) == "User:", "Image-first role must not add a space");
        require(!smol.add_vocab_special, "Explicit SmolVLM BOS must not be duplicated");
        require(text_conversation(CtsChatFormat::Lfm25) ==
            "<|startoftext|><|im_start|>system\nBe concise.<|im_end|>\n<|im_start|>user\nRemember pineapple.<|im_end|>\n"
            "<|im_start|>assistant\npineapple<|im_end|>\n<|im_start|>user\nWhat word?<|im_end|>\n"
            "<|im_start|>assistant\n", "LFM history framing changed");
        require(text_conversation(high) == text_conversation(CtsChatFormat::Lfm25), "High Quality plain ChatML framing changed");
        require(image_conversation(high) ==
            "<|startoftext|><|im_start|>system\nBe concise.<|im_end|>\n"
            "<|im_start|>user\n<image>Describe it.<|im_end|>\n<|im_start|>assistant\n",
            "High Quality image/template golden mismatch");
        require(image_conversation(CtsChatFormat::Lfm25) == image_conversation(high), "Balanced image framing changed");
        const auto lfm = cts_chat_framing(CtsChatFormat::Lfm25);
        require(std::string(lfm.image_user_open) == "<|im_start|>user\n", "LFM image role spacing changed");
        require(!lfm.add_vocab_special, "Explicit LFM BOS must not be duplicated");
        require(cts_chat_framing(CtsChatFormat::Qwen35).add_vocab_special, "Qwen special token policy changed");
        std::cout << "PASS catalog-only architecture, exact pinned SmolVLM/LFM450M/LFM3B formats, Qwen framing, multi-turn/image spacing and BOS policy\n";
        return 0;
    } catch (const std::exception & e) { std::cerr << "FAIL " << e.what() << '\n'; return 1; }
}
