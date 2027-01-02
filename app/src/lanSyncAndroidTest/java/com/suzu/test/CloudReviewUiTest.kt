package com.suzu.test

import android.app.Application
import android.graphics.Bitmap
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.resource.sync.CloudPending
import com.suzu.test.ui.cloud.CloudCredentials
import com.suzu.test.ui.cloud.CloudSession
import com.suzu.test.ui.cloud.CloudStep
import com.suzu.test.ui.cloud.CloudSyncJobService
import com.suzu.test.ui.exchange.ExchangeActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CloudReviewUiTest {
    @Test fun exchangeShowsRestoredConflictsWithoutStartingSync() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext.applicationContext as Application
        check(app.packageName.endsWith(".lansynctest"))
        val vault = CloudCredentials(app)
        check(vault.load() == null && CloudSyncJobService.intervalMinutes(app) == 0)
        val instance = CloudSession::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val original = instance.get(null)
        val dir = File(app.filesDir, "resources").apply { mkdirs() }
        val file = File.createTempFile("cloud-review-", ".png", dir)
        try {
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val first = CloudPending("a", "1", file.name, listOf("开心"), listOf("常用"))
            val second = CloudPending("b", "2", "missing-${file.name}", listOf("困"), emptyList())
            vault.save(JSONObject().put("name", "S3 / synthetic").put("provider", "s3")
                .put("lastSync", System.currentTimeMillis()).put("status", "上次同步完成")
                .put("conflicts", JSONArray().put(first.json()).put(second.json())))
            instance.set(null, null)
            val session = CloudSession.get(app)
            runBlocking { withTimeout(5000) { session.state.first { it.step != CloudStep.BUSY } } }
            ActivityScenario.launch(ExchangeActivity::class.java).use { exchange ->
                exchange.onActivity {
                    val detail = it.findViewById<View>(R.id.cloudSync).findViewById<TextView>(R.id.actionDetail)
                    assertTrue(detail.isShown)
                    assertEquals("待处理 2 张", detail.text.toString())
                }
            }
            ActivityScenario.launch(ExchangeActivity::class.java).use { cloud ->
                cloud.onActivity {
                    it.findViewById<View>(R.id.cloudSync).performClick()
                    it.supportFragmentManager.executePendingTransactions()
                }
                fun awaitPreview() {
                    for (i in 1..100) {
                        var ready = false
                        cloud.onActivity { ready = !it.findViewById<View>(R.id.conflictProgress).isShown }
                        if (ready) return
                        Thread.sleep(25)
                    }
                    fail("Preview did not finish")
                }
                awaitPreview()
                cloud.onActivity {
                    assertEquals("上次同步完成", it.findViewById<TextView>(R.id.status).text.toString())
                    assertTrue(it.findViewById<View>(R.id.conflict).isShown)
                    assertNotNull(it.findViewById<ImageView>(R.id.conflictImage).drawable)
                    assertTrue(it.findViewById<TextView>(R.id.conflictDetails).text.contains("开心"))
                    it.findViewById<View>(R.id.nextConflict).performClick()
                }
                cloud.recreate()
                awaitPreview()
                cloud.onActivity {
                    assertNull(it.findViewById<ImageView>(R.id.conflictImage).drawable)
                    assertTrue(it.findViewById<View>(R.id.retryPreview).isShown)
                    assertTrue(it.findViewById<TextView>(R.id.conflictDetails).text.contains("困"))
                    assertTrue(it.findViewById<View>(R.id.action).isEnabled)
                    assertEquals(listOf(first, second), session.state.value.conflicts)
                    it.onBackPressedDispatcher.onBackPressed()
                    it.supportFragmentManager.executePendingTransactions()
                    assertTrue(it.findViewById<View>(R.id.cloudSync).isShown)
                }
            }
        } finally {
            instance.set(null, original)
            vault.clear()
            file.delete()
        }
    }
}
