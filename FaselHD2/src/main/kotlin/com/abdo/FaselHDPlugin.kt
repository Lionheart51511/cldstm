package com.abdo

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FaselHDPlugin : Plugin() {
    override fun load() {
        registerMainAPI(FaselHDProvider())
    }
}
