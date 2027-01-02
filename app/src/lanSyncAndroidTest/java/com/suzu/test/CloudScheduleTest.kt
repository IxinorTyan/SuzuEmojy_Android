package com.suzu.test

import android.app.Application
import android.app.job.JobScheduler
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.ui.cloud.CloudSyncJobService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CloudScheduleTest {
    @Test fun replaceIntervalAndCancel() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        check(app.packageName.endsWith(".lansynctest"))
        val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
        fun jobs() = scheduler.allPendingJobs.filter { it.service.className == CloudSyncJobService::class.java.name }
        val original = CloudSyncJobService.intervalMinutes(app)
        try {
            for (minutes in listOf(120, 1440, 15, 37, 90, 4320)) {
                CloudSyncJobService.schedule(app, minutes)
                val job = jobs().single()
                assertTrue(job.isPeriodic && job.isPersisted)
                assertEquals(TimeUnit.MINUTES.toMillis(minutes.toLong()), job.intervalMillis)
                assertEquals(minutes, CloudSyncJobService.intervalMinutes(app))
            }
            CloudSyncJobService.schedule(app, 0)
            assertTrue(jobs().isEmpty())
        } finally {
            CloudSyncJobService.schedule(app, original)
        }
    }
}
