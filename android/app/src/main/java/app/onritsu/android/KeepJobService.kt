package app.onritsu.android

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import app.onritsu.android.data.isTransient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** A few times a day, on Wi-Fi: saves what is new on the server while all songs are to be kept on this phone. */
@SuppressLint("SpecifyJobSchedulerIdRange")
class KeepJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartJob(params: JobParameters): Boolean {
        val repository = (application as OnritsuApp).repository
        if (!repository.hasServerWork()) {
            update(this, isOn = false)
            return false
        }
        scope.launch {
            val failure = repository.syncFromServer().exceptionOrNull()
            repository.runTransfers { _, _ -> }
            jobFinished(params, failure?.isTransient() == true)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 1_800_000_003

        fun update(context: Context, isOn: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (!isOn) return scheduler.cancel(JOB_ID)
            // Scheduling it once more would start the time again.
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val builder = JobInfo.Builder(JOB_ID, ComponentName(context, KeepJobService::class.java))
                .setPeriodic(TimeUnit.HOURS.toMillis(6))
                .setPersisted(true)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(30), JobInfo.BACKOFF_POLICY_LINEAR)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            } else {
                // The server can be behind a VPN.
                val network = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                builder.setRequiredNetwork(network.build())
            }
            scheduler.schedule(builder.build())
        }
    }
}
