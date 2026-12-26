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
import app.onritsu.android.data.Prefs
import app.onritsu.android.data.isTransient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** A few times a day, on Wi-Fi unless mobile data is allowed: saves what is new on the server while all songs are to be kept on this phone. */
@SuppressLint("SpecifyJobSchedulerIdRange")
class KeepJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val work = HashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val repository = (application as OnritsuApp).repository
        if (!repository.hasServerWork()) {
            update(this, isOn = false)
            return false
        }
        work[params.jobId] = scope.launch {
            val failure = repository.syncFromServer().exceptionOrNull()
            // A server that did not answer has no songs either.
            val hasMore = failure == null && (repository.runTransfers { _, _ -> } || repository.hasUnfinishedKeeping())
            jobFinished(params, hasMore || failure?.isTransient() == true)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 1_800_000_003
        private const val GO_ON_JOB_ID = 1_800_000_004

        fun update(context: Context, isOn: Boolean) {
            if (isOn) {
                schedule(context, JOB_ID) {
                    setPeriodic(TimeUnit.HOURS.toMillis(6))
                    setBackoffCriteria(TimeUnit.MINUTES.toMillis(30), JobInfo.BACKOFF_POLICY_LINEAR)
                }
            } else {
                context.getSystemService(JobScheduler::class.java)?.run { listOf(JOB_ID, GO_ON_JOB_ID).forEach(::cancel) }
            }
        }

        /** As soon as there is a network for them, for songs that were interrupted. */
        fun goOn(context: Context) = schedule(context, GO_ON_JOB_ID) {
            setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        }

        /** Mobile data was allowed or not any more. A job keeps the network that it was scheduled with. */
        fun changeNetwork(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val (isOn, goesOn) = listOf(JOB_ID, GO_ON_JOB_ID).map { scheduler.getPendingJob(it) != null }
            update(context, isOn = false)
            if (isOn) update(context, isOn = true)
            if (goesOn) goOn(context)
        }

        private fun schedule(context: Context, id: Int, whenever: JobInfo.Builder.() -> Unit) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // Scheduling it once more would start the time again.
            if (scheduler.getPendingJob(id) != null) return
            val builder = JobInfo.Builder(id, ComponentName(context, KeepJobService::class.java)).setPersisted(true)
            builder.whenever()
            val isMobileDataAllowed = Prefs(context).syncOnMobileData
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                builder.setRequiredNetworkType(if (isMobileDataAllowed) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
            } else {
                // The server can be behind a VPN.
                val network = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (!isMobileDataAllowed) network.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                builder.setRequiredNetwork(network.build())
            }
            scheduler.schedule(builder.build())
        }
    }
}
