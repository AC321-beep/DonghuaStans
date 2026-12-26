package com.donghuastream

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.widget.Switch
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

object DonghuastreamLogger {
    private const val PREFS_NAME = "donghuastream_prefs"
    private const val KEY_VERBOSE = "verbose_logging"
    private const val TAG = "DonghuaStream"

    @Volatile
    var isVerbose: Boolean = false
        private set

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isVerbose = prefs.getBoolean(KEY_VERBOSE, false)
        if (isVerbose) {
            Log.e(TAG, "Logger initialized (verbose=true)")
        }
    }

    fun setVerbose(context: Context, enabled: Boolean) {
        isVerbose = enabled
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VERBOSE, enabled)
            .apply()
        Log.e(TAG, "Verbose logging ${if (enabled) "ENABLED" else "DISABLED"}")
    }

    fun d(msg: String) {
        // Emit at Error level so traces show up without changing strict Logcat filters
        if (isVerbose) Log.e(TAG, msg)
    }

    fun w(msg: String) {
        if (isVerbose) Log.e(TAG, "[WARN] $msg")
    }

    fun e(msg: String, tr: Throwable? = null) {
        if (isVerbose) {
            if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
        }
    }
}

@CloudstreamPlugin
class DonghuastreamPlugin : Plugin() {
    override fun load(context: Context) {
        DonghuastreamLogger.init(context)

        openSettings = { ctx ->
            val activity = ctx as? Activity ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                val switchView = Switch(activity).apply {
                    text = "Enable Verbose Logging"
                    isChecked = DonghuastreamLogger.isVerbose
                    setPadding(50, 50, 50, 50)
                    setOnCheckedChangeListener { _, isChecked ->
                        DonghuastreamLogger.setVerbose(activity, isChecked)
                    }
                }
                AlertDialog.Builder(activity)
                    .setTitle("DonghuaStream Settings")
                    .setView(switchView)
                    .setPositiveButton("Done", null)
                    .show()
            }
        }

        registerMainAPI(DonghuastreamProvider())
    }
}
