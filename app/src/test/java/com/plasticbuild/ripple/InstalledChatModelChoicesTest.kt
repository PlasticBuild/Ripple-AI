package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** Picker capabilities/visibility against a supplied verified-readiness snapshot; no model or Android IO. */
class InstalledChatModelChoicesTest {
    @Test fun unknownOrEmptyInstallationStateOffersNoNamedModel() {
        assertTrue(OptionalModelSettings.chatChoices(true, null).isEmpty())
        assertTrue(OptionalModelSettings.chatChoices(true, LocalModelReadiness()).isEmpty())
    }

    @Test fun pickerShowsOnlyInstalledChatPhotoPacksInCatalogOrder() {
        val ready = LocalModelReadiness(setOf("qwen35_2b_q4", "quality", "not-a-catalog-pack"))
        assertEquals(listOf("quality"),
            OptionalModelSettings.chatChoices(false, ready).map { it.id })
        assertEquals(listOf("quality", "qwen35_2b_q4"),
            OptionalModelSettings.chatChoices(true, ready, fusion = true).map { it.id })
    }

    @Test fun optionalToggleNeverOffersUndownloadedPacksAndHidesInstalledOptionalChoicesWhenOff() {
        val ready = LocalModelReadiness(setOf("quality", "lfm3_vl_2b_q8"))
        assertEquals(listOf("quality"), OptionalModelSettings.chatChoices(false, ready).map { it.id })
        assertEquals(listOf("quality", "lfm3_vl_2b_q8"), OptionalModelSettings.chatChoices(true, ready).map { it.id })
        assertFalse(OptionalModelSettings.chatChoices(true, ready).any { it.id == "ultra_quality" })
    }

    @Test fun installedRetiredTextAndDeveloperPacksCannotAppearEvenWithOptionalModelsEnabled() {
        val allInstalled = LocalModelReadiness(LocalModelCatalog.profiles.map { it.id }.toSet())
        val choices = OptionalModelSettings.chatChoices(true, allInstalled)
        assertEquals(listOf("quality", "bonsai2_4b_q2", "max_quality", "ultra_quality", "lfm3_vl_2b_q4",
            "qwen35_2b_q4", "lfm3_vl_2b_q8"), choices.map { it.id })
        assertTrue(choices.all { it.supportsImages && !it.developerOnly })
        assertTrue(LocalModelCatalog.profiles.filterNot { it.supportsImages }.none { it in choices })
    }

    @Test fun changedReadinessRemovesDeletedPacksAndManagementStillRetainsAHiddenSelectedPack() {
        val pins = LocalModelCatalog.profiles.map { it.id to it.revision }
        assertTrue(OptionalModelSettings.visible(false, "lfm3_vl_2b_q8").any { it.id == "lfm3_vl_2b_q8" })
        val original = LocalModelReadiness(setOf("quality", "lfm3_vl_2b_q8"))
        assertEquals(listOf("quality"), OptionalModelSettings.chatChoices(false, original).map { it.id })
        assertEquals(listOf("quality", "lfm3_vl_2b_q8"), OptionalModelSettings.chatChoices(true, original).map { it.id })
        val removed = original.copy(installedProfiles = original.installedProfiles - "lfm3_vl_2b_q8")
        assertEquals(listOf("quality"), OptionalModelSettings.chatChoices(true, removed).map { it.id })
        assertEquals(pins, LocalModelCatalog.profiles.map { it.id to it.revision })
    }

    @Test fun localImportsRequirePhotoCapabilityAndAnInstalledImportWithoutASelectedException() {
        val photo = ProviderRecord("custom_photo", "Photo fixture", ProviderKind.LOCAL, vision = true, localModelId = "photo")
        val text = photo.copy(id = "custom_text", vision = false, localModelId = "text")
        val ready = LocalModelReadiness(installedImports = setOf("photo", "text"))
        assertTrue(OptionalModelSettings.chatProviderVisible(photo, ready))
        assertFalse(OptionalModelSettings.chatProviderVisible(text, ready))
        assertFalse(OptionalModelSettings.chatProviderVisible(photo, null))
        assertFalse(OptionalModelSettings.chatProviderVisible(photo, LocalModelReadiness()))
        assertFalse(OptionalModelSettings.chatProviderVisible(photo.copy(localModelId = ""), ready))
    }

    @Test fun installationFilterDoesNotHideOnlineConnectionsOrPretendTheyAreOnDevice() {
        assertTrue(OptionalModelSettings.chatProviderVisible(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), null))
        assertTrue(OptionalModelSettings.chatProviderVisible(
            ProviderRecord("custom_server", "LAN fixture", ProviderKind.LM_STUDIO, vision = false), LocalModelReadiness()))
    }
}
