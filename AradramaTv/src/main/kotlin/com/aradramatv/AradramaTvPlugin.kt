package com.aradramatv

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class AradramaTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AradramaTvProvider())
    }
}
