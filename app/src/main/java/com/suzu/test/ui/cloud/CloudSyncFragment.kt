package com.suzu.test.ui.cloud

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.LinearLayout
import android.widget.Toast
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.suzu.test.R
import com.suzu.test.databinding.ActivityCloudSyncBinding
import com.suzu.test.databinding.DialogObjectStorageBinding
import com.suzu.test.databinding.DialogSyncIntervalBinding
import com.suzu.test.databinding.ItemHomeRecentThumbBinding
import com.suzu.test.resource.sync.CloudAction
import com.suzu.test.resource.sync.CloudPending
import com.suzu.test.ui.components.SuzuAction
import com.suzu.test.ui.components.SuzuActionMenu
import com.suzu.test.ui.exchange.pushExchangePage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

class CloudSyncFragment : Fragment(R.layout.activity_cloud_sync) {
    companion object {
        private val intervals = intArrayOf(0, 120, 1440)
        private val frequencies = arrayOf("仅手动", "每 2 小时", "每天一次", "自定义")

        private fun frequency(minutes: Int): String = frequencies.getOrNull(intervals.indexOf(minutes)) ?: when {
            minutes < 60 -> "每 ${minutes} 分钟"
            minutes % 60 == 0 -> "每 ${minutes / 60} 小时"
            else -> "每 ${minutes / 60} 小时 ${minutes % 60} 分钟"
        }
    }

