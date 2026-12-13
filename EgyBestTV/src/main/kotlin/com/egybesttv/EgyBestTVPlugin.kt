package com.egybesttv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EgyBestTVPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(EgyBestTVProvider())
    }
}
