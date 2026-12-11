package com.suzu.test.ui.library

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bumptech.glide.gifdecoder.GifHeaderParser
import com.suzu.test.R
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.ime.sender.PngToGifConverter
import com.suzu.test.share.SharePreferences
import com.suzu.test.share.ShareApp
import com.suzu.test.share.ShareTargetActivity
import com.suzu.test.ui.settings.SettingsOtherActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ResourceShareTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = mutableListOf<File>()
    private val insertedIds = mutableListOf<Long>()
    private val prefs get() = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    @Before fun resetSharePreferences() {
        prefs.edit().remove("share_single_frame_gif").remove("default_share_package")
            .remove("default_share_label").remove("default_share_apps").commit()
    }

    @After fun cleanFixtures() = runBlocking {
        insertedIds.forEach { DatabaseProvider.getDatabase(context).resourceDao().deleteById(it) }
        files.forEach { it.delete() }
        resetSharePreferences()
    }

    private fun image(format: String = "png", width: Int = 32, height: Int = 24): ResourceEntity {
        val token = "share_test_${UUID.randomUUID()}"
        val file = File(context.filesDir, "resources/$token.$format")
        file.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xffff8800.toInt())
        bitmap.setPixel(0, 0, 0)
        val compression = when (format) {
            "jpg" -> Bitmap.CompressFormat.JPEG
            "webp" -> Bitmap.CompressFormat.WEBP_LOSSLESS
            else -> Bitmap.CompressFormat.PNG
        }
        file.outputStream().use { assertTrue(bitmap.compress(compression, 100, it)) }
        bitmap.recycle()
        files += file
        files += File(context.cacheDir, "send/share_$token.gif")
        return ResourceEntity(
            filename = file.name, format = format, isAnimated = false, syncKey = token,
            pixelMd5 = null, fileMd5 = token, width = width, height = height, byteSize = file.length()
        )
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri = intent.getParcelableExtra(Intent.EXTRA_STREAM)!!

    private fun bytes(intent: Intent) = context.contentResolver.openInputStream(stream(intent))!!.use { it.readBytes() }

    @Test fun staticFormatsShareAsSingleFrameGifWithReadableUri() {
        assertFalse(SharePreferences.useSingleFrameGif(context))
        for (format in listOf("png", "jpg", "webp")) {
            val resource = image(format)
            val intent = ResourceShareHelper.prepareShareIntent(context, resource, true)
            assertEquals(Intent.ACTION_SEND, intent.action)
            assertEquals("image/gif", intent.type)
            assertEquals(stream(intent), intent.clipData!!.getItemAt(0).uri)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            val header = GifHeaderParser().setData(bytes(intent)).parseHeader()
            assertEquals(0, header.status)
            assertEquals(1, header.numFrames)
            assertEquals(32, header.width)
            assertEquals(24, header.height)
            val decoded = BitmapFactory.decodeByteArray(bytes(intent), 0, bytes(intent).size)!!
            if (format != "jpg") assertEquals(0, decoded.getPixel(0, 0) ushr 24)
            decoded.recycle()
        }
    }

    @Test fun largeStaticImageAlsoSharesGifWithoutChangingDimensions() {
        val intent = ResourceShareHelper.prepareShareIntent(context, image(width = 1200, height = 1000), true)
        val header = GifHeaderParser().setData(bytes(intent)).parseHeader()
        assertEquals(1, header.numFrames)
        assertEquals(1200, header.width)
        assertEquals(1000, header.height)
    }

    @Test fun originalModeSharesUnmodifiedBytesAndMimeType() {
        for (format in listOf("png", "jpg", "webp")) {
            val resource = image(format)
            val intent = ResourceShareHelper.prepareShareIntent(context, resource, false)
            assertEquals(if (format == "jpg") "image/jpeg" else "image/$format", intent.type)
            assertArrayEquals(File(context.filesDir, "resources/${resource.filename}").readBytes(), bytes(intent))
        }
    }

    @Test fun animatedFilesKeepOriginalBytes() {
        val resource = image()
        val animated = resource.copy(isAnimated = true)
        val intent = ResourceShareHelper.prepareShareIntent(context, animated, true)
        assertArrayEquals(File(context.filesDir, "resources/${resource.filename}").readBytes(), bytes(intent))

        val gifFile = File(context.filesDir, "resources/${resource.syncKey}.gif")
        val singleFrame = ByteArrayOutputStream().also { output ->
            val encoder = PngToGifConverter.SingleFrameGifEncoder()
            assertTrue(encoder.start(output, 32, 24))
            assertTrue(encoder.addFrame(IntArray(32 * 24) { 0xffff0000.toInt() }))
            assertTrue(encoder.finish())
        }.toByteArray()
        val frameStart = 13 + 3 * (2 shl (singleFrame[10].toInt() and 7))
        val frame = singleFrame.copyOfRange(frameStart, singleFrame.lastIndex)
        gifFile.writeBytes(singleFrame.copyOfRange(0, singleFrame.lastIndex) + frame + byteArrayOf(0x3b))
        files += gifFile
        val gif = resource.copy(filename = gifFile.name, format = "gif", isAnimated = true)
        for (useGif in listOf(true, false)) {
            val share = ResourceShareHelper.prepareShareIntent(context, gif, useGif)
            assertEquals("image/gif", share.type)
            assertArrayEquals(gifFile.readBytes(), bytes(share))
            assertEquals(2, GifHeaderParser().setData(bytes(share)).parseHeader().numFrames)
        }
    }

    @Test fun formatTogglePersistsAndCanSwitchBack() {
        assertFalse(SharePreferences.useSingleFrameGif(context))
        assertTrue(SharePreferences.toggleFormat(context))
        assertTrue(SharePreferences.useSingleFrameGif(context.createConfigurationContext(context.resources.configuration)))
        assertFalse(SharePreferences.toggleFormat(context))
    }

    @Test fun defaultSharesPngWithoutConversionAndKeepsExplicitFormatChoice() {
        val resource = image()
        assertFalse(SharePreferences.useSingleFrameGif(context))
        val shared = ResourceShareHelper.prepareShareIntent(context, resource, SharePreferences.useSingleFrameGif(context))
        assertEquals("image/png", shared.type)
        assertArrayEquals(File(context.filesDir, "resources/${resource.filename}").readBytes(), bytes(shared))
        prefs.edit().putBoolean("share_single_frame_gif", true).commit()
        assertTrue(SharePreferences.useSingleFrameGif(context))
    }

    @Test fun defaultApplicationSkipsChooserAndCanBeCleared() {
        val share = ResourceShareHelper.prepareShareIntent(context, image(), true)
        assertEquals(Intent.ACTION_CHOOSER, SharePreferences.launchIntent(context, share).action)
        val receiver = context.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_SEND).apply { type = share.type }, 0
        ).first { it.activityInfo.exported && it.activityInfo.packageName != context.packageName }
        val packageName = receiver.activityInfo.packageName
        SharePreferences.setTargets(context, listOf(ShareApp(packageName, "测试应用", receiver.activityInfo.name)))
        val targeted = SharePreferences.launchIntent(context, share)
        assertEquals(Intent.ACTION_SEND, targeted.action)
        assertEquals(packageName, targeted.`package`)
        assertNotNull(targeted.component)
        assertEquals("测试应用", SharePreferences.targetLabel(context))
        assertEquals(share.type, targeted.type)
        assertEquals(stream(share), stream(targeted))
        assertEquals(share.clipData!!.getItemAt(0).uri, targeted.clipData!!.getItemAt(0).uri)
        assertEquals(share.flags, targeted.flags)
        SharePreferences.setTargets(context, emptyList())
        assertTrue(SharePreferences.targets(context).isEmpty())
        assertEquals("每次选择", SharePreferences.targetLabel(context))
        assertEquals(Intent.ACTION_CHOOSER, SharePreferences.launchIntent(context, share).action)
    }

    @Test fun multipleApplicationsUseOnlySuzuPickerAndKeepImageGrant() {
        val share = ResourceShareHelper.prepareShareIntent(context, image(), true)
        val apps = listOf(ShareApp("com.example.one", "应用一"), ShareApp("com.example.two", "应用二"))
        SharePreferences.setTargets(context, apps)
        assertEquals(apps, SharePreferences.targets(context.createConfigurationContext(context.resources.configuration)))
        assertEquals("应用一、应用二", SharePreferences.targetLabel(context))
        val picker = SharePreferences.launchIntent(context, share)
        assertEquals(ShareTargetActivity::class.java.name, picker.component!!.className)
        assertEquals(share.flags, picker.flags)
        assertEquals(stream(share), picker.clipData!!.getItemAt(0).uri)
        @Suppress("DEPRECATION")
        val forwarded = picker.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(stream(share), stream(forwarded))
        assertEquals(share.type, forwarded.type)
    }

    @Test fun previousSingleSelectionSurvivesUpgradeAndCanBeReplaced() {
        prefs.edit().putString("default_share_package", "com.example.old")
            .putString("default_share_label", "原应用").commit()
        assertEquals(listOf(ShareApp("com.example.old", "原应用")), SharePreferences.targets(context))
        SharePreferences.setTargets(context, listOf(ShareApp("com.example.new", "新应用")))
        assertEquals(listOf(ShareApp("com.example.new", "新应用")), SharePreferences.targets(context))
        assertFalse(prefs.contains("default_share_package"))
        SharePreferences.setTargets(context, emptyList())
        assertTrue(SharePreferences.targets(context).isEmpty())
    }

    @Test fun detailShareButtonLongPressTogglesWithoutLaunchingShare(): Unit = runBlocking {
        val resource = image()
        val id = DatabaseProvider.getDatabase(context).resourceDao().insert(resource)
        insertedIds += id
        val intent = Intent(context, ResourceDetailActivity::class.java)
            .putExtra(ResourceDetailActivity.EXTRA_RESOURCE_IDS, longArrayOf(id))
        ActivityScenario.launch<ResourceDetailActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val button = activity.findViewById<View>(R.id.btnDetailShare)
                assertTrue(button.performLongClick())
                assertTrue(SharePreferences.useSingleFrameGif(activity))
                assertEquals("分享（单帧 GIF）", button.contentDescription)
                assertTrue(button.performLongClick())
                assertFalse(SharePreferences.useSingleFrameGif(activity))
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals("分享（原图）", activity.findViewById<View>(R.id.btnDetailShare).contentDescription)
            }
        }
    }

    @Test fun otherSettingsShowsSavedDefaultApplication() {
        SharePreferences.setTargets(context, listOf(ShareApp("com.example.chat", "测试应用")))
        ActivityScenario.launch(SettingsOtherActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("测试应用", activity.findViewById<android.widget.TextView>(R.id.tvDefaultShareApp).text.toString())
                assertTrue(activity.findViewById<View>(R.id.btnDefaultShareApp).hasOnClickListeners())
            }
        }
    }
}
