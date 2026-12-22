package com.stringpage.app

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * A validation failure whose user-facing text is a string resource. Model code that has no
 * Context throws this; the UI resolves it with [userMessage] in the current locale.
 */
internal open class LocalizedException(
    @StringRes val messageRes: Int,
    vararg val formatArgs: Any
) : IllegalArgumentException() {
    /** Not shown to users: identifies the resource in logs and crash reports. */
    override val message: String get() = "string resource 0x${Integer.toHexString(messageRes)}"
}

/**
 * The text to show the user for [this] error. Every place that displays an error must go
 * through here instead of reading [Throwable.message], so that [LocalizedException] is translated.
 */
internal fun Throwable.userMessage(context: Context, @StringRes fallback: Int): String =
    if (this is LocalizedException) {
        if (formatArgs.isEmpty()) context.getString(messageRes) else context.getString(messageRes, *formatArgs)
    }
    else message?.takeIf { it.isNotBlank() } ?: context.getString(fallback)

/** Like [require], but the failure message is a string resource. */
internal fun requireLocalized(condition: Boolean, @StringRes messageRes: Int, vararg formatArgs: Any) {
    if (!condition) throw LocalizedException(messageRes, *formatArgs)
}

/**
 * Text lookup for code that has no Context (models, enums, recognizers, exceptions).
 * Resolves in the app's current locale at call time, so never cache the result in a
 * process-wide value such as an enum constructor argument or an `object` property.
 */
internal object AppStrings {
    private lateinit var app: Context
    fun init(context: Context) { app = context.applicationContext }
    fun get(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) app.getString(id) else app.getString(id, *args)
    fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        app.resources.getQuantityString(id, count, *args)
}

internal fun appString(@StringRes id: Int, vararg args: Any): String = AppStrings.get(id, *args)
