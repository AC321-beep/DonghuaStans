package com.animekhor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.webkit.CookieManager
import android.widget.Switch
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@CloudstreamPlugin
class AnimekhorPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext
        AnimekhorLogger.init(appCtx)
        AnimekhorStore.init(appCtx)
        CFState.initializeGlobalUA(appCtx)

        openSettings = { ctx ->
            val activity = ctx as? Activity ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                val switchView = Switch(activity).apply {
                    text = "Enable Verbose Logging"
                    isChecked = AnimekhorLogger.isVerbose
                    setPadding(50, 50, 50, 50)
                    setOnCheckedChangeListener { _, isChecked ->
                        AnimekhorLogger.setVerbose(activity, isChecked)
                    }
                }
                AlertDialog.Builder(activity)
                    .setTitle("AnimeKhor Settings")
                    .setView(switchView)
                    .setPositiveButton("Done", null)
                    .setNeutralButton("Clear Cookies") { _, _ ->
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            runCatching {
                                val cm = CookieManager.getInstance()
                                val host = "animekhor.org"
                                val existing = cm.getCookie("https://$host/").orEmpty()
                                existing.split(";").forEach { pair ->
                                    val name = pair.substringBefore("=").trim()
                                    if (name.isNotEmpty()) {
                                        cm.setCookie("https://$host/", "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                                        cm.setCookie("https://$host/", "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.$host; Path=/")
                                    }
                                }
                                CFState.scrubStaleClearance("https://$host/", host)
                                cm.flush()
                            }
                            AnimekhorStore.clearAll()
                            CFState.clearRuntimeCaches()

                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appCtx,
                                    "AnimeKhor cookies, CF clearance, and caches cleared.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .show()
            }
        }

        registerMainAPI(AnimekhorProvider())
    }
}
