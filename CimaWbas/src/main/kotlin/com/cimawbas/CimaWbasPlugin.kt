package com.cimawbas

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class CimaWbasPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CimaWbasProvider())
    }
}
