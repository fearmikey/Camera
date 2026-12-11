package com.fearmikey.camera

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.fearmikey.camera.data.repository.LauncherIconSwitcher

class CameraApp : Application() {
    /** Settings > App icon; the change waits until the app is left (see LauncherIconSwitcher). */
    val iconSwitcher by lazy { LauncherIconSwitcher(this) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                started++
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                // Not on a rotation: the activity starts again right away.
                if (started == 0 && !activity.isChangingConfigurations) iconSwitcher.applyPending()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
