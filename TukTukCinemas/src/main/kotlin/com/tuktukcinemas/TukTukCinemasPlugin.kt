package com.tuktukcinemas

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TukTukCinemasPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TukTukCinemasProvider())
    }
}
