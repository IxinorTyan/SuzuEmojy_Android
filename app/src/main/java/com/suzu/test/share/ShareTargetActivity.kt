package com.suzu.test.share

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.suzu.test.databinding.ActivityShareTargetBinding
import com.suzu.test.databinding.ItemShareTargetBinding
import com.suzu.test.ui.components.SuzuSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShareTargetActivity : AppCompatActivity() {
    private data class Entry(val app: ShareApp, val component: ComponentName, val icon: Drawable)
    private lateinit var sheet: SuzuSheetDialog

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityShareTargetBinding.inflate(layoutInflater)
        val share = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)!!
        sheet = SuzuSheetDialog(this, "分享图片", share.clipData?.getItemAt(0)?.uri)
        sheet.setBody(binding.root)
        sheet.setOnDismissListener { if (!isChangingConfigurations) finish() }
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                SharePreferences.targets(this@ShareTargetActivity).mapNotNull { app ->
                    val component = ShareTargets.resolve(this@ShareTargetActivity, share, app)
                        ?: return@mapNotNull null
                    Entry(app, component, packageManager.getApplicationIcon(app.packageName))
                }
            }
            if (entries.isEmpty()) {
                Toast.makeText(this@ShareTargetActivity, "所选应用当前无法接收此图片", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val columns = minOf(4, maxOf(3, entries.size))
            binding.shareTargets.layoutManager = GridLayoutManager(this@ShareTargetActivity, columns)
            val tileWidth = (minOf(resources.displayMetrics.widthPixels, dp(560)) - dp(40)) / columns - dp(8)
            val rowHeight = entries.maxOf { entry ->
                val tile = ItemShareTargetBinding.inflate(layoutInflater)
                tile.appName.text = entry.app.label
                tile.root.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(tileWidth, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
                )
                tile.root.measuredHeight + dp(8)
            }
            binding.shareTargets.layoutParams.height = minOf(
                ((entries.size + columns - 1) / columns) * rowHeight + dp(4),
                (resources.displayMetrics.heightPixels * 0.6f).toInt()
            )
            binding.shareTargets.adapter = TargetAdapter(entries) { entry ->
                try {
                    startActivity(Intent(share).setPackage(entry.app.packageName).setComponent(entry.component))
                    sheet.dismiss()
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this@ShareTargetActivity, "该应用当前无法接收此图片", Toast.LENGTH_SHORT).show()
                }
            }
            sheet.show()
        }
    }

    override fun onDestroy() {
        if (::sheet.isInitialized) {
            sheet.setOnDismissListener(null)
            sheet.dismiss()
        }
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private class TargetAdapter(
        private val entries: List<Entry>,
        private val onClick: (Entry) -> Unit
    ) : RecyclerView.Adapter<TargetAdapter.Holder>() {
        class Holder(val binding: ItemShareTargetBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemShareTargetBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = entries.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = entries[position]
            holder.binding.appIcon.setImageDrawable(entry.icon)
            holder.binding.appName.text = entry.app.label
            holder.binding.root.setOnClickListener { onClick(entry) }
        }
    }
}
