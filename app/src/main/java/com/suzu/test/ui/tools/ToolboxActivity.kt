package com.suzu.test.ui.tools

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.suzu.test.databinding.ActivityToolboxBinding
import com.suzu.test.ui.similar.SimilarityActivity

class ToolboxActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityToolboxBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.header.onBack { finish() }
        binding.similarity.setOnClickListener { startActivity(Intent(this, SimilarityActivity::class.java)) }
        binding.resize.setOnClickListener { startActivity(Intent(this, ResizeActivity::class.java)) }
    }
}
