package app.onritsu.android

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Once a day, on Wi-Fi: gets a new version and installs it while the app is not used. Only declared in builds with updates of their own. */
@SuppressLint("SpecifyJobSchedulerIdRange")
class UpdateJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as OnritsuApp
        val updates = app.repository.updates
        if (updates == null || !app.repository.prefs.autoUpdate) return false
        scope.launch {
            var again = false
            try {
                val version = updates.look(download = true)
                if (version != null && !updates.needsUser(version)) {
                    if (app.isInUse) again = true else updates.install(version, ask = false)
                }
            } catch (_: Exception) {
                again = true
            }
            jobFinished(params, again)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 1_800_000_002

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // Scheduling it once more would start the day again.
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJobService::class.java))
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setBackoffCriteria(TimeUnit.MINUTES.toMillis(30), JobInfo.BACKOFF_POLICY_LINEAR)
                    .build(),
            )
        }
    }
}

/** Hears from Android how an installation went. A successful one has ended the app by then. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val repository = (context.applicationContext as OnritsuApp).repository
        val isAsked = intent.getBooleanExtra(EXTRA_ASK, false)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The app asks when it is opened the next time.
                if (!isAsked) repository.prefs.updateToConfirm = intent.getStringExtra(EXTRA_VERSION)
                val dialog = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (isAsked && dialog != null) context.startActivity(dialog.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            else -> if (isAsked) repository.reportUpdateFailure(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        }
    }

    companion object {
        const val EXTRA_ASK = "ask"
        const val EXTRA_VERSION = "version"
    }
}
