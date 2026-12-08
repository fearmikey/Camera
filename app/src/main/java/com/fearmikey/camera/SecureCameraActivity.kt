package com.fearmikey.camera

/**
 * The camera over the lock screen: MainActivity in a secure session (no gallery, no full
 * settings, ends when it leaves the screen), declared in the manifest with showWhenLocked and
 * turnScreenOn so the system lets it in over the keyguard from the start. See the manifest
 * comment and [SecureLaunch].
 */
class SecureCameraActivity : MainActivity()
