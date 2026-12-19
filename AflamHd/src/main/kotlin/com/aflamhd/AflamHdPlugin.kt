package com.aflamhd

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class AflamHdPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AflamHdProvider())
    }
}
