package com.hindyo

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class HindyoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HindyoProvider())
    }
}
