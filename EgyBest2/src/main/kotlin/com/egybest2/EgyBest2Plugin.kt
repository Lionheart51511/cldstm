package com.egybest2

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class EgyBest2Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(EgyBest2Provider())
    }
}
