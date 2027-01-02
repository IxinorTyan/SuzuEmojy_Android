package com.suzu.test.ui.exchange

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.suzu.test.R
import com.suzu.test.ui.cloud.CloudSession
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import com.suzu.test.databinding.ActivityExchangeBinding
import com.suzu.test.ui.cloud.CloudSyncActivity
import com.suzu.test.ui.export.ExportActivity
import com.suzu.test.ui.import.ImportActivity
import com.suzu.test.ui.lansync.LanSyncActivity

class ExchangeActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityExchangeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.header.onBack { finish() }
        binding.importStickers.setOnClickListener { startActivity(Intent(this, ImportActivity::class.java)) }
        binding.exportStickers.setOnClickListener { startActivity(Intent(this, ExportActivity::class.java)) }
        binding.lanSync.setOnClickListener { startActivity(Intent(this, LanSyncActivity::class.java)) }
        binding.cloudSync.setOnClickListener { startActivity(Intent(this, CloudSyncActivity::class.java)) }
        val detail = binding.cloudSync.findViewById<TextView>(R.id.actionDetail)
        val defaultDetail = detail.text
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloudSession.get(application).state.collect { state ->
                    detail.text = when {
                        state.conflicts.isNotEmpty() -> "待处理 " + state.conflicts.size + " 张"
                        state.reviewDeletes -> "需要确认删除"
                        else -> defaultDetail
                    }
                }
            }
        }
    }
}
