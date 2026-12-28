package me.gabix.mvplauncher

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * A letöltött frissítő APK-t adja ki a rendszer telepítőjének `content://` URI-n
 * (a `file://` URI-t a targetSdk 24+ nem engedi). Csak a `cacheDir/updates`
 * mappában lévő fájlokat szolgálja ki, kizárólag olvasásra.
 */
class UpdateFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("csak olvasás engedélyezett")
        val ctx = context ?: throw FileNotFoundException("nincs context")
        val base = File(ctx.cacheDir, "updates").canonicalFile
        val name = uri.lastPathSegment ?: throw FileNotFoundException("hiányzó fájlnév")
        val file = File(base, name).canonicalFile
        if (file.parentFile != base || !file.isFile) throw FileNotFoundException(name)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()
}