/* Compile against the exact pinned v0.8.0 geniex.h before Android integration. */
#include <stddef.h>
#include "geniex.h"
#define CHECK(type, bytes) _Static_assert(sizeof(type) == bytes, #type " ABI size")
#define AT(type, field, offset) _Static_assert(offsetof(type, field) == offset, #type "." #field " ABI offset")
_Static_assert(sizeof(void*) == 8, "ARM64 ABI required");
CHECK(geniex_GetDeviceListInput, 8);
CHECK(geniex_GetDeviceListOutput, 24);
AT(geniex_GetDeviceListOutput, device_count, 16);
CHECK(geniex_ResolveDeviceInput, 32);
CHECK(geniex_ResolveDeviceOutput, 24);
AT(geniex_ResolveDeviceOutput, warning, 16);
CHECK(geniex_ModelConfig, 80);
AT(geniex_ModelConfig, chat_template_path, 32);
AT(geniex_ModelConfig, power_mode, 76);
CHECK(geniex_LlmCreateInput, 112);
AT(geniex_LlmCreateInput, config, 16);
AT(geniex_LlmCreateInput, device_id, 104);
CHECK(geniex_LlmChatMessage, 48);
AT(geniex_LlmChatMessage, tool_call_id, 32);
CHECK(geniex_LlmApplyChatTemplateInput, 32);
AT(geniex_LlmApplyChatTemplateInput, enable_thinking, 24);
CHECK(geniex_LlmApplyChatTemplateOutput, 8);
CHECK(geniex_SamplerConfig, 48);
AT(geniex_SamplerConfig, grammar_path, 32);
CHECK(geniex_GenerationConfig, 72);
AT(geniex_GenerationConfig, sampler_config, 24);
AT(geniex_GenerationConfig, sliding_window, 60);
AT(geniex_GenerationConfig, sliding_window_n_keep, 64);
CHECK(geniex_LlmGenerateInput, 48);
AT(geniex_LlmGenerateInput, input_ids, 32);
CHECK(geniex_ProfileData, 88);
AT(geniex_ProfileData, stop_reason, 80);
CHECK(geniex_LlmGenerateOutput, 96);
int main(void) { return 0; }
