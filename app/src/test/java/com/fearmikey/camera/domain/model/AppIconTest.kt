package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconTest {
    private fun states(vararg pairs: Pair<AppIcon, ComponentState>): (AppIcon) -> ComponentState {
        val map = pairs.toMap()
        return { map[it] ?: ComponentState.DEFAULT }
    }

    @Test
    fun freshInstallShowsTheDefault() {
        assertEquals(AppIcon.COATED, AppIcon.DEFAULT)
        assertEquals(AppIcon.DEFAULT, AppIcon.current(states()))
        assertEquals(listOf(AppIcon.DEFAULT), AppIcon.entries.filter { it.enabledByDefault })
    }

    @Test
    fun explicitStatesWinOverTheManifest() {
        val s = states(AppIcon.COATED to ComponentState.DISABLED, AppIcon.AMBER to ComponentState.ENABLED)
        assertEquals(AppIcon.AMBER, AppIcon.current(s))
    }

    @Test
    fun noEnabledAliasFallsBackToTheDefault() {
        val s = states(*AppIcon.entries.map { it to ComponentState.DISABLED }.toTypedArray())
        assertEquals(AppIcon.DEFAULT, AppIcon.current(s))
    }

    @Test
    fun switchEnablesTheTargetBeforeDisablingTheOld() {
        val plan = AppIcon.switchPlan(AppIcon.SOFT, states())
        assertEquals(listOf(AppIcon.SOFT to true, AppIcon.COATED to false), plan)
    }

    @Test
    fun switchingBackToTheDefaultDisablesTheCurrentOne() {
        val s = states(AppIcon.COATED to ComponentState.DISABLED, AppIcon.NIGHT to ComponentState.ENABLED)
        assertEquals(listOf(AppIcon.COATED to true, AppIcon.NIGHT to false), AppIcon.switchPlan(AppIcon.COATED, s))
    }

    @Test
    fun pickingTheCurrentIconChangesNothing() {
        assertTrue(AppIcon.switchPlan(AppIcon.DEFAULT, states()).isEmpty())
    }

    @Test
    fun switchCleansUpSeveralEnabledAliases() {
        val s = states(AppIcon.PAPER to ComponentState.ENABLED, AppIcon.AMBER to ComponentState.ENABLED)
        val plan = AppIcon.switchPlan(AppIcon.PAPER, s)
        assertEquals(setOf(AppIcon.AMBER to false, AppIcon.COATED to false), plan.toSet())
    }

    @Test
    fun pickingTheShownIconCancelsAPendingChange() {
        assertEquals(AppIcon.SOFT, AppIcon.pendingAfterRequest(AppIcon.SOFT, AppIcon.COATED))
        assertEquals(null, AppIcon.pendingAfterRequest(AppIcon.COATED, AppIcon.COATED))
    }

    @Test
    fun aliasNamesAreUnique() {
        assertEquals(AppIcon.entries.size, AppIcon.entries.map { it.alias }.toSet().size)
        assertTrue(AppIcon.entries.all { it.alias.startsWith(".Icon") })
    }
}
