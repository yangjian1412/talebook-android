package com.talebook.app

import android.app.Application
import android.util.Log
import com.talebook.app.data.repository.SettingsRepository
import com.talebook.app.util.LauncherIconManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.talebook.app.data.api.RetrofitClient

class TalebookApp : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        // Readium 内部的 WebView JS 报错、手势日志都走 Timber；不种树就全被吞了，
        // 排查空白页、跨章节这类问题的时候一条都看不见。
        timber.log.Timber.plant(object : timber.log.Timber.DebugTree() {
            override fun createStackElementTag(element: StackTraceElement): String = "TaleJs"
        })
        RetrofitClient.initialize(this)
        applicationScope.launch {
            val repo = SettingsRepository(this@TalebookApp)
            val url = repo.serverUrl.first()
            RetrofitClient.updateBaseUrl(url)
        }
        // 桌面图标的组件状态和存的选项校对一次（3.4.6）：用户在系统设置里禁过组件、
        // 或换机恢复后组件没跟上，都在这里掰回来；本来就一致时 apply 什么都不做。
        applicationScope.launch(Dispatchers.IO) {
            val repo = SettingsRepository(this@TalebookApp)
            val iconId = repo.launcherIcon.first()
            runCatching { LauncherIconManager.apply(this@TalebookApp, iconId) }
                .onFailure { Log.w("TaleLauncherIcon", "apply icon=$iconId failed", it) }
        }
    }
}
