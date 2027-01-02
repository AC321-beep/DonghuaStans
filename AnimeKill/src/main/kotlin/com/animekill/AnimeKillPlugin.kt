package com.animekill

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.widget.Switch
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

object AnimeKillLogger {
    private const val PREFS_NAME = "animekill_prefs"
    private const val KEY_VERBOSE = "verbose_logging"
    private const val TAG = "AnimeKill"

    @Volatile
    var isVerbose: Boolean = false
        private set

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isVerbose = prefs.getBoolean(KEY_VERBOSE, false)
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
class AnimeKillPlugin : Plugin() {
    override fun load(context: Context) {
        AnimeKillLogger.init(context)

        openSettings = { ctx ->
            val activity = ctx as? Activity ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                val switchView = Switch(activity).apply {
                    text = "Enable Verbose Logging"
                    isChecked = AnimeKillLogger.isVerbose
                    setPadding(50, 50, 50, 50)
                    setOnCheckedChangeListener { _, isChecked ->
                        AnimeKillLogger.setVerbose(activity, isChecked)
                    }
                }
                AlertDialog.Builder(activity)
                    .setTitle("AnimeKill Settings")
                    .setView(switchView)
                    .setPositiveButton("Done", null)
                    .show()
            }
        }

        registerMainAPI(AnimeKillProvider())
        registerExtractorAPI(AnimeKillGeoDailymotionExtractor())
        registerExtractorAPI(AnimeKillRumbleExtractor())
        registerExtractorAPI(AnimeKillOdyseeExtractor())
        registerExtractorAPI(AnimeKillOkRuExtractor())
    }
}