    private val model by lazy { ViewModelProvider(this)[CloudSyncViewModel::class.java] }
    private var confirmation: AlertDialog? = null
    private var preview: Job? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = ActivityCloudSyncBinding.bind(view)
        binding.header.onBack { parentFragmentManager.popBackStack() }
        binding.create.setOnClickListener { open(GitHubLogin.CREATE) }
        binding.objectStorage.setOnClickListener { configureStorage() }
        binding.manage.setOnClickListener { manage() }
        binding.browse.setOnClickListener { pushExchangePage(CloudGalleryFragment()) }
        binding.schedule.setOnClickListener {
            val current = model.state.value.intervalMinutes
            val selected = intervals.indexOf(current).takeIf { it >= 0 } ?: frequencies.lastIndex
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("同步频率")
                .setSingleChoiceItems(frequencies, selected) { dialog, which ->
                    dialog.dismiss()
                    if (which == frequencies.lastIndex) customInterval(current) else model.setInterval(intervals[which])
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.action.setOnClickListener {
            val state = model.state.value
            when (state.step) {
                CloudStep.LOGIN -> model.login()
                CloudStep.CODE -> openCode(state)
                CloudStep.ACCESS -> model.checkOnReturn = open(state.url)
                CloudStep.CHECK -> model.checkAccess()
                CloudStep.SYNC -> model.sync()
                else -> Unit
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.state.collectLatest { state ->
                    binding.account.text = state.account.ifEmpty { "GitHub" }
                    binding.account.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        if (state.s3) R.drawable.ic_cloud_sync else R.drawable.ic_about_github, 0, 0, 0)
                    binding.status.text = state.message
                    binding.code.text = state.code
                    binding.code.isVisible = state.code.isNotEmpty()
                    binding.progress.isVisible = state.step == CloudStep.CODE ||
                        (state.step == CloudStep.BUSY && state.percent == null)
                    binding.transferProgress.isVisible = state.percent != null
                    state.percent?.let { binding.transferProgress.setProgressCompat(it, false) }
                    binding.lastSync.isVisible = state.lastSync > 0 && state.step != CloudStep.BUSY
                    if (binding.lastSync.isVisible) {
                        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR
                        binding.lastSync.text = "上次同步：" + DateUtils.formatDateTime(requireContext(), state.lastSync, flags)
                    }
                    binding.schedule.isVisible = state.step == CloudStep.SYNC && state.lastSync > 0
                    if (binding.schedule.isVisible) binding.frequency.text = frequency(state.intervalMinutes)
                    binding.action.text = state.step.action
                    binding.action.isVisible = state.step.action != null
                    binding.browse.isVisible = state.step == CloudStep.SYNC
                    binding.create.isVisible = state.canCreate
                    binding.objectStorage.isVisible = state.step == CloudStep.LOGIN && state.account.isEmpty()
                    binding.manage.isVisible = state.step != CloudStep.BUSY && state.step != CloudStep.CODE &&
                        (state.step != CloudStep.LOGIN || state.account.isNotEmpty())
                    if (state.step == CloudStep.CODE && model.openedCode != state.code) openCode(state)
                    if (state.step == CloudStep.RECONNECT || state.step == CloudStep.REVIEW) confirm(state)
                    preview?.cancel()
                    binding.conflict.isVisible = state.step == CloudStep.SYNC && state.conflicts.isNotEmpty()
                    if (binding.conflict.isVisible) showConflict(binding, state.conflicts, model.conflictIndex)
                    else binding.conflictImage.setImageDrawable(null)
                    val change = state.recent?.takeIf { state.step == CloudStep.SYNC }
                    binding.recent.isVisible = change != null
                    if (change != null) {
                        binding.recentTime.text = DateUtils.formatDateTime(requireContext(), change.time,
                            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                        binding.uploaded.text = "上传 ${change.uploaded} 张"
                        binding.downloaded.text = "下载 ${change.downloaded} 张"
                        binding.removed.text = "云端移除 ${change.removedCloud} 张　　本机移除 ${change.removedLocal} 张"
                        binding.uploadSamples.removeAllViews()
                        binding.downloadSamples.removeAllViews()
                        showSamples(binding.uploadSamples, change.uploadFiles)
                        showSamples(binding.downloadSamples, change.downloadFiles)
                    }
                }
            }
        }
    }

    override fun onPause() {
        preview?.cancel()
        super.onPause()
    }

    override fun onDestroyView() {
        confirmation?.dismiss()
        confirmation = null
        preview = null
        super.onDestroyView()
    }

    private fun confirm(state: CloudState) {
        if (confirmation?.isShowing == true) return
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setNegativeButton("取消") { _, _ -> model.cancelConfirmation() }
            .setOnCancelListener { model.cancelConfirmation() }
        val review = state.review
        if (review != null) {
            dialog.setTitle("确认移除图片？").setMessage(state.message)
                .setPositiveButton("仅确认本次") { _, _ -> model.approve(review) }
        } else {
            dialog.setTitle("重新同步图库？")
                .setMessage("云端图库已被清空。继续同步会将本机图片重新上传到 ${state.account}。")
                .setPositiveButton("重新同步") { _, _ -> model.sync(CloudAction.RECONNECT, state.generation) }
        }
        confirmation = dialog.show()
    }

    private fun showConflict(binding: ActivityCloudSyncBinding, items: List<CloudPending>, page: Int) {
        val index = page.coerceIn(items.indices)
        model.conflictIndex = index
        val item = items[index]
        binding.conflictTitle.text = "待处理  ${index + 1} / ${items.size}"
        binding.previousConflict.isVisible = index > 0
        binding.nextConflict.isVisible = index < items.lastIndex
        binding.previousConflict.setOnClickListener { showConflict(binding, items, index - 1) }
        binding.nextConflict.setOnClickListener { showConflict(binding, items, index + 1) }
        binding.conflictReason.text = if (item.localFile == null) "本机已删除，云端已修改" else "云端已删除，本机已修改"
        binding.conflictDetails.text = buildList {
            if (item.categories.isNotEmpty()) add("分组：" + item.categories.joinToString("、"))
            if (item.keywords.isNotEmpty()) add("关键词：" + item.keywords.joinToString("、"))
        }.joinToString("\n")
        binding.keepConflict.setOnClickListener { model.resolve(item, keep = true) }
        binding.deleteConflict.setOnClickListener { model.resolve(item, keep = false) }
        binding.retryPreview.setOnClickListener { showConflict(binding, items, index) }
        binding.retryPreview.isVisible = false
        binding.conflictImage.setImageDrawable(null)
        binding.conflictProgress.isVisible = true
        preview?.cancel()
        preview = viewLifecycleOwner.lifecycleScope.launch {
            val image = try {
                model.preview(item)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            binding.conflictProgress.isVisible = false
            binding.retryPreview.isVisible = image == null
            if (image != null) binding.conflictImage.setImageBitmap(image)
        }
    }

    private suspend fun showSamples(strip: LinearLayout, names: List<String>) {
        val dir = requireContext().filesDir
        val files = withContext(Dispatchers.IO) {
            names.map { File(dir, "resources/$it") }.filter { it.isFile }
        }
        val size = (32 * resources.displayMetrics.density).toInt()
        for (file in files) {
            val thumb = ItemHomeRecentThumbBinding.inflate(layoutInflater, strip, false)
            thumb.root.layoutParams.width = size
            thumb.root.foreground = null
            thumb.ivRecentThumb.contentDescription = file.name
            strip.addView(thumb.root)
            Glide.with(this).asBitmap().load(file).override(size).diskCacheStrategy(DiskCacheStrategy.NONE)
                .into(thumb.ivRecentThumb)
        }
    }

    private fun manage() {
        val state = model.state.value
        val actions = mutableListOf(SuzuAction("disconnect", "断开连接", R.drawable.ic_close_24) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("断开连接？")
                .setNegativeButton("取消", null)
                .setPositiveButton("断开连接") { _, _ -> model.disconnect() }
                .show()
        })
        if (state.step == CloudStep.SYNC) {
            actions.add(SuzuAction("clear", "清空云端图库", R.drawable.ic_batch_delete, destructive = true) {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("清空云端图库？")
                    .setMessage("将清空 ${state.account} 中的云端图库。本机图片会保留，清空操作无法撤销。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空云端图库") { _, _ -> model.sync(CloudAction.CLEAR) }
                    .show()
            })
        }
        SuzuActionMenu.show(requireContext(), "管理", actions)
    }

    private fun customInterval(current: Int) {
        val form = DialogSyncIntervalBinding.inflate(layoutInflater)
        form.hours.setText((current / 60).toString())
        form.minutes.setText((current % 60).toString())
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle("自定义同步间隔").setView(form.root)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val hours = form.hours.text.toString().toIntOrNull() ?: 0
            val minutes = form.minutes.text.toString().toIntOrNull() ?: 0
            val total = hours * 60 + minutes
            if (minutes > 59 || total < 15) {
                form.minutes.error = if (minutes > 59) "分钟应为 0–59" else "最短间隔为 15 分钟"
                form.minutes.requestFocus()
                return@setOnClickListener
            }
            model.setInterval(total)
            dialog.dismiss()
        }
    }

