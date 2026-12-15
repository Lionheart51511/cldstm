package com.qissateshq

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class QissatEshqPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(QissatEshqProvider())
    }
}
