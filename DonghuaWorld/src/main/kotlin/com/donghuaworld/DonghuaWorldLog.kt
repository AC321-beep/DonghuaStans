package com.donghuaworld

import android.util.Log

object DonghuaWorldLog {
    @Volatile
    var enabled: Boolean = false

    fun d(tag: String, msg: String) {
        if (enabled) Log.d("DW/$tag", msg)
    }

    fun dump(tag: String, msg: String) {
        if (enabled) Log.d("DW/$tag", msg)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (enabled) {
            if (tr != null) Log.e("DW/$tag", msg, tr) else Log.e("DW/$tag", msg)
        }
    }
}
