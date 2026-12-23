package com.allcast.update

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.allcast.AllcastApplication
import com.allcast.R
import com.allcast.session.CastNotifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The search for a newer release while the app is closed: about every [EVERY_MS] with a network (Android groups the
 * runs, and delays them while the phone sleeps), kept across restarts of the phone. A newer version gets one
 * notification, whose tap opens the app and its update window. Nothing is downloaded or installed here.
 */
object UpdateWatch {
    const val EVERY_MS = 5 * 3_600_000L
    const val JOB_ID = 51
    const val CHANNEL = "updates"
    const val NOTIFICATION_ID = 52
    private const val PREFS = "updates"
    private const val NOTIFIED = "notified"
    private const val TAG = "AllcastUpdate"

    /** Plans the search, unless it already is: planned again, its five hours would start over at each launch. */
    fun schedule(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        if (jobs.getPendingJob(JOB_ID)?.intervalMillis == EVERY_MS) return
        jobs.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(EVERY_MS)
                .setPersisted(true)
                .build(),
        )
    }

    /**
     * One search. Skipped while the app is on screen (it searches at its launch) or casts (the notification would show
     * on the TV): the next one tells. Each version is notified once.
     */
    suspend fun run(app: AllcastApplication, busy: Boolean = inUse()) {
        if (busy) return
        val info = try {
            app.updater.findNewer()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "background check: ${e.javaClass.simpleName}: ${e.message}")
            return
        } ?: return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(NOTIFIED, null) == info.tag) return
        // Turned off in Android's settings: not marked as told, so that turning them on again tells it.
        if (notify(app, info)) prefs.edit { putString(NOTIFIED, info.tag) }
    }

    /** On screen, or kept in front by the mirroring service. */
    private fun inUse(): Boolean {
        val me = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(me)
        return me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
    }

    private fun notify(context: Context, info: UpdateInfo): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.update_notif_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.update_notif_channel_desc)
            },
        )
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        nm.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setColor(context.getColor(R.color.notification_accent))
                .setContentTitle(context.getString(R.string.update_notif_title, info.version))
                .setContentText(context.getString(R.string.update_notif_text))
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
                .setContentIntent(CastNotifications.openApp(context, CastNotifications.OPEN_UPDATE))
                .setAutoCancel(true)
                .build(),
        )
        return true
    }

    /** The app is open: its own window tells of the update. */
    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}

/** Runs [UpdateWatch.run] when Android says so. A failed search waits for the next one. */
class UpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? AllcastApplication ?: return false
        scope.launch {
            try {
                runCatching { UpdateWatch.run(app) }.onFailure { if (it is CancellationException) throw it }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
