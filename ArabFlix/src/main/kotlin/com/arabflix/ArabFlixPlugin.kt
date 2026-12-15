package com.arabflix

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class ArabFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ArabFlixProvider())
    }
}
