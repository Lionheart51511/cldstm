package com.shofha

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class ShofhaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ShofhaProvider())
    }
}
