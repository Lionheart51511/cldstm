package com.moviztime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class MovizTimePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MovizTimeProvider())
    }
}
