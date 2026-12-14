package com.arablionz

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class ArabLionzPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ArabLionzProvider())
    }
}
