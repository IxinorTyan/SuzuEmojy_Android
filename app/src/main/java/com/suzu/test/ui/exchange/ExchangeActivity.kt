package com.suzu.test.ui.exchange

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentContainerView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.suzu.test.R
import com.suzu.test.ui.cloud.CloudSession
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import com.suzu.test.databinding.ActivityExchangeBinding
import com.suzu.test.ui.cloud.CloudSyncFragment
import com.suzu.test.ui.export.ExportActivity
import com.suzu.test.ui.import.ImportActivity
import com.suzu.test.ui.lansync.LanSyncActivity

class ExchangeActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FragmentContainerView(this).apply { id = R.id.exchangePages })
        if (savedInstanceState == null) supportFragmentManager.beginTransaction()
            .add(R.id.exchangePages, ExchangeFragment()).commitNow()
    }
}

internal fun Fragment.pushExchangePage(page: Fragment) {
    parentFragmentManager.beginTransaction().setReorderingAllowed(true)
        .replace(R.id.exchangePages, page).addToBackStack(null).commit()
}

class ExchangeFragment : Fragment(R.layout.activity_exchange) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = ActivityExchangeBinding.bind(view)
        binding.header.onBack { requireActivity().finish() }
        binding.importStickers.setOnClickListener { startActivity(Intent(requireContext(), ImportActivity::class.java)) }
        binding.exportStickers.setOnClickListener { startActivity(Intent(requireContext(), ExportActivity::class.java)) }
        binding.lanSync.setOnClickListener { startActivity(Intent(requireContext(), LanSyncActivity::class.java)) }
        binding.cloudSync.setOnClickListener { pushExchangePage(CloudSyncFragment()) }
        val detail = binding.cloudSync.findViewById<TextView>(R.id.actionDetail)
        val defaultDetail = detail.text
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloudSession.get(requireActivity().application).state.collect { state ->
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
