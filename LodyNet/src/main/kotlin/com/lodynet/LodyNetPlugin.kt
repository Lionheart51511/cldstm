package com.lodynet

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class LodyNetPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(LodyNetProvider())
    }
}
