package com.fearmikey.camera.domain.model

/** Whether a feature passed the phone's check (first-launch setup). Persisted by name. */
enum class FeatureSupport {
    /** Never checked on this phone: the feature is offered, as before the check existed. */
    UNKNOWN,
    AVAILABLE,
    UNAVAILABLE,
}

/** Why Zoom Enhance is not offered ([ZoomEnhanceCheck.problem]). */
enum class ZoomEnhanceProblem {
    /** The model did not load or its test run failed. */
    FAILED,

    /** Even the Fast detail level would take longer than [DeviceCheck.MAX_FAST_SECONDS]. */
    TOO_SLOW,
}

/**
 * The check of Zoom Enhance's network on this phone. [secondsPerPhoto] is the estimate for a
 * photo at the phone's Auto detail level on [backend] (an upper bound: far zoom shots feed the
 * network less than the level's budget); null when it did not run.
 */
data class ZoomEnhanceCheck(
    val support: FeatureSupport,
    val backend: ZoomEnhanceBackend? = null,
    val secondsPerPhoto: Double? = null,
    val problem: ZoomEnhanceProblem? = null,
)

/** What the rear camera offers (Camera2 characteristics); shown by the setup's check page. */
data class CameraFacts(
    /** Manual ISO and shutter (MANUAL_SENSOR): the manual controls, Night's and Astro's exposures. */
    val manualExposure: Boolean,
    /** RAW capture (RAW + JPEG). */
    val raw: Boolean,
    /** Fastest high-speed video rate (Slow motion); 0 = none. */
    val slowMotionFps: Int,
)

/** The result of the setup's device check. [camera] is null when no rear camera could be read. */
data class DeviceReport(
    val zoomEnhance: ZoomEnhanceCheck,
    val camera: CameraFacts?,
)

/** The steps of the device check, in the order they run. */
enum class DeviceCheckStep(val label: String) {
    CAMERA("Reading the camera's abilities"),
    ZOOM_ENHANCE("Testing AI upscaling"),
}

/**
 * Turns the device check's measurements into verdicts. Pure Kotlin so OnboardingTest runs on
 * the JVM; data/engine/DeviceChecker.kt does the measuring.
 */
object DeviceCheck {
    /**
     * Pixels of the tile zoom::probeBackend times (ZoomEnhanceNet.cpp: kProbeTile 128 plus
     * kPad 16 on each side).
     */
    const val PROBE_PIXELS = 160L * 160L

    /** A photo's tiles each carry a border of context that is run and thrown away. */
    const val TILE_OVERHEAD = 1.2

    /** Zoom Enhance is not offered when its smallest detail level would take longer than this. */
    const val MAX_FAST_SECONDS = 30.0

    /** Estimated seconds for a photo at [detail], from [probeMs] for the probe tile. */
    fun secondsPerPhoto(detail: ZoomEnhanceDetail, probeMs: Double): Double =
        probeMs / 1000.0 * detail.inputPixels / PROBE_PIXELS * TILE_OVERHEAD

    /**
     * @param probeMs the chosen [backend]'s time for the probe tile; null (or not positive) when
     *   the model did not load or the run failed.
     * @param autoDetail the detail level Auto picks on this phone ([ZoomEnhance.autoDetail]).
     */
    fun zoomEnhance(probeMs: Double?, backend: ZoomEnhanceBackend?, autoDetail: ZoomEnhanceDetail): ZoomEnhanceCheck {
        if (probeMs == null || !probeMs.isFinite() || probeMs <= 0.0) {
            return ZoomEnhanceCheck(FeatureSupport.UNAVAILABLE, problem = ZoomEnhanceProblem.FAILED)
        }
        val detail = if (autoDetail == ZoomEnhanceDetail.AUTO) ZoomEnhanceDetail.FAST else autoDetail
        val seconds = secondsPerPhoto(detail, probeMs)
        return if (secondsPerPhoto(ZoomEnhanceDetail.FAST, probeMs) > MAX_FAST_SECONDS) {
            ZoomEnhanceCheck(FeatureSupport.UNAVAILABLE, backend, seconds, ZoomEnhanceProblem.TOO_SLOW)
        } else {
            ZoomEnhanceCheck(FeatureSupport.AVAILABLE, backend, seconds)
        }
    }
}

/**
 * The power button's double press opens the camera app Android resolves
 * STILL_IMAGE_CAMERA (unlocked) and STILL_IMAGE_CAMERA_SECURE (locked) to. There is no API to
 * become that app: the user picks it in Android's "Open with" dialog ("Always"), once for each.
 */
object CameraShortcut {
    const val ACTION_STILL_IMAGE_CAMERA = "android.media.action.STILL_IMAGE_CAMERA"

    /** Marks a launch that only exists to bring up Android's "Open with" dialog (see MainActivity). */
    const val EXTRA_PICK_DEFAULT = "com.fearmikey.camera.extra.PICK_DEFAULT"

    /** Who a double press opens. */
    enum class Target {
        THIS_APP,

        /** Another camera is the default: its "Open by default" has to be cleared first. */
        OTHER_APP,

        /** No default yet: Android asks which camera to open. */
        ASK,
    }

    /**
     * @param resolvedPackage the package Android resolves the camera action to (null = none);
     *   "android" is the system's own "Open with" dialog.
     */
    fun target(resolvedPackage: String?, ownPackage: String): Target = when (resolvedPackage) {
        ownPackage -> Target.THIS_APP
        null, "android" -> Target.ASK
        else -> Target.OTHER_APP
    }

    /**
     * True when Android's settings say the double press does not open a camera. The values are
     * Settings.Secure's (null = not set or not readable): [enabled] and [opens] are Android
     * 16's double_tap_power_button_gesture_enabled and double_tap_power_button_gesture
     * (0 = camera, 1 = wallet); [legacyDisabled] is camera_double_tap_power_gesture_disabled.
     * Unknown counts as on: the setup only warns about what it can read.
     */
    fun gestureOff(enabled: Int?, opens: Int?, legacyDisabled: Int?): Boolean = when {
        enabled != null -> enabled == 0 || (opens != null && opens != 0)
        else -> legacyDisabled == 1
    }
}
