package com.fearmikey.camera.ui.onboarding

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import com.fearmikey.camera.domain.model.CameraShortcut
import com.fearmikey.camera.domain.model.SecureLaunch

/** The camera one of the two double-press cases opens ([label]/[packageName] for another app). */
data class ShortcutHandler(
    val target: CameraShortcut.Target,
    val label: String? = null,
    val packageName: String? = null,
)

/**
 * What the power button's double press does right now: the camera it opens while the phone is
 * [unlocked] and from the lock screen ([locked]), and whether Android's settings say the
 * gesture is off or opens something else ([gestureOff]; false when that cannot be read).
 */
data class ShortcutStatus(
    val unlocked: ShortcutHandler,
    val locked: ShortcutHandler,
    val gestureOff: Boolean,
) {
    val allSet: Boolean
        get() = !gestureOff && unlocked.target == CameraShortcut.Target.THIS_APP &&
            locked.target == CameraShortcut.Target.THIS_APP
}

/** Reads and changes the double-press setup through the system (rules in [CameraShortcut]). */
object ShortcutSetup {
    // Settings.Secure keys (hidden but readable): Android 16's switch and target, and the older switch.
    private const val GESTURE_ENABLED = "double_tap_power_button_gesture_enabled"
    private const val GESTURE_OPENS = "double_tap_power_button_gesture"
    private const val LEGACY_GESTURE_DISABLED = "camera_double_tap_power_gesture_disabled"

    /** Android 16's page for the double press (hidden action; older versions have none). */
    private const val ACTION_DOUBLE_TAP_POWER_SETTINGS = "android.settings.action.DOUBLE_TAP_POWER_SETTINGS"

    fun read(context: Context): ShortcutStatus = ShortcutStatus(
        unlocked = handler(context, CameraShortcut.ACTION_STILL_IMAGE_CAMERA),
        locked = handler(context, SecureLaunch.ACTION_STILL_IMAGE_CAMERA_SECURE),
        gestureOff = CameraShortcut.gestureOff(
            enabled = secureInt(context.contentResolver, GESTURE_ENABLED),
            opens = secureInt(context.contentResolver, GESTURE_OPENS),
            legacyDisabled = secureInt(context.contentResolver, LEGACY_GESTURE_DISABLED),
        ),
    )

    /**
     * Who Android would open for [action]. Other cameras are visible to this through the
     * manifest's <queries> entries for the two actions.
     */
    private fun handler(context: Context, action: String): ShortcutHandler {
        val pm = context.packageManager
        @Suppress("DEPRECATION") // the flags overload is API 33; minSdk is 31
        val info = runCatching { pm.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY) }
            .getOrNull()?.activityInfo
        val target = CameraShortcut.target(info?.packageName, context.packageName)
        return if (target == CameraShortcut.Target.OTHER_APP && info != null) {
            ShortcutHandler(target, runCatching { info.applicationInfo.loadLabel(pm).toString() }.getOrNull(), info.packageName)
        } else {
            ShortcutHandler(target)
        }
    }

    private fun secureInt(resolver: ContentResolver, name: String): Int? =
        runCatching { Settings.Secure.getInt(resolver, name) }.getOrNull()

    /**
     * Brings up Android's "Open with" dialog for [action], where the user picks this app and
     * "Always". The launch that follows a choice of this app is not a real one: MainActivity
     * keeps its screen (single top) and a new activity closes itself (EXTRA_PICK_DEFAULT).
     */
    fun pickDefault(context: Context, action: String) {
        val intent = Intent(action)
            .putExtra(CameraShortcut.EXTRA_PICK_DEFAULT, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        start(context, intent)
    }

    /** The other camera's app info, where its "Open by default" choice can be cleared. */
    fun openAppInfo(context: Context, packageName: String) {
        start(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    /** Android's double-press page where there is one, else its settings. */
    fun openGestureSettings(context: Context) {
        if (!start(context, Intent(ACTION_DOUBLE_TAP_POWER_SETTINGS))) start(context, Intent(Settings.ACTION_SETTINGS))
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
