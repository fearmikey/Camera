package com.fearmikey.camera.domain.model

/**
 * Rules for the camera launched over the lock screen (SecureCameraActivity).
 *
 * The power-button double press sends STILL_IMAGE_CAMERA_SECURE while the phone is locked and
 * plain STILL_IMAGE_CAMERA while it is unlocked. The secure session has no gallery or full
 * settings and ends as soon as it leaves the screen, so nothing outlives the lock screen.
 */
object SecureLaunch {
    const val ACTION_STILL_IMAGE_CAMERA_SECURE = "android.media.action.STILL_IMAGE_CAMERA_SECURE"
    const val ACTION_IMAGE_CAPTURE_SECURE = "android.media.action.IMAGE_CAPTURE_SECURE"

    /** A secure session: started as the lock-screen activity or with one of the *_SECURE actions. */
    fun isSecure(action: String?, secureActivity: Boolean): Boolean =
        secureActivity || action == ACTION_STILL_IMAGE_CAMERA_SECURE || action == ACTION_IMAGE_CAPTURE_SECURE

    /**
     * Whether onStop ends a secure session. Only once the camera has had the window focus, i.e.
     * the user has actually had it: launched over the keyguard, an activity can be resumed and
     * stopped again before it is shown (the keyguard's occlusion settling, the screen turning
     * on), and finishing on that stop closed the camera before it ever appeared.
     */
    fun finishOnStop(secure: Boolean, hasBeenFocused: Boolean): Boolean = secure && hasBeenFocused
}
