package dev.tortix.app.runtime

import android.content.Context

/** User preferences, kept in one small SharedPreferences file. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("tortix", Context.MODE_PRIVATE)

    var autostart: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    var openDesktopOnStart: Boolean
        get() = prefs.getBoolean(KEY_OPEN_DESKTOP, true)
        set(value) = prefs.edit().putBoolean(KEY_OPEN_DESKTOP, value).apply()

    var keepAlive: Boolean
        get() = prefs.getBoolean(KEY_KEEP_ALIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_ALIVE, value).apply()

    /** Last image URL used; starts out as the URL baked into the build, if any. */
    var imageUrl: String
        get() = prefs.getString(KEY_IMAGE_URL, defaultImageUrl) ?: defaultImageUrl
        set(value) = prefs.edit().putString(KEY_IMAGE_URL, value).apply()

    /** Where the desktop appears: [MODE_APP] (in-app viewer), [MODE_DESKTOP] (Termux:X11),
 *  [MODE_WEB] (browser), [MODE_NONE]. */
    var sessionMode: String
        // Web desktop is the default: it needs no companion app, so a fresh install
// works with only the APK + an image. Switch to MODE_DESKTOP once Termux:X11
// is installed.
get() = prefs.getString(KEY_SESSION_MODE, MODE_WEB) ?: MODE_WEB
        set(value) = prefs.edit().putString(KEY_SESSION_MODE, value).apply()

    private val defaultImageUrl: String get() = dev.tortix.app.BuildConfig.DEFAULT_IMAGE_URL

    companion object {
        private const val KEY_AUTOSTART = "autostart"
        private const val KEY_OPEN_DESKTOP = "open_desktop_on_start"
        private const val KEY_KEEP_ALIVE = "keep_alive"
        private const val KEY_IMAGE_URL = "image_url"
        private const val KEY_SESSION_MODE = "session_mode"

        const val MODE_DESKTOP = "desktop"
        const val MODE_APP = "app"
        const val MODE_WEB = "web"
        const val MODE_NONE = "none"
        val MODES = listOf(MODE_APP, MODE_DESKTOP, MODE_WEB, MODE_NONE)
    }
}
