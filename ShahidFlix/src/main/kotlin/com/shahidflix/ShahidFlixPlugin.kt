package com.shahidflix

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class ShahidFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ShahidFlixProvider())
    }
}
