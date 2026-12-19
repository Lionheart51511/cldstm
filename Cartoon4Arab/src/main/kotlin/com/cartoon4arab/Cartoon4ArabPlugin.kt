package com.cartoon4arab

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class Cartoon4ArabPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Cartoon4ArabProvider())
    }
}
