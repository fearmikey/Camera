package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {

    @Test
    fun photoTimeScalesTheProbeTileToTheDetailBudget() {
        // 1 s for the 160 x 160 probe tile: 0.25 MP is 9.77 tiles' worth, plus the tile borders.
        assertEquals(11.72, DeviceCheck.secondsPerPhoto(ZoomEnhanceDetail.FAST, 1000.0), 0.01)
        assertEquals(46.88, DeviceCheck.secondsPerPhoto(ZoomEnhanceDetail.MAX, 1000.0), 0.01)
        assertEquals(
            2 * DeviceCheck.secondsPerPhoto(ZoomEnhanceDetail.FAST, 300.0),
            DeviceCheck.secondsPerPhoto(ZoomEnhanceDetail.BALANCED, 300.0), 1e-9,
        )
    }

    @Test
    fun zoomEnhanceIsOfferedWhereItRunsInTime() {
        val check = DeviceCheck.zoomEnhance(200.0, ZoomEnhanceBackend.GPU, ZoomEnhanceDetail.MAX)
        assertEquals(FeatureSupport.AVAILABLE, check.support)
        assertEquals(ZoomEnhanceBackend.GPU, check.backend)
        assertNull(check.problem)
        // The estimate shown is for the level Auto picks on the phone.
        assertEquals(DeviceCheck.secondsPerPhoto(ZoomEnhanceDetail.MAX, 200.0), check.secondsPerPhoto!!, 1e-9)
    }

    @Test
    fun zoomEnhanceIsOffWhereEvenFastIsTooSlow() {
        // Just inside and just past 30 s for a Fast photo (2.56 s per probe tile).
        assertEquals(FeatureSupport.AVAILABLE, DeviceCheck.zoomEnhance(2500.0, ZoomEnhanceBackend.CPU, ZoomEnhanceDetail.FAST).support)
        val slow = DeviceCheck.zoomEnhance(2600.0, ZoomEnhanceBackend.CPU, ZoomEnhanceDetail.FAST)
        assertEquals(FeatureSupport.UNAVAILABLE, slow.support)
        assertEquals(ZoomEnhanceProblem.TOO_SLOW, slow.problem)
        // A slow Auto level alone does not turn it off: Fast still fits.
        assertEquals(FeatureSupport.AVAILABLE, DeviceCheck.zoomEnhance(2000.0, ZoomEnhanceBackend.CPU, ZoomEnhanceDetail.MAX).support)
    }

    @Test
    fun zoomEnhanceIsOffWhenTheTestDidNotRun() {
        for (ms in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val check = DeviceCheck.zoomEnhance(ms, null, ZoomEnhanceDetail.BALANCED)
            assertEquals(FeatureSupport.UNAVAILABLE, check.support)
            assertEquals(ZoomEnhanceProblem.FAILED, check.problem)
            assertNull(check.secondsPerPhoto)
        }
    }

    @Test
    fun aFailedCheckTurnsZoomEnhanceOffWhateverTheSwitchSays() {
        val on = UserPreferences(zoomEnhance = true)
        assertTrue(on.zoomEnhanceActive) // never checked: offered as before
        assertTrue(on.copy(zoomEnhanceSupport = FeatureSupport.AVAILABLE).zoomEnhanceActive)
        assertFalse(on.copy(zoomEnhanceSupport = FeatureSupport.UNAVAILABLE).zoomEnhanceActive)
        assertFalse(UserPreferences(zoomEnhanceSupport = FeatureSupport.AVAILABLE).zoomEnhanceActive)
    }

    @Test
    fun shortcutTargetFollowsWhatAndroidResolves() {
        val own = "com.fearmikey.camera"
        assertEquals(CameraShortcut.Target.THIS_APP, CameraShortcut.target(own, own))
        // Android's own "Open with" dialog: no default yet.
        assertEquals(CameraShortcut.Target.ASK, CameraShortcut.target("android", own))
        assertEquals(CameraShortcut.Target.ASK, CameraShortcut.target(null, own))
        assertEquals(CameraShortcut.Target.OTHER_APP, CameraShortcut.target("com.example.camera", own))
    }

    @Test
    fun gestureIsOnlyReportedOffWhenTheSettingsSaySo() {
        // Nothing readable: no warning.
        assertFalse(CameraShortcut.gestureOff(enabled = null, opens = null, legacyDisabled = null))
        // The older switch.
        assertFalse(CameraShortcut.gestureOff(null, null, legacyDisabled = 0))
        assertTrue(CameraShortcut.gestureOff(null, null, legacyDisabled = 1))
        // Android 16: its own switch and target win over the older key.
        assertFalse(CameraShortcut.gestureOff(enabled = 1, opens = 0, legacyDisabled = 1))
        assertFalse(CameraShortcut.gestureOff(enabled = 1, opens = null, legacyDisabled = null))
        assertTrue(CameraShortcut.gestureOff(enabled = 0, opens = 0, legacyDisabled = 0))
        assertTrue(CameraShortcut.gestureOff(enabled = 1, opens = 1, legacyDisabled = 0)) // opens the wallet
    }
}
