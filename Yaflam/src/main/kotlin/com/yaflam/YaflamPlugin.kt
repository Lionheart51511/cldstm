package com.yaflam

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class YaflamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(YaflamProvider())
    }
}
