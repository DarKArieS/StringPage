package com.stringpage.app

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileNotFoundException

/**
 * Finds library bookmarks whose document is gone for good. Only a definite answer counts:
 * a missing file, a provider that is not installed or reports no such document, or a
 * revoked permission. Any other failure (a provider that errors or is slow) keeps the entry.
 */
internal object LibraryAvailability {
    fun missing(context: Context, entries: List<RecentLibrary.Entry>): Set<String> =
        entries.filter { gone(context, it.uri) }.mapTo(HashSet()) { it.uri }

    fun gone(context: Context, document: String): Boolean {
        val uri = Uri.parse(document)
        return when (uri.scheme) {
            "file" -> uri.path?.let { !File(it).exists() } ?: false
            "content" -> try {
                context.contentResolver.openFileDescriptor(uri, "r")?.close()
                false
            } catch (_: FileNotFoundException) { true }
            catch (_: SecurityException) { true }
            catch (_: Exception) { false }
            else -> false
        }
    }
}
