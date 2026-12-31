package com.suzu.test.share

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.appcompat.app.AppCompatDelegate
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.suzu.test.BuildConfig
import com.suzu.test.R
import com.suzu.test.ui.settings.SettingsOtherActivity
import com.suzu.test.ui.settings.DefaultShareAppsActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ShareTargetFlowTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val receiverPackage = runner.context.packageName
    private val fixtureClass = ShareReceiverFixture::class.java.name
    private val imageFile = File(context.cacheDir, "send/share-flow-test.png")
    private val prefs get() = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    @After fun clean() {
        prefs.edit().remove("default_share_apps").remove("default_share_package")
            .remove("default_share_label").commit()
        imageFile.delete()
    }

    private fun imageIntent(): Intent {
        imageFile.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff4488cc.toInt())
        imageFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val uri = FileProvider.getUriForFile(context, BuildConfig.FILE_PROVIDER_AUTHORITY, imageFile)
        return Intent(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra("resultPackage", context.packageName)
            .apply { clipData = ClipData.newRawUri("test", uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun fixture() = ShareApp(receiverPackage, "测试聊天", fixtureClass)

    private fun secondApp(): ShareApp = ShareTargets.queryApps(context)
        .first { it.packageName != receiverPackage }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("UI did not reach expected state", condition())
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        runner.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun dialogList(): ListView? = WindowInspector.getGlobalWindowViews()
        .lastOrNull { it.findViewById<ListView>(android.R.id.list) != null || descendants(it).any { view -> view is ListView } }
        ?.let { descendants(it).filterIsInstance<ListView>().firstOrNull() }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun shareGrid(): RecyclerView? = WindowInspector.getGlobalWindowViews().asReversed()
        .firstNotNullOfOrNull { it.findViewById<RecyclerView>(R.id.shareTargets) }

    private fun clickDialogButton(id: Int) = onMain {
        WindowInspector.getGlobalWindowViews().asReversed().firstNotNullOf { it.findViewById<Button>(id) }.performClick()
    }

    private fun screenshot(name: String) {
        runner.waitForIdleSync()
        SystemClock.sleep(400)
        val folder = File(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?: File(context.getExternalFilesDir(null), "share-review").absolutePath).apply { mkdirs() }
        val bitmap = runner.uiAutomation.takeScreenshot()
        File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun appSwitch(activity: DefaultShareAppsActivity, packageName: String): Switch? {
        val rows = activity.findViewById<ViewGroup>(R.id.llAppList)
        return (0 until rows.childCount).map { descendants(rows.getChildAt(it)) }
            .firstOrNull { children -> children.filterIsInstance<TextView>().any { it.text.toString() == packageName } }
            ?.filterIsInstance<Switch>()?.single()
    }

    @Test fun settingsUsesSharedPickerAndRefreshesSummaryOnReturn() {
        val monitor = runner.addMonitor(DefaultShareAppsActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(SettingsOtherActivity::class.java).use { scenario ->
                scenario.onActivity { it.findViewById<View>(R.id.btnDefaultShareApp).performClick() }
                val picker = runner.waitForMonitorWithTimeout(monitor, 5000) as DefaultShareAppsActivity
                runner.runOnMainSync {
                    assertNotNull(picker.findViewById<View>(R.id.etAppSearch))
                    assertNotNull(picker.findViewById<View>(R.id.llAppList))
                    SharePreferences.setTargets(context, listOf(fixture()))
                    picker.finish()
                }
                await {
                    var refreshed = false
                    scenario.onActivity {
                        refreshed = it.findViewById<TextView>(R.id.tvDefaultShareApp).text.toString() == "测试聊天"
                    }
                    refreshed
                }
            }
        } finally {
            runner.removeMonitor(monitor)
        }
    }

    @Test fun sharedAppPickerSavesSingleAndMultipleImmediatelyWithoutConfirmation() {
        SharePreferences.setTargets(context, emptyList())
        val second = secondApp()
        ActivityScenario.launch(DefaultShareAppsActivity::class.java).use { scenario ->
            await {
                var ready = false
                scenario.onActivity { ready = appSwitch(it, receiverPackage) != null }
                ready
            }
            scenario.onActivity { appSwitch(it, second.packageName)!!.performClick() }
            await { SharePreferences.targets(context).size == 1 }
            assertNull(onMain { dialogList() })
            val targeted = SharePreferences.launchIntent(context, imageIntent())
            assertEquals(Intent.ACTION_SEND, targeted.action)
            assertEquals(second.packageName, targeted.component!!.packageName)
            scenario.onActivity { appSwitch(it, receiverPackage)!!.performClick() }
            await { onMain { dialogList()?.adapter?.count == 2 } }
            onMain {
                val list = dialogList()!!
                val index = (0 until list.adapter.count).first { list.adapter.getItem(it).toString() == "测试好友" }
                list.performItemClick(list.getChildAt(index), index, list.adapter.getItemId(index))
            }
            await { SharePreferences.targets(context).size == 2 }
            assertNull(onMain { dialogList() })
            assertEquals(fixtureClass, SharePreferences.targets(context).first { it.packageName == receiverPackage }.activityName)
            screenshot("settings-multiple.png")
            scenario.recreate()
            await {
                var ready = false
                scenario.onActivity { ready = appSwitch(it, receiverPackage) != null }
                ready
            }
            scenario.onActivity {
                assertTrue(appSwitch(it, receiverPackage)!!.isChecked)
                assertTrue(appSwitch(it, second.packageName)!!.isChecked)
                val rows = it.findViewById<ViewGroup>(R.id.llAppList)
                assertTrue(descendants(rows.getChildAt(0)).filterIsInstance<Switch>().single().isChecked)
                it.findViewById<EditText>(R.id.etAppSearch).setText(receiverPackage)
                assertNotNull(appSwitch(it, receiverPackage))
                assertNull(appSwitch(it, second.packageName))
                it.findViewById<EditText>(R.id.etAppSearch).setText("")
                appSwitch(it, receiverPackage)!!.performClick()
                appSwitch(it, second.packageName)!!.performClick()
            }
            await { SharePreferences.targets(context).isEmpty() }
            assertEquals(Intent.ACTION_CHOOSER, SharePreferences.launchIntent(context, imageIntent()).action)
        }
    }

    @Test fun cancelEntrySelectionLeavesApplicationDisabled() {
        SharePreferences.setTargets(context, emptyList())
        ActivityScenario.launch(DefaultShareAppsActivity::class.java).use { scenario ->
            await {
                var ready = false
                scenario.onActivity { ready = appSwitch(it, receiverPackage) != null }
                ready
            }
            scenario.onActivity { appSwitch(it, receiverPackage)!!.performClick() }
            await { onMain { dialogList() != null } }
            clickDialogButton(android.R.id.button2)
            await {
                var disabled = false
                scenario.onActivity {
                    val switch = appSwitch(it, receiverPackage)!!
                    disabled = !switch.isChecked && switch.isEnabled
                }
                disabled
            }
            assertTrue(SharePreferences.targets(context).isEmpty())
        }
    }

    @Test fun pickerShowsOneIconPerAppAndForwardsReadableImageToConfiguredEntry() {
        val share = imageIntent()
        SharePreferences.setTargets(context, listOf(fixture(), secondApp()))
        var received: Intent? = null
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { received = intent; latch.countDown() }
        }
        context.registerReceiver(receiver, IntentFilter("com.suzu.test.SHARE_RECEIVED"), Context.RECEIVER_EXPORTED)
        try {
            ActivityScenario.launch<ShareTargetActivity>(SharePreferences.launchIntent(context, share)).use { scenario ->
                await {
                    var count = 0
                    onMain { count = shareGrid()?.adapter?.itemCount ?: 0 }
                    count == 2
                }
                scenario.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_NO }
                await {
                    var light = false
                    scenario.onActivity {
                        light = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_NO
                    }
                    light
                }
                screenshot("picker-light.png")
                scenario.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES }
                await {
                    var dark = false
                    scenario.onActivity {
                        dark = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    }
                    dark
                }
                screenshot("picker-dark.png")
                scenario.recreate()
                await {
                    var ready = false
                    onMain {
                        ready = shareGrid()?.findViewHolderForAdapterPosition(0) != null
                    }
                    ready
                }
                onMain {
                    val grid = shareGrid()!!
                    assertEquals(2, grid.adapter!!.itemCount)
                    assertEquals("测试聊天", grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.appName).text.toString())
                    grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
                }
                assertTrue("Receiver must read the granted URI", latch.await(5, TimeUnit.SECONDS))
                assertArrayEquals(imageFile.readBytes(), received!!.getByteArrayExtra("bytes"))
                assertEquals("image/png", received!!.getStringExtra("mime"))
                assertEquals(fixtureClass, received!!.getStringExtra("component"))
                assertEquals(received!!.getStringExtra("uri"), received!!.getStringExtra("clip"))
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test fun missingAppsAreNotAddedToPickerAndCancelDoesNotShare() {
        SharePreferences.setTargets(context, listOf(fixture(), ShareApp("missing.test.app", "未安装应用")))
        ActivityScenario.launch<ShareTargetActivity>(SharePreferences.launchIntent(context, imageIntent())).use { scenario ->
            await {
                var count = 0
                onMain { count = shareGrid()?.adapter?.itemCount ?: 0 }
                count == 1
            }
            onMain { WindowInspector.getGlobalWindowViews().asReversed()
                .firstNotNullOf { it.findViewById<View>(R.id.btnCancel) }.performClick() }
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test fun landscapePickerKeepsCardsAndCloseFullyVisible() {
        SharePreferences.setTargets(context, listOf(fixture(), secondApp()))
        ActivityScenario.launch<ShareTargetActivity>(SharePreferences.launchIntent(context, imageIntent())).use { scenario ->
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await {
                var ready = false
                scenario.onActivity {
                    ready = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        shareGrid()?.findViewHolderForAdapterPosition(1) != null
                }
                ready
            }
            onMain {
                val grid = shareGrid()!!
                val rect = Rect()
                repeat(2) { index ->
                    val card = grid.findViewHolderForAdapterPosition(index)!!.itemView
                    assertTrue(card.getGlobalVisibleRect(rect))
                    assertEquals("Share card must not be clipped", card.height, rect.height())
                    val name = card.findViewById<TextView>(R.id.appName)
                    assertTrue(name.getGlobalVisibleRect(rect))
                    assertEquals(name.height, rect.height())
                }
                val sheet = WindowInspector.getGlobalWindowViews().asReversed()
                    .first { it.findViewById<View>(R.id.shareTargets) != null }
                val close = sheet.findViewById<View>(R.id.btnCancel)
                assertTrue(close.getGlobalVisibleRect(rect))
                assertEquals(close.height, rect.height())
            }
            screenshot("picker-landscape.png")
            onMain { WindowInspector.getGlobalWindowViews().asReversed()
                .firstNotNullOf { it.findViewById<View>(R.id.btnCancel) }.performClick() }
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test fun forwardingKeepsTimAndTelegramPackageDirectedAndPreservesImageGrant() {
        val uri = android.net.Uri.parse("content://fixture/image")
        val source = ShareTargets.imageIntent(uri, "image/gif", "test").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        for (pkg in listOf("com.tencent.tim", "org.telegram.messenger")) {
            val result = ShareTargets.forwardingIntent(context.packageManager, source, pkg)
            assertEquals(pkg, result.`package`)
            assertNull(result.component)
            assertEquals("image/gif", result.type)
            assertEquals(uri, result.clipData!!.getItemAt(0).uri)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK, result.flags)
        }
        assertNull(source.`package`)
        assertNull(source.component)
    }

    @Test fun wechatPrefersFriendsAndUnknownAmbiguityRequiresConfiguration() {
        fun entry(pkg: String, name: String) = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = pkg; this.name = name }
        }
        val friends = entry("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
        val timeline = entry("com.tencent.mm", "com.tencent.mm.ui.tools.ShareToTimeLineUI")
        assertEquals(ComponentName("com.tencent.mm", friends.activityInfo.name),
            ShareTargets.selectComponent("com.tencent.mm", listOf(timeline, friends), timeline))
        val first = entry("unknown.app", "unknown.app.Friends")
        val second = entry("unknown.app", "unknown.app.Collection")
        assertNull(ShareTargets.selectComponent("unknown.app", listOf(first, second), null))
    }
}
