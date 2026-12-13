package com.vidbox

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class VidBoxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VidBoxProvider())
    }
}
