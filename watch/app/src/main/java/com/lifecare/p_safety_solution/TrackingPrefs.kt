package com.lifecare.p_safety_solution

import android.content.Context

/**
 * Whether the user WANTS tracking on ("연동 시작" pressed and not yet "연동 해제"), persisted so it
 * survives the process being killed. [SamsungTrackingService.isRunning] only says whether the
 * service is alive right now -- when the OS kills the process that flips to false while the user's
 * intent is still "on", and every recovery path (e.g. [SamsungTrackingService.startIfEnabled])
 * needs this to know it should bring the service back. (Nothing writes it yet -- the Activity
 * toggle, boot receiver and phone-message wake-up that will use it are not wired up.)
 * Only an explicit "연동 해제" tap clears it.
 */
object TrackingPrefs {
    private const val PREFS = "tracking_state"
    private const val KEY_ENABLED = "tracking_enabled"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }
}
