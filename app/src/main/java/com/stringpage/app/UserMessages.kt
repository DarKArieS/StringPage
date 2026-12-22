package com.stringpage.app

import android.content.Context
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
    if (this is LocalizedException) context.getString(messageRes, *formatArgs)
    else message?.takeIf { it.isNotBlank() } ?: context.getString(fallback)
