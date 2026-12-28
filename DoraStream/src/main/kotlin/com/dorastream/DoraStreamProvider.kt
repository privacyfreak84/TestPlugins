package com.dorastream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@CloudstreamPlugin
class DoraStreamProvider : Plugin() {
    override fun load(context: Context) {
        ActivityLog.init(context)
        CloudflareSession.init(context)
        SavedPages.init(context)
        AudioLanguage.init(context)
        val site = DoraStream()
        registerMainAPI(site)
        openSettings = { DoraStreamSettings.show(it, site) }
        if (CloudflareSession.earlyCheck && CloudflareSession.usedRecently) startCheckEarly(site)
    }

    private fun startCheckEarly(site: DoraStream) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            delay(APP_START_MS)
            runCatching { CloudflareHttp.prepare(site.checkUrl) }
        }
    }

    private companion object {
        /** Lets the app finish opening first. */
        const val APP_START_MS = 5_000L
    }
}
