package com.suzu.test

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import com.bumptech.glide.Glide
import com.suzu.test.accessibility.AccessibilityStateMonitor
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.log.TestLog
import com.suzu.test.resource.LibraryRefurbish
import com.suzu.test.resource.ImportIdentityIndex
import java.io.File
import com.suzu.test.storage.CacheCleanManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TestApplication : Application() {

    private val nativeTokenProcess by lazy {
        (if (Build.VERSION.SDK_INT >= 28) getProcessName() else {
            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.processName
        })?.endsWith(":wechat_token") == true
    }

    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // The token worker must not start a second database/library-maintenance instance.
        if (nativeTokenProcess) return
        TestLog.init(this)
        AccessibilityStateMonitor.init(this)

        // 回收上次进程异常结束后遗留的资源包导入暂存文件。
        maintenanceScope.launch {
            CacheCleanManager.cleanImportPreviewFiles(this@TestApplication)
            CacheCleanManager.cleanImportTempZipFiles(this@TestApplication)
        }
        maintenanceScope.launch {
            try {
                LibraryRefurbish(filesDir).run(SuzuDatabase.getInstance(this@TestApplication))
                ImportIdentityIndex(this@TestApplication, File(filesDir, "resources")).use { index ->
                    val dao = SuzuDatabase.getInstance(this@TestApplication).resourceDao()
                    index.warmGifs(dao)
                    index.discoverSends(cacheDir, dao)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                TestLog.e("LibraryRefurbish", "图库清洗暂停，下次启动继续", error)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (nativeTokenProcess) return
        Glide.get(this).trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (nativeTokenProcess) return
        Glide.get(this).clearMemory()
    }
}
