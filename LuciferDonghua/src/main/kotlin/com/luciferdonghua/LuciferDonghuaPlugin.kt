package com.luciferdonghua

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class LuciferDonghuaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(LuciferDonghuaProvider())
        // Extractors are invoked directly inside LuciferDonghuaProvider.loadLinks
        // to avoid global ExtractorApi registry collisions across DonghuaStans plugins.
    }
}
