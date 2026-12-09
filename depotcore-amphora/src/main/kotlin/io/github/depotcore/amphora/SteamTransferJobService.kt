package io.github.depotcore.amphora

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import io.github.depotcore.amphora.bridge.R
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 14+ (API 34+) User-Initiated Data Transfer Job that anchors multi-GB Steam depot
 * downloads without Android 14/15's 6-hour `dataSync` FGS cap.
 *
 * Gracefully degrades when UIDT scheduling is refused (e.g., headless instrumentation / TCK).
 */
class SteamTransferJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val installId = params.extras.getString(EXTRA_INSTALL_ID) ?: return false
        val notifTitle = notificationTitle ?: getString(R.string.depotcore_notif_title)
        val title = params.extras.getString(EXTRA_TITLE).orEmpty().ifBlank { notifTitle }
        if (Build.VERSION.SDK_INT >= 34) {
            ensureChannel(this)
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(notifTitle)
                .setContentText(getString(R.string.depotcore_notif_downloading, title))
                .setOngoing(true)
                .build()
            setNotification(
                params,
                params.jobId,
                notification,
                JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }
        activeJobs[installId] = this to params
        if (!runningCheck(installId)) {
            activeJobs.remove(installId)
            return false
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val installId = params.extras.getString(EXTRA_INSTALL_ID)
        if (installId != null) activeJobs.remove(installId)
        return false
    }

    override fun onNetworkChanged(params: JobParameters) {
        // Required no-op on API 34+ UIDT jobs so framework does not log a missing override warning.
    }

    companion object {
        private const val TAG = "SteamTransferJob"
        private const val CHANNEL_ID = "steam_transfers"
        private const val EXTRA_INSTALL_ID = "install_id"
        private const val EXTRA_TITLE = "title"
        private const val JOB_ID_BASE = 0x53540000

        private val activeJobs = ConcurrentHashMap<String, Pair<SteamTransferJobService, JobParameters>>()

        @Volatile private var runningCheck: (String) -> Boolean = { false }

        @Volatile private var notificationTitle: String? = null

        @Volatile private var notificationChannelName: String? = null

        /** Creates a [SteamTransferAnchor] backed by this [JobService] and registers [isRunning]. */
        fun createAnchor(
            context: Context,
            notificationTitle: String? = null,
            channelName: String? = null,
            isRunning: (String) -> Boolean,
        ): SteamTransferAnchor {
            val appCtx = context.applicationContext
            runningCheck = isRunning
            if (!notificationTitle.isNullOrBlank()) this.notificationTitle = notificationTitle
            if (!channelName.isNullOrBlank()) this.notificationChannelName = channelName
            return object : SteamTransferAnchor {
                override fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean) =
                    startAnchor(appCtx, installId, title, estimatedBytes, allowMetered)

                override fun stop(installId: String) = stopAnchor(appCtx, installId)
            }
        }

        fun startAnchor(
            context: Context,
            installId: String,
            title: String,
            estimatedBytes: Long,
            allowMetered: Boolean,
        ) {
            if (Build.VERSION.SDK_INT < 34) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val jobId = jobIdFor(installId)
            val extras = PersistableBundle().apply {
                putString(EXTRA_INSTALL_ID, installId)
                putString(EXTRA_TITLE, title)
            }
            val network = if (allowMetered) {
                JobInfo.NETWORK_TYPE_ANY
            } else {
                JobInfo.NETWORK_TYPE_UNMETERED
            }
            val info = JobInfo.Builder(jobId, ComponentName(context, SteamTransferJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(network)
                .setEstimatedNetworkBytes(estimatedBytes.coerceAtLeast(1024L), 1024L)
                .setExtras(extras)
                .build()
            try {
                scheduler.schedule(info)
            } catch (e: RuntimeException) {
                Log.i(TAG, "UIDT job anchor skipped for $installId: ${e.message}")
            }
        }

        fun stopAnchor(context: Context, installId: String) {
            val pair = activeJobs.remove(installId)
            if (pair != null) {
                runCatching { pair.first.jobFinished(pair.second, false) }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(jobIdFor(installId)) }
            }
        }

        private fun jobIdFor(installId: String): Int = JOB_ID_BASE or (installId.hashCode() and 0xFFFF)

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                notificationChannelName ?: context.getString(R.string.depotcore_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
    }
}
