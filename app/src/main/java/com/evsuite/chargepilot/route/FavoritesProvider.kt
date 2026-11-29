package com.evsuite.chargepilot.route

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder

/**
 * The saved destinations, read-only, for the other EVSuite apps (EVTasker's place list, owner
 * choice 2026-11-29): `content://<applicationId>.favorites/places`, one row per place in the
 * driver's order, columns [COLUMN_NAME], [COLUMN_LATITUDE], [COLUMN_LONGITUDE].
 *
 * Exported but answered only to an app signed with this app's own key: a signature check rather
 * than a custom permission, because on API 28 a permission defined by an app installed after the
 * caller is never granted to it, and that order is not something a driver controls. Nothing
 * here writes: the list is managed in [com.evsuite.chargepilot.FavoritesActivity] only.
 */
class FavoritesProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val context = context ?: return null
        if (uri.lastPathSegment != PATH) return null
        val sameSigner = context.packageManager.checkSignatures(Binder.getCallingUid(), android.os.Process.myUid()) ==
            PackageManager.SIGNATURE_MATCH
        if (!sameSigner) throw SecurityException("EVSuite apps only")
        val cursor = MatrixCursor(arrayOf(COLUMN_NAME, COLUMN_LATITUDE, COLUMN_LONGITUDE))
        // The caller's identity was only needed for the check; the list is this app's own data.
        val token = Binder.clearCallingIdentity()
        try {
            DestinationFavorites.all(context).forEach { cursor.addRow(arrayOf(it.label, it.latitude, it.longitude)) }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val PATH = "places"
        const val COLUMN_NAME = "name"
        const val COLUMN_LATITUDE = "latitude"
        const val COLUMN_LONGITUDE = "longitude"
    }
}
