package com.cima4u

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class Cima4UPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Cima4UProvider())
    }
}
