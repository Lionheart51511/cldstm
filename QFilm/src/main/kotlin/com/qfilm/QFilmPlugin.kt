package com.qfilm

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class QFilmPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(QFilmProvider())
    }
}
