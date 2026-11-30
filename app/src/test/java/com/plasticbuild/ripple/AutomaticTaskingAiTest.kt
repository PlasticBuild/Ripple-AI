package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AutomaticTaskingAiTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    private val lumo = ProviderRecord("lumo", "Lumo", ProviderKind.LUMO)
    private val online = ProviderRecord("custom_test", "Configured assistant", ProviderKind.OPENAI, model = "synthetic")
    private val local = ProviderRecord("local", "Local AI", ProviderKind.LOCAL)
    private val records get() = listOf(lumo, online, local)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun defaultIsSmallestLocalAndReadDoesNotWriteOrGrantOnline() {
        assertSame(AutomaticTaskingAi.LocalFast, AutomaticTaskingAiPreferences.selection(app))
        assertEquals("tasking=true:fast", AutomaticTaskingAiPreferences.fingerprint(app))
        assertTrue(prefs.all.isEmpty())
        assertSame(AutomaticTaskingAiAdmission.LocalFast, admit(AutomaticTaskingAi.LocalFast))
    }

    @Test fun invalidSavedValuesFailLocalWithoutErasingUnrelatedPreferences() {
        prefs.edit().putString("unrelated", "kept").commit()
        for (value in listOf("", "FAST", "provider:", "provider:local", "provider:../lumo", "provider:lumo\n", "x".repeat(1000))) {
            prefs.edit().putString(AutomaticTaskingAiPreferences.KEY, value).commit()
            val before = prefs.all.toMap()
            assertSame(AutomaticTaskingAi.LocalFast, AutomaticTaskingAiPreferences.selection(app))
            assertEquals(before, prefs.all)
        }
        prefs.edit().putInt(AutomaticTaskingAiPreferences.KEY, 1).commit()
        val before = prefs.all.toMap()
        assertSame(AutomaticTaskingAi.LocalFast, AutomaticTaskingAiPreferences.selection(app))
        assertEquals(before, prefs.all)
    }

    @Test fun validRemovedProviderIsPreservedAndNeverFallsBack() {
        prefs.edit().putString(AutomaticTaskingAiPreferences.KEY, "provider:custom_removed").commit()
        val chosen = AutomaticTaskingAiPreferences.selection(app)
        assertEquals(AutomaticTaskingAi.Online("custom_removed"), chosen)
        assertSame(AutomaticTaskingAiAdmission.Unavailable, admit(chosen))
        assertEquals("provider:custom_removed", prefs.getString(AutomaticTaskingAiPreferences.KEY, null))
    }

    @Test fun chooserIncludesEnabledOnlineButNotImportedOrBuiltInLocal() {
        val rows = records + local.copy(id = "custom_imported") + online.copy(id = "custom_disabled", enabled = false)
        assertEquals(listOf(AutomaticTaskingAi.LocalFast, AutomaticTaskingAi.Online("lumo"), AutomaticTaskingAi.Online("custom_test")),
            AutomaticTaskingAiPolicy.choices(rows).map { it.selection })
    }

    @Test fun onlineChoicePersistsOnlyIdentityAndRequiresSeparateRequestApproval() {
        val chosen = AutomaticTaskingAi.Online(online.id)
        AutomaticTaskingAiPreferences.setSelection(app, chosen, records)
        assertEquals(chosen, AutomaticTaskingAiPreferences.selection(app))
        assertEquals(mapOf(AutomaticTaskingAiPreferences.KEY to "provider:custom_test"), prefs.all)
        assertEquals(AutomaticTaskingAiAdmission.NeedsApproval(online), admit(chosen))
    }

    @Test fun onlyAnExactProviderApprovalAdmitsThatSnapshot() {
        val chosen = AutomaticTaskingAi.Online(online.id)
        assertEquals(AutomaticTaskingAiAdmission.NeedsApproval(online), admit(chosen, approved = lumo.id))
        assertEquals(AutomaticTaskingAiAdmission.Online(online), admit(chosen, approved = online.id))
    }

    @Test fun ghostAndLocalOnlyBlockOnlineEvenWithAnApproval() {
        val chosen = AutomaticTaskingAi.Online(online.id)
        assertSame(AutomaticTaskingAiAdmission.Blocked, admit(chosen, ghost = true, approved = online.id))
        assertSame(AutomaticTaskingAiAdmission.Blocked, admit(chosen, localOnly = true, approved = online.id))
        assertSame(AutomaticTaskingAiAdmission.LocalFast, admit(AutomaticTaskingAi.LocalFast, ghost = true, localOnly = true))
    }

    @Test fun ineligibleAutomaticScopeNeverCallsEitherInterpreter() {
        for (chosen in listOf(AutomaticTaskingAi.LocalFast, AutomaticTaskingAi.Online(lumo.id)))
            assertSame(AutomaticTaskingAiAdmission.Skip, admit(chosen, eligible = false, approved = lumo.id))
    }

    @Test fun disabledChangedOrAmbiguousProviderCannotConsumeAnOldApproval() {
        val chosen = AutomaticTaskingAi.Online(online.id)
        for (rows in listOf(emptyList(), listOf(online.copy(enabled = false)), listOf(online.copy(kind = ProviderKind.LOCAL)), listOf(online, online)))
            assertSame(AutomaticTaskingAiAdmission.Unavailable,
                AutomaticTaskingAiPolicy.admit(chosen, true, false, false, rows, online.id))
    }

    @Test fun invalidChoiceCannotChangeSavedSelection() {
        AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.Online(lumo.id), records)
        val before = prefs.all.toMap()
        for (id in listOf("local", "custom_removed", "../lumo"))
            assertThrows(IllegalArgumentException::class.java) {
                AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.Online(id), records)
            }
        assertEquals(before, prefs.all)
    }

    @Test fun disabledTaskingKeepsChoiceAndPermissionFingerprintChanges() {
        AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.Online(lumo.id), records)
        val before = AutomaticTaskingAiPreferences.fingerprint(app)
        LocalAutomaticTaskingPreferences.setEnabled(app, false)
        assertNotEquals(before, AutomaticTaskingAiPreferences.fingerprint(app))
        assertEquals(AutomaticTaskingAi.Online(lumo.id), AutomaticTaskingAiPreferences.selection(app))
    }

    @Test fun selectingFastAgainDoesNotMutateOtherModelOrProviderPreferences() {
        prefs.edit().putString("local_ai_profile", "synthetic-saved").putBoolean("chat_local_only", true).commit()
        AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.Online(lumo.id), records)
        val others = prefs.all.toMap().filterKeys { it != AutomaticTaskingAiPreferences.KEY }
        AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.LocalFast, records)
        assertEquals(others, prefs.all.toMap().filterKeys { it != AutomaticTaskingAiPreferences.KEY })
        assertSame(AutomaticTaskingAi.LocalFast, AutomaticTaskingAiPreferences.selection(app))
    }

    private fun admit(choice: AutomaticTaskingAi, eligible: Boolean = true, localOnly: Boolean = false,
                      ghost: Boolean = false, approved: String? = null) =
        AutomaticTaskingAiPolicy.admit(choice, eligible, localOnly, ghost, records, approved)
}
