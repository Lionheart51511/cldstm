package com.shooflive

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class ShoofLivePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ShoofLiveProvider())
    }
}
