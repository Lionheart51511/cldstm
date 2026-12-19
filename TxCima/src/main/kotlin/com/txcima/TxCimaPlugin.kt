package com.txcima

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class TxCimaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TxCimaProvider())
    }
}
