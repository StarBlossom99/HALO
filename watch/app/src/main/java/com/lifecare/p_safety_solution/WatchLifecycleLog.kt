package com.lifecare.p_safety_solution

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent text trail of the watch app's own lifecycle, for finding out WHY measurement stopped
 * after the fact -- a process kill leaves no in-memory trace and logcat is gone by the time anyone
 * looks. Same idea as the phone app's ServiceLifecycleLogger. Retrievable without the app via
 * `adb pull /sdcard/Android/data/com.safeshift.app/files/watch_service_log.txt`.
 *
 * What gets written: every service (re)start (`SERVICE_ONCREATE`, plus whether the system restarted
 * it after a kill), the previous process's recorded exit reason ([logPreviousExitReasons] -- the
 * OS's own answer to "who killed us": LOW_MEMORY / CRASH / USER_REQUESTED / ...), Health Sensor SDK
 * connect/end/failure and tracker errors/restarts, watchdog actions, and a periodic HEARTBEAT with
 * how stale each sensor stream is. A hard kill never runs onDestroy, so death can only be bounded
 * between the last HEARTBEAT and the next ONCREATE -- the exit reason is what pins the cause.
 */
object WatchLifecycleLog {
    private const val TAG = "WatchLifecycleLog"
    private const val FILE_NAME = "watch_service_log.txt"

    // Past this size the file keeps only its newest half -- heartbeats accumulate forever otherwise.
    private const val MAX_BYTES = 200_000L
    private const val PREFS = "watch_lifecycle_log"
    private const val KEY_LAST_EXIT_TS = "last_logged_exit_ts"
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA)

    @Synchronized
    fun log(context: Context, event: String) {
        Log.i(TAG, event)
        try {
            val app = context.applicationContext
            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            val file = File(dir, FILE_NAME)
            if (file.exists() && file.length() > MAX_BYTES) {
                val text = file.readText()
                file.writeText(text.substring(text.length / 2))
            }
            file.appendText("${timestampFormat.format(Date())} $event\n")
        } catch (e: Exception) {
            // Logging must never take the caller (a service lifecycle method) down with it.
            Log.w(TAG, "log($event) failed", e)
        }
    }

    /** Writes the OS's recorded reason for each previous process death not logged before (API 30+,
     * which is this app's minSdk). Called at every service start -- the new process is the first
     * place that can ask "why did the last one die". */
    fun logPreviousExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val app = context.applicationContext
            val manager = app.getSystemService(ActivityManager::class.java) ?: return
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val lastLogged = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            val fresh = manager.getHistoricalProcessExitReasons(app.packageName, 0, 5)
                .filter { it.timestamp > lastLogged }
                .sortedBy { it.timestamp }
            fresh.forEach {
                log(
                    app,
                    "PREV_EXIT at=${timestampFormat.format(Date(it.timestamp))} reason=${reasonName(it.reason)} " +
                        "status=${it.status} importance=${it.importance} desc=${it.description}",
                )
            }
            fresh.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong(KEY_LAST_EXIT_TS, it).apply() }
        } catch (e: Exception) {
            Log.w(TAG, "logPreviousExitReasons failed", e)
        }
    }

    // ApplicationExitInfo.REASON_* values, spelled out so this doesn't depend on which constants
    // the compile SDK exposes.
    private fun reasonName(reason: Int) = when (reason) {
        0 -> "UNKNOWN"
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }
}
