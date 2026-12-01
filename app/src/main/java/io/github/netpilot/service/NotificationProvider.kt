package io.github.netpilot.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import io.github.netpilot.AutoVpnApp

class NotificationProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "io.github.netpilot.notify"
        const val METHOD_POST = "post"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_IS_ERROR = "is_error"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_POST || extras == null) return null
        val title = extras.getString(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: return null
        val body = extras.getString(EXTRA_BODY)?.takeIf { it.isNotBlank() } ?: return null
        val isError = extras.getBoolean(EXTRA_IS_ERROR, false)
        val app = context?.applicationContext as? AutoVpnApp ?: return null
        app.postNotification(title, body, isError)
        return Bundle.EMPTY
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