    private fun configureStorage() {
        val form = DialogObjectStorageBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle("S3 兼容存储").setView(form.root)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val raw = form.endpoint.text.toString().trim()
            val address = if (raw.matches(Regex("[0-9a-fA-F]{32}")))
                "https://${raw.lowercase()}.r2.cloudflarestorage.com" else raw
            val uri = runCatching { URI(address) }.getOrNull()
            if (uri?.scheme != "https" || uri.host == null || uri.userInfo != null ||
                uri.rawPath !in listOf("", "/") || uri.query != null || uri.fragment != null) {
                form.endpoint.error = "请输入 HTTPS 端点，不包含桶名或路径。"
                form.endpoint.requestFocus()
                return@setOnClickListener
            }
            val bucket = form.bucket.text.toString().trim()
            if (!bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))) {
                form.bucket.error = "请输入存储桶名称。"
                form.bucket.requestFocus()
                return@setOnClickListener
            }
            for (field in listOf(form.accessKey, form.secretKey)) {
                if (field.text.isNullOrBlank()) {
                    field.error = "请填写密钥。"
                    field.requestFocus()
                    return@setOnClickListener
                }
            }
            model.saveStorage("https://" + uri.rawAuthority.lowercase(),
                form.region.text.toString().trim().ifEmpty { "auto" }, bucket,
                form.accessKey.text.toString().trim(), form.secretKey.text.toString().trim())
            dialog.dismiss()
        }
    }

    override fun onResume() {
        super.onResume()
        if (model.checkOnReturn) {
            model.checkOnReturn = false
            model.checkAccess()
        }
    }

    private fun openCode(state: CloudState) {
        model.openedCode = state.code
        requireContext().getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("GitHub", state.code))
        open(state.url)
    }

    private fun open(url: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(requireContext(), "找不到可用的浏览器。", Toast.LENGTH_SHORT).show()
        false
    }
}
