package com.fearmikey.camera.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureLaunchTest {
    @Test
    fun secureActionsAndTheLockScreenActivityStartASecureSession() {
        assertTrue(SecureLaunch.isSecure("android.media.action.STILL_IMAGE_CAMERA_SECURE", secureActivity = false))
        assertTrue(SecureLaunch.isSecure("android.media.action.IMAGE_CAPTURE_SECURE", secureActivity = false))
        assertTrue(SecureLaunch.isSecure(null, secureActivity = true))
    }

    @Test
    fun unlockedLaunchesAreNotSecure() {
        // The double press while unlocked sends plain STILL_IMAGE_CAMERA: the normal camera.
        assertFalse(SecureLaunch.isSecure("android.media.action.STILL_IMAGE_CAMERA", secureActivity = false))
        assertFalse(SecureLaunch.isSecure("android.intent.action.MAIN", secureActivity = false))
        assertFalse(SecureLaunch.isSecure(null, secureActivity = false))
    }

    @Test
    fun aStopBeforeTheCameraWasShownDoesNotEndTheSession() {
        // Seen on the emulator: create, start, resume, pause, stop within a second of the launch
        // over the keyguard; finishing there meant the camera never opened.
        assertFalse(SecureLaunch.finishOnStop(secure = true, hasBeenFocused = false))
        assertTrue(SecureLaunch.finishOnStop(secure = true, hasBeenFocused = true))
        assertFalse(SecureLaunch.finishOnStop(secure = false, hasBeenFocused = true))
    }
}
