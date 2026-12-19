package com.dramacafe

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DramaCafePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DramaCafeProvider())
    }
}
