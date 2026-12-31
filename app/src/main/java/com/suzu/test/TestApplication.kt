package com.suzu.test

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.bumptech.glide.Glide
import com.suzu.test.accessibility.AccessibilityStateMonitor
import com.suzu.test.db.SuzuDatabase
import com.suzu.test.log.TestLog
import com.suzu.test.resource.LibraryRefurbish
import com.suzu.test.resource.ImportIdentityIndex
import com.suzu.test.resource.sync.SyncFileRecovery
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
    private var nextSendCleanup = 0L

    // Both entry points run on the main thread. Keep IO independent of the activity/IME lifetime.
    fun cleanExpiredSendsIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (now < nextSendCleanup) return
        nextSendCleanup = now + 10 * 60 * 1000L
        maintenanceScope.launch { CacheCleanManager.cleanExpired(this@TestApplication) }
    }

    override fun onCreate() {
        super.onCreate()
        // The token worker must not start a second database/library-maintenance instance.
        if (nativeTokenProcess) return
        TestLog.init(this)
        AccessibilityStateMonitor.init(this)

        // 回收上次进程异常结束后遗留的资源包导入暂存文件。
        maintenanceScope.launch {
            CacheCleanManager.cleanAbandonedImports(this@TestApplication)
        }
        maintenanceScope.launch {
            try {
                val db = SuzuDatabase.getInstance(this@TestApplication)
                SyncFileRecovery(this@TestApplication, db).recover()
                LibraryRefurbish(filesDir).run(db)
                ImportIdentityIndex(this@TestApplication, File(filesDir, "resources")).use { index ->
                    val dao = db.resourceDao()
                    CacheCleanManager.maintainLibrary(this@TestApplication, index, dao)
                    index.discoverSends(cacheDir, dao, pruneMissing = true)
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
