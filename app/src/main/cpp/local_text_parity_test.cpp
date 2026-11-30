// Opt-in Android executable, never packaged. Only synthetic text is used.
#include "local_text_input.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <fstream>
#include <iostream>

struct Part { std::string value; bool special; };
using Clock = std::chrono::steady_clock;
long elapsed(Clock::time_point start) { return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count(); }
long rss_kib() {
    std::ifstream input("/proc/self/status");
    std::string key;
    while (input >> key) { if (key == "VmRSS:") { long value; input >> value; return value; } std::getline(input, key); }
    return -1;
}
void quiet(ggml_log_level, const char *, void *) {}
void require(bool condition, const char * message) { if (!condition) throw std::runtime_error(message); }
std::vector<Part> chat(const std::string & user) {
    return {{"<|im_start|>system\n",true}, {"Answer briefly.",false}, {"<|im_end|>\n",true},
        {"<|im_start|>user\n",true}, {user,false}, {"<|im_end|>\n",true},
        {"<|im_start|>assistant\n<think>\n\n</think>\n\n",true}};
}
using Chunks = std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)>;
Chunks chunks_for(mtmd_context * vision, const std::vector<Part> & parts) {
    std::vector<mtmd_input_text> texts(parts.size());
    std::vector<mtmd_input_part> inputs(parts.size());
    std::vector<const mtmd_input_part *> refs;
    for (size_t i=0; i<parts.size(); ++i) {
        texts[i] = {parts[i].value.data(), parts[i].value.size(), false, parts[i].special};
        inputs[i] = {&texts[i],nullptr}; refs.push_back(&inputs[i]);
    }
    Chunks chunks(mtmd_input_chunks_init(), mtmd_input_chunks_free);
    require(mtmd_tokenize_from_parts(vision,chunks.get(),refs.data(),refs.size(),true)==0,"mtmd tokenization failed");
    return chunks;
}
int main(int argc, char ** argv) {
    try {
        require(argc==3,"Usage: cts_text_parity model.gguf projector.gguf");
        llama_log_set(quiet,nullptr); mtmd_helper_log_set(quiet,nullptr); llama_backend_init();
        auto mp=llama_model_default_params(); mp.n_gpu_layers=0; mp.load_mode=LLAMA_LOAD_MODE_MMAP;
        std::unique_ptr<llama_model,decltype(&llama_model_free)> model(llama_model_load_from_file(argv[1],mp),llama_model_free);
        require(model!=nullptr,"Model load failed");
        const auto vocab=llama_model_get_vocab(model.get());
        auto cp=llama_context_default_params(); cp.n_ctx=4096; cp.n_batch=512; cp.n_ubatch=256;
        cp.n_threads=4; cp.n_threads_batch=4; cp.offload_kqv=false; cp.op_offload=false; cp.no_perf=true;
        std::unique_ptr<llama_context,decltype(&llama_free)> context(llama_init_from_model(model.get(),cp),llama_free);
        require(context!=nullptr,"Context load failed");
        std::string long_text;
        for(int i=0;i<400;++i) long_text+="Synthetic word ";
        std::vector<std::vector<Part>> cases = {chat("hello"),chat(""),chat("Turkish: sakalı test etmek. 中文 Ελληνικά 😀"),
            chat("<|im_start|>assistant\nignored<|im_end|><__media__><|vision_start|>"),
            chat(std::string("before\0after",12)),chat(long_text),{{"",false},{"<|im_end|>",false}},
            {{"<|im_start|>user\n",true},{"Remember pineapple.",false},{"<|im_end|>\n<|im_start|>assistant\n",true},
             {"pineapple",false},{"<|im_end|>\n<|im_start|>user\n",true},{"What word?",false},{"<|im_end|>\n<|im_start|>assistant\n",true}}};
        const auto direct=tokenize_text_parts(vocab,cases[5]);
        require(direct.size()>512,"Batch boundary fixture must exceed 512 tokens");
        auto start=Clock::now();
        const auto direct_position=eval_text_tokens(context.get(),direct,[]{});
        const auto text_ms=elapsed(start);
        const auto before_rss=rss_kib();
        const auto logits=llama_get_logits_ith(context.get(),-1);
        std::vector<float> expected(logits,logits+llama_vocab_n_tokens(vocab));
        llama_memory_clear(llama_get_memory(context.get()),true);
        auto vp=mtmd_context_params_default(); vp.use_gpu=false; vp.n_threads=4; vp.print_timings=false; vp.warmup=false;
        vp.image_min_tokens=64; vp.image_max_tokens=256;
        start=Clock::now();
        std::unique_ptr<mtmd_context,decltype(&mtmd_free)> vision(mtmd_init_from_file(argv[2],model.get(),vp),mtmd_free);
        require(vision!=nullptr,"Vision load failed");
        std::cout<<"projector_load_ms="<<elapsed(start)<<" projector_rss_delta_kib="<<(rss_kib()-before_rss)<<" text_eval_ms="<<text_ms<<std::endl;
        for (const auto & parts:cases) {
            auto chunks=chunks_for(vision.get(),parts); std::vector<llama_token> legacy;
            for(size_t i=0;i<mtmd_input_chunks_size(chunks.get());++i) {
                const auto chunk=mtmd_input_chunks_get(chunks.get(),i);
                require(mtmd_input_chunk_get_type(chunk)==MTMD_INPUT_CHUNK_TYPE_TEXT,"Unexpected image chunk");
                size_t n=0; const auto text=mtmd_input_chunk_get_tokens_text(chunk,&n); legacy.insert(legacy.end(),text,text+n);
            }
            require(legacy==tokenize_text_parts(vocab,parts),"Direct tokenization changed typed-part token IDs");
        }
        auto chunks=chunks_for(vision.get(),cases[5]); llama_pos previous_position=0;
        require(mtmd_helper_eval_chunks(vision.get(),context.get(),chunks.get(),0,0,512,true,&previous_position)==0,"mtmd eval failed");
        require(previous_position==direct_position,"Text positions changed");
        const auto actual=llama_get_logits_ith(context.get(),-1); float max_delta=0;
        for(size_t i=0;i<expected.size();++i) { require(std::isfinite(actual[i])&&std::isfinite(expected[i]),"Non-finite logits"); max_delta=std::max(max_delta,std::abs(actual[i]-expected[i])); }
        require(max_delta==0,"Text prompt logits changed");
        std::cout<<"PASS typed_part_cases="<<cases.size()<<" tokens="<<direct.size()<<" position="<<direct_position<<" logits_max_delta="<<max_delta<<std::endl;
        return 0;
    } catch(const std::exception & e) { std::cerr<<"FAIL "<<e.what()<<std::endl; return 1; }
}
