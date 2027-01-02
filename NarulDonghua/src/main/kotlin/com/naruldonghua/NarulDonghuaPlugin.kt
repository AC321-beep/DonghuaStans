package com.naruldonghua

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.widget.Switch
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NarulDonghuaPlugin : Plugin() {
    companion object {
        private const val PREFS_NAME = "naruldonghua_prefs"
        private const val KEY_VERBOSE_LOGGING = "verbose_logging"
        private const val TAG = "Narul/Plugin"
    }

    override fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val initialVerbose = prefs.getBoolean(KEY_VERBOSE_LOGGING, false)
        NarulDonghuaProvider.verboseLogging = initialVerbose

        openSettings = { ctx ->
            val activity = ctx as? Activity ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                val currentPrefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val switchView = Switch(activity).apply {
                    text = "Enable Verbose Logging"
                    isChecked = currentPrefs.getBoolean(KEY_VERBOSE_LOGGING, NarulDonghuaProvider.verboseLogging)
                    setPadding(50, 50, 50, 50)
                    setOnCheckedChangeListener { _, isChecked ->
                        currentPrefs.edit().putBoolean(KEY_VERBOSE_LOGGING, isChecked).apply()
                        NarulDonghuaProvider.verboseLogging = isChecked
                        Log.e(TAG, "Verbose logging ${if (isChecked) "ENABLED" else "DISABLED"}")
                    }
                }
                AlertDialog.Builder(activity)
                    .setTitle("NarulDonghua Settings")
                    .setView(switchView)
                    .setPositiveButton("Done", null)
                    .show()
            }
        }

        registerMainAPI(NarulDonghuaProvider())
        registerExtractorAPI(Hlswish())
        registerExtractorAPI(FileMoonTo())
        registerExtractorAPI(Bysekoze())
        registerExtractorAPI(Bysejikuar())
    }
}
