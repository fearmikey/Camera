package com.fearmikey.camera.data.repository

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.fearmikey.camera.domain.model.AppIcon
import com.fearmikey.camera.domain.model.ComponentState

/**
 * Reads and changes the launcher icon by enabling one [AppIcon] alias and disabling the rest.
 *
 * A choice made in Settings is only remembered ([request]) and applied once no activity of the
 * app is started any more ([applyPending], called by CameraApp): disabling the alias the app was
 * launched through makes the system remove that task, which closed the app in the middle of
 * Settings when the switch happened at once. DONT_KILL_APP keeps the process. The launcher picks
 * up the new icon a moment later; some launchers drop the home-screen shortcut, which then has to
 * be added again from the app list.
 */
class LauncherIconSwitcher(private val context: Context) {
    private val packageManager get() = context.packageManager

    /** The icon picked in Settings that is not applied yet (in memory: applied on leaving the app). */
    @Volatile
    private var pending: AppIcon? = null

    private fun component(icon: AppIcon) = ComponentName(context.packageName, context.packageName + icon.alias)

    private fun state(icon: AppIcon): ComponentState =
        when (packageManager.getComponentEnabledSetting(component(icon))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> ComponentState.ENABLED
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> ComponentState.DEFAULT
            else -> ComponentState.DISABLED
        }

    /** The icon the launcher shows now. */
    fun current(): AppIcon = AppIcon.current(::state)

    /** The icon Settings shows as chosen: the pending one, else [current]. */
    fun chosen(): AppIcon = pending ?: current()

    /** Remembers [icon] for [applyPending]; picking the icon already shown cancels a pending change. */
    fun request(icon: AppIcon) {
        pending = AppIcon.pendingAfterRequest(icon, current())
    }

    /** Applies a [request]ed icon; call only when none of the app's activities is started. */
    fun applyPending() {
        val icon = pending ?: return
        pending = null
        for ((alias, enable) in AppIcon.switchPlan(icon, ::state)) {
            packageManager.setComponentEnabledSetting(
                component(alias),
                // DEFAULT rather than ENABLED for the manifest's own choice keeps a fresh state.
                when {
                    enable && alias.enabledByDefault -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    enable -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                },
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}
