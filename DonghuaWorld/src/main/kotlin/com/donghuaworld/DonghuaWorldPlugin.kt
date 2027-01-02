package com.donghuaworld

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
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
class DonghuaWorldPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("donghuaworld_prefs", Context.MODE_PRIVATE)
        DonghuaWorldLog.enabled = prefs.getBoolean("verbose_logging", false)
        DonghuaWorldCF.init(appCtx)

        openSettings = { ctx ->
            val activity = ctx as? Activity ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                val checked = booleanArrayOf(DonghuaWorldLog.enabled)
                AlertDialog.Builder(activity)
                    .setTitle("DonghuaWorld Settings")
                    .setMultiChoiceItems(arrayOf("Verbose Logging (Logcat)"), checked) { _, _, isChecked ->
                        DonghuaWorldLog.enabled = isChecked
                        prefs.edit().putBoolean("verbose_logging", isChecked).apply()
                    }
                    .setPositiveButton("Done", null)
                    .setNeutralButton("Clear Cookies") { _, _ ->
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            DonghuaWorldCF.clearSiteCookies()
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appCtx,
                                    "DonghuaWorld cookies and cache cleared.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    .show()
            }
        }

        registerMainAPI(DonghuaWorldProvider())
    }
}
