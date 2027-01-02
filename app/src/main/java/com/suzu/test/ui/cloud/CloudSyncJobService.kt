package com.suzu.test.ui.cloud

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.TimeUnit

class CloudSyncJobService : JobService() {
    private var active: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        active = CoroutineScope(Dispatchers.Main).launch {
            CloudSession.get(application).scheduled()
            if (isActive) jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active?.cancel()
        return false // The next periodic run remains scheduled.
    }

    internal companion object {
        private const val ID = 0x5355

        // The persisted system job is the single source of truth for the selected interval.
        fun intervalMinutes(app: Application): Int {
            val job = app.getSystemService(JobScheduler::class.java)?.getPendingJob(ID) ?: return 0
            return TimeUnit.MILLISECONDS.toMinutes(job.intervalMillis).toInt()
        }

        fun schedule(app: Application, intervalMinutes: Int) {
            val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
            if (intervalMinutes == 0) return scheduler.cancel(ID)
            require(intervalMinutes >= 15)
            val job = JobInfo.Builder(ID, ComponentName(app, CloudSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.MINUTES.toMillis(intervalMinutes.toLong()), JobInfo.getMinFlexMillis())
                .setPersisted(true)
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) throw IOException("无法设置定时同步。")
        }
    }
}
