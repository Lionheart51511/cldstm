package com.cimastream

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class CimaStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CimaStreamProvider())
    }
}
