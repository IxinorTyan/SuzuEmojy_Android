package com.suzu.test.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.suzu.test.databinding.ActivitySettingsOtherBinding
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.log.TestLog
import com.suzu.test.share.SharePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsOtherActivity : AppCompatActivity() {

    companion object {
        private const val MODULE = "SettingsOther"
        private const val SP_NAME = "app_settings"
        private const val KEY_RECENT_LIMIT = "recent_history_limit"
        private const val DEFAULT_LIMIT = 40
        private const val KEY_CONVERT_PNG_TO_GIF = "convert_png_to_gif_on_send"
        private const val DEFAULT_CONVERT_PNG_TO_GIF = true
    }

    private lateinit var binding: ActivitySettingsOtherBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsOtherBinding.inflate(layoutInflater)
        setContentView(binding.root)

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            val baseBottom = (12 * resources.displayMetrics.density).toInt()
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottom + navBar.bottom)
            insets
        }

        binding.btnBack.setOnClickListener {
            finish()
        }

        val sp = getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        val currentLimit = sp.getInt(KEY_RECENT_LIMIT, DEFAULT_LIMIT)
        binding.etRecentLimit.setText(currentLimit.toString())

        val isConvertPngToGif = sp.getBoolean(KEY_CONVERT_PNG_TO_GIF, DEFAULT_CONVERT_PNG_TO_GIF)
        binding.switchConvertPngToGif.isChecked = isConvertPngToGif
        binding.switchConvertPngToGif.setOnCheckedChangeListener { _, isChecked ->
            sp.edit().putBoolean(KEY_CONVERT_PNG_TO_GIF, isChecked).apply()
            TestLog.i(MODULE, "已更新静态 PNG 转 GIF 开关: $isChecked")
        }

        setupCacheCleaner()
        binding.tvDefaultShareApp.text = SharePreferences.targetLabel(this)
        binding.btnDefaultShareApp.setOnClickListener { chooseDefaultShareApp() }
        installSettingsOtherDebugTools(binding.otherSettingsContent)

        binding.btnSaveSettings.setOnClickListener {
            val inputStr = binding.etRecentLimit.text.toString().trim()
            val parsed = inputStr.toIntOrNull()

            if (parsed == null || parsed < 1 || parsed > 100) {
                Toast.makeText(this, "请输入 1 到 100 之间的整数", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            sp.edit().putInt(KEY_RECENT_LIMIT, parsed).apply()
            TestLog.i(MODULE, "已保存常用表情上限: $parsed")

            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    val db = DatabaseProvider.getDatabase(applicationContext)
                    db.recentDao().trimHistory(parsed)
                    TestLog.i(MODULE, "已立即对数据库 recent_history 执行上限裁剪: $parsed")
                }
                Toast.makeText(this@SettingsOtherActivity, "设置已保存并生效", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshCacheSizeDisplay()
    }

    private fun chooseDefaultShareApp() {
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                listOf("image/*", "image/gif").flatMap { mimeType ->
                    packageManager.queryIntentActivities(
                        Intent(Intent.ACTION_SEND).apply { type = mimeType },
                        PackageManager.MATCH_DEFAULT_ONLY
                    )
                }.filter { it.activityInfo.packageName != packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .map {
                        val info = it.activityInfo.applicationInfo
                        info.packageName to info.loadLabel(packageManager).toString()
                    }.sortedBy { it.second.lowercase() }
            }
            val selected = apps.indexOfFirst { it.first == SharePreferences.targetPackage(this@SettingsOtherActivity) } + 1
            AlertDialog.Builder(this@SettingsOtherActivity)
                .setTitle("默认分享应用")
                .setSingleChoiceItems((listOf("每次选择") + apps.map { it.second }).toTypedArray(), selected) { dialog, which ->
                    val app = if (which == 0) null else apps[which - 1]
                    SharePreferences.setTarget(this@SettingsOtherActivity, app?.first, app?.second)
                    binding.tvDefaultShareApp.text = SharePreferences.targetLabel(this@SettingsOtherActivity)
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun setupCacheCleaner() {
        binding.btnCleanCache.setOnClickListener {
            lifecycleScope.launch {
                binding.btnCleanCache.isEnabled = false
                binding.tvCacheSizeDisplay.text = "当前缓存占用: 正在清理..."

                val result = withContext(Dispatchers.IO) {
                    com.suzu.test.storage.CacheCleanManager.cleanAll(applicationContext)
                }

                Toast.makeText(
                    this@SettingsOtherActivity,
                    "清理完成，已释放 ${com.suzu.test.storage.CacheCleanManager.formatSize(result.freedBytes)}",
                    Toast.LENGTH_SHORT
                ).show()

                refreshCacheSizeDisplay()
                binding.btnCleanCache.isEnabled = true
            }
        }
    }

    private fun refreshCacheSizeDisplay() {
        lifecycleScope.launch {
            binding.tvCacheSizeDisplay.text = "当前缓存占用: 正在计算..."
            val bytes = withContext(Dispatchers.IO) {
                com.suzu.test.storage.CacheCleanManager.getCacheSizeBytes(applicationContext)
            }
            binding.tvCacheSizeDisplay.text = "当前缓存占用: ${com.suzu.test.storage.CacheCleanManager.formatSize(bytes)}"
        }
    }
}
