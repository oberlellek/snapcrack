package io.github.oberlellek.snapcrack

import android.content.Context
import androidx.core.content.edit

/** Small persisted UI settings. */
class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("snapcrack", Context.MODE_PRIVATE)

    var targetFps: Int
        get() = prefs.getInt("target_fps", 60)
        set(value) = prefs.edit { putInt("target_fps", value) }

    var showDebug: Boolean
        get() = prefs.getBoolean("show_debug", true)
        set(value) = prefs.edit { putBoolean("show_debug", value) }

    var filterIndex: Int
        get() = prefs.getInt("filter_index", 0)
        set(value) = prefs.edit { putInt("filter_index", value) }

    var front: Boolean
        get() = prefs.getBoolean("front", false)
        set(value) = prefs.edit { putBoolean("front", value) }
}
