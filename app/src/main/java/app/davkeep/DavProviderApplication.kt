package app.davkeep

import android.app.Application
import com.google.android.material.color.DynamicColors
import app.davkeep.sync.SyncScheduler
import app.davkeep.ui.UiSyncWiring

/**
 * Installs cross-slice wiring on process start.
 *
 * A sync can begin with no screen ever having been opened — at boot, or on the framework's
 * own schedule — so wiring installed from an Activity would leave those runs unreported.
 * Process start is the only hook that covers both paths.
 *
 * [UiSyncWiring.install] is idempotent per process; the activities call it too, as a
 * cheap fallback.
 */
class DavProviderApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        UiSyncWiring.install(this)
        // The wallpaper's palette on Android 12 and later; the theme's brand colours below that.
        DynamicColors.applyToActivitiesIfAvailable(this)
        // Phones that ran an older build still carry a periodic job per authority whether or not
        // that authority has anything selected. The migration re-applies every Account's schedule
        // once, off this thread, so the calendar job that ran every 15 minutes with nothing to do
        // goes away without waiting for the user to touch a checkbox.
        SyncScheduler.migrateSchedulesOnce(this)
    }
}
