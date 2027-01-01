package crate.app.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import crate.app.graph
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A few times a day: sync, and fetch new songs for the playlists kept on this phone. */
class KeepUpJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = graph.scope.launch {
            graph.weekly.ifDue()
            graph.crate.step()
            graph.diaries.send()
            graph.sync.sync().join()
            graph.sync.syncOthers()
            // Downloads run inside this job's own time, which needs no notification.
            while (graph.downloads.isBusy) delay(2_000)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    companion object {
        private const val ID = 7

        fun schedule(context: Context, wifiOnly: Boolean) {
            val network = if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(ID)?.networkType == network) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, KeepUpJob::class.java))
                    .setPeriodic(6 * 3600_000L).setRequiredNetworkType(network).setPersisted(true).build(),
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)
    }
}
