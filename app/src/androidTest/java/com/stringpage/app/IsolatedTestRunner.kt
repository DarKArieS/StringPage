package com.stringpage.app

import android.content.Context
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner

/**
 * Instrumentation tests open real scores in the installed app, which records them in the
 * library, saved positions and bookmarks. This runner puts those stores back the way it
 * found them, so a test run never leaves its fixtures in the user's library.
 */
class IsolatedTestRunner : AndroidJUnitRunner() {
    private var saved: Map<String, Map<String, *>> = emptyMap()

    override fun onStart() {
        val context = targetContext
        saved = STORES.associateWith { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap() }
        super.onStart()
    }

    override fun finish(resultCode: Int, results: Bundle?) {
        val context = targetContext
        saved.forEach { (name, values) ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().apply {
                clear()
                values.forEach { (key, value) ->
                    when (value) {
                        is String -> putString(key, value)
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                    }
                }
            }.commit()
        }
        super.finish(resultCode, results)
    }

    private companion object {
        val STORES = listOf("library", "project-positions", "reader-bookmarks")
    }
}
