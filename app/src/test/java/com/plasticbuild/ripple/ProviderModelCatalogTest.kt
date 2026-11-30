package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ProviderModelCatalogTest {
    @Test fun openAiChoicesUseReturnedChatIdsAndExcludeNonChatProducts() {
        val choices = ProviderModelCatalog.parse(ProviderKind.OPENAI, """{"data":[
            {"id":"gpt-4.1"},{"id":"gpt-4.1"},{"id":"o3-mini"},
            {"id":"gpt-image-1"},{"id":"gpt-4o-realtime-preview"},{"id":"codex-product-name"},
            {"id":"text-embedding-3-large"},{"id":" gpt-bad "}]}""")
        assertEquals(listOf("gpt-4.1", "o3-mini"), choices.map { it.id })
    }

    @Test fun geminiListsOnlyGenerateContentModelsAndPreservesExactId() {
        val choices = ProviderModelCatalog.parse(ProviderKind.GEMINI, """{"models":[
            {"name":"models/gemini-2.5-flash","displayName":"Gemini Flash","supportedGenerationMethods":["generateContent"]},
            {"name":"models/embedding-001","supportedGenerationMethods":["embedContent"]},
            {"name":"models/bad/model","supportedGenerationMethods":["generateContent"]}]}""")
        assertEquals(listOf(ProviderModelChoice("gemini-2.5-flash", "Gemini Flash")), choices)
    }

    @Test fun claudeAndGrokRespectTheirDifferentListSchemas() {
        assertEquals("claude-sonnet-4-5", ProviderModelCatalog.parse(ProviderKind.CLAUDE,
            """{"data":[{"id":"claude-sonnet-4-5","display_name":"Claude Sonnet"}]}""").single().id)
        assertEquals("grok-4", ProviderModelCatalog.parse(ProviderKind.GROK,
            """{"models":[{"id":"grok-4"}]}""").single().id)
    }
}
