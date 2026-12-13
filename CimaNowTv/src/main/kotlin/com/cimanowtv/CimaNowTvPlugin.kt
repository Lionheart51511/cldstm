package com.cimanowtv

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class CimaNowTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CimaNowTvProvider())
    }
}
