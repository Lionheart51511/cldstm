package com.onlinewrestling

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class OnlineWrestlingPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OnlineWrestlingProvider())
    }
}
