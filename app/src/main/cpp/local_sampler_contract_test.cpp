// Synthetic penalty-history contract against the pinned inference library.
// No model weights, user text, networking or production executable packaging.
#include "llama.h"
#include <cmath>
#include <iostream>
#include <memory>
#include <stdexcept>

using Sampler = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;
Sampler sampler() { return Sampler(llama_sampler_init_penalties(4, 4, 1.08f, 0.f, .25f), llama_sampler_free); }
float score(llama_sampler * sampler, llama_token id) {
    llama_token_data token{id, 1.f, 0.f};
    llama_token_data_array array{&token, 1, -1, false};
    llama_sampler_apply(sampler, &array);
    return token.logit;
}
int main() {
    try {
        auto once = sampler(), twice = sampler();
        llama_sampler_accept(once.get(), 0);
        llama_sampler_accept(twice.get(), 0); llama_sampler_accept(twice.get(), 0);
        if (std::fabs(score(once.get(), 0) - score(twice.get(), 0)) > 1e-6f)
            throw std::runtime_error("Duplicate acceptance unexpectedly changes a short penalty");
        for (llama_token token : {1, 2}) {
            llama_sampler_accept(once.get(), token);
            llama_sampler_accept(twice.get(), token); llama_sampler_accept(twice.get(), token);
        }
        if (!(score(once.get(), 0) < .9f && std::fabs(score(twice.get(), 0) - 1.f) < 1e-6f))
            throw std::runtime_error("Penalty history window contract changed");
        std::cout << "PASS single acceptance preserves penalty window; short-token strength unchanged\n";
        return 0;
    } catch (const std::exception & error) { std::cerr << error.what() << '\n'; return 1; }
}
