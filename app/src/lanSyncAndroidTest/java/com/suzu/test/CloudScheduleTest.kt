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
        val original = CloudSyncJobService.hours(app)
        try {
            for (hours in listOf(2, 24)) {
                CloudSyncJobService.schedule(app, hours)
                val job = jobs().single()
                assertTrue(job.isPeriodic && job.isPersisted)
                assertEquals(TimeUnit.HOURS.toMillis(hours.toLong()), job.intervalMillis)
                assertEquals(hours, CloudSyncJobService.hours(app))
            }
            CloudSyncJobService.schedule(app, 0)
            assertTrue(jobs().isEmpty())
        } finally {
            CloudSyncJobService.schedule(app, original)
        }
    }
}
