package com.watanflix

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class WatanFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(WatanFlixProvider())
    }
}
