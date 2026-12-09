package com.suzu.test.ui.library

import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.suzu.test.BuildConfig
import com.suzu.test.db.entity.ResourceEntity
import com.suzu.test.log.TestLog
import com.suzu.test.ime.sender.PngToGifConverter
import com.suzu.test.share.SharePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal object ResourceShareHelper {
    private const val MODULE = "ResourceShareHelper"

    fun shareLabel(context: Context): String =
        if (SharePreferences.useSingleFrameGif(context)) "分享（单帧 GIF）" else "分享（原图）"

    fun toggleFormat(context: Context) {
        val enabled = SharePreferences.toggleFormat(context)
        Toast.makeText(context, if (enabled) "已切换为单帧 GIF 分享" else "已切换为原图分享", Toast.LENGTH_SHORT).show()
    }

    fun share(activity: FragmentActivity, resource: ResourceEntity) {
        val useGif = SharePreferences.useSingleFrameGif(activity)
        activity.lifecycleScope.launch {
            try {
                val intent = withContext(Dispatchers.IO) {
                    prepareShareIntent(activity, resource, useGif)
                }
                activity.startActivity(SharePreferences.launchIntent(activity, intent))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TestLog.e(MODULE, "分享图片失败: ${e.message}", e)
                Toast.makeText(activity, "无法分享图片：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal fun prepareShareIntent(context: Context, resource: ResourceEntity, useGif: Boolean): Intent {
        val original = File(File(context.filesDir, "resources"), resource.filename)
        check(original.isFile) { "图片文件不存在" }
        // 动图保持原文件，避免单帧转换丢失动画。
        val convert = useGif && !resource.isAnimated && !resource.format.equals("gif", ignoreCase = true)
        val file = if (convert) {
            val sendDir = File(context.cacheDir, "send").apply { mkdirs() }
            File(sendDir, "share_${resource.fileMd5}.gif").also {
                // 图库分享保留原始尺寸，不沿用 IME 直发的一百万像素限制。
                if (!PngToGifConverter.isValidGif(it, Int.MAX_VALUE)) {
                    check(PngToGifConverter.convertPngToGif({ original.inputStream() }, it, Int.MAX_VALUE)) {
                        "单帧 GIF 转换失败，可长按分享切换原图"
                    }
                }
            }
        } else original
        val uri = FileProvider.getUriForFile(context, BuildConfig.FILE_PROVIDER_AUTHORITY, file)
        val mimeType = if (convert) "image/gif" else context.contentResolver.getType(uri)
            ?: when {
                resource.format.equals("gif", ignoreCase = true) -> "image/gif"
                resource.format.equals("webp", ignoreCase = true) -> "image/webp"
                resource.format.equals("jpg", ignoreCase = true) ||
                    resource.format.equals("jpeg", ignoreCase = true) -> "image/jpeg"
                else -> "image/png"
            }
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("suzu_resource_image", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
