package com.cinemalek

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class CinemaLekPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CinemaLekProvider())
    }
}
