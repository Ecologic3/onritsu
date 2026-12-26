package app.onritsu.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import app.onritsu.android.data.TransferState
import app.onritsu.android.ui.transferLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the app running while songs are downloaded or uploaded. Without it Android freezes the app
 * a few seconds after others were opened over it. Starts the app again for what is left.
 */
@SuppressLint("SpecifyJobSchedulerIdRange")
class TransferJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repository get() = (application as OnritsuApp).repository
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        isRunning = true
        show(params, "Downloading", TransferState())
        work = scope.launch {
            val hasMore = repository.runTransfers { downloads, uploads ->
                if (downloads.isActive) show(params, "Downloading", downloads) else show(params, "Uploading", uploads)
            }
            isRunning = false
            if (repository.hasUnfinishedKeeping()) KeepJobService.goOn(this@TransferJobService)
            jobFinished(params, hasMore)
        }
        return true
    }

    /** The network is gone, or the time for this run is over. The transfers go on for as long as they can. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        isRunning = false
        // This one always runs on mobile data too, so it is not for songs that are only to be kept.
        if (repository.hasUnfinishedKeeping()) KeepJobService.goOn(this)
        return repository.hasUnfinishedDownloads()
    }

    override fun onDestroy() {
        scope.cancel()
        isRunning = false
        super.onDestroy()
    }

    private fun show(params: JobParameters, verb: String, state: TransferState) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !params.isUserInitiatedJob) return
        setNotification(params, NOTIFICATION_ID, notification(verb, state), JOB_END_NOTIFICATION_POLICY_REMOVE)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun notification(verb: String, state: TransferState): Notification {
        Util.ensureNotificationChannel(getSystemService(NotificationManager::class.java), CHANNEL_ID, getString(R.string.transfers))
        val open = Intent(this, MainActivity::class.java)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.media3_notification_small_icon)
            .setContentTitle(if (state.total == 0) verb else transferLabel(verb, state.total, state.done, state.failed))
            .setProgress(state.total, state.done + state.failed, state.total == 0)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        /** WorkManager counts up from 0 for the jobs of the widgets. */
        private const val JOB_ID = 1_800_000_001
        private const val NOTIFICATION_ID = 1_800
        private const val CHANNEL_ID = "transfers"

        /** Scheduling the job once more would stop the one that runs. */
        @Volatile
        private var isRunning = false

        fun schedule(context: Context) {
            if (isRunning) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Only allowed while the app is on the screen. Not subject to time limits or battery saving.
                val job = job(context).setUserInitiated(true).build()
                if (runCatching { scheduler.schedule(job) }.getOrNull() == JobScheduler.RESULT_SUCCESS) return
            }
            scheduler.schedule(job(context).build())
        }

        private fun job(context: Context): JobInfo.Builder {
            val builder = JobInfo.Builder(JOB_ID, ComponentName(context, TransferJobService::class.java))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            // The server can be in a home network without internet, or behind a VPN.
            val network = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            return builder.setRequiredNetwork(network)
        }
    }
}
