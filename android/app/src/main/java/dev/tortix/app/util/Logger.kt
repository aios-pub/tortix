package dev.tortix.app.util

import android.util.Log

/** One tag for everything the host app logs; the Linux side keeps its own files. */
object Logger {
    private const val TAG = "tortix"

    fun d(msg: String) = Log.d(TAG, msg)
    fun i(msg: String) = Log.i(TAG, msg)
    fun w(msg: String, t: Throwable? = null) = Log.w(TAG, msg, t)
    fun e(msg: String, t: Throwable? = null) = Log.e(TAG, msg, t)
}
