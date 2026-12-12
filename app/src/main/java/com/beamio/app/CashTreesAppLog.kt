package com.beamio.app

import android.util.Log

/** Local logcat helper for native shell diagnostics (push registration, etc.). */
object CashTreesAppLog {
    private const val TAG = "CashTreesAppLog"

    fun logNative(message: String) {
        if (!BuildConfig.DEBUG) return
        Log.i(TAG, message)
    }
}
