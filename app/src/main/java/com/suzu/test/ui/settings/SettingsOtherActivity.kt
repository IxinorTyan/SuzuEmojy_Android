package com.suzu.test.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.suzu.test.databinding.ActivitySettingsOtherBinding
import com.suzu.test.db.DatabaseProvider
import com.suzu.test.log.TestLog
import com.suzu.test.resource.ImportSize
import com.suzu.test.resource.clean.ResourceCleaner
import com.suzu.test.share.SharePreferences
import com.suzu.test.ui.components.bindLimit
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

        binding.switchImportLimit.isChecked = ImportSize.read(this) < ResourceCleaner.MAX_SIDE
        binding.importLimit.root.isVisible = binding.switchImportLimit.isChecked
        binding.switchImportLimit.setOnCheckedChangeListener { _, enabled ->
            binding.importLimit.root.isVisible = enabled
            if (!enabled) ImportSize.save(this, ResourceCleaner.MAX_SIDE)
        }
        binding.importLimit.bindLimit(this) { side ->
            ImportSize.save(this, side)
            binding.switchImportLimit.isChecked = side < ResourceCleaner.MAX_SIDE
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
        }

        setupCacheCleaner()
        binding.btnDefaultShareApp.setOnClickListener {
            startActivity(Intent(this, DefaultShareAppsActivity::class.java))
        }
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
        binding.tvDefaultShareApp.text = SharePreferences.targetLabel(this)
        refreshCacheSizeDisplay()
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
