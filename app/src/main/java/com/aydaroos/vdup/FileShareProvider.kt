package com.aydaroos.vdup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * يتيح لمشغّل الفيديو فتح مقطع خارج المعرض (للقراءة فقط).
 * لا يقدّم إلا ملفات فيديو داخل ذاكرة الهاتف، ولا يُفتح إلا بإذن مؤقت يمنحه التطبيق.
 */
class FileShareProvider : ContentProvider() {

    companion object {
        fun uriFor(ctx: Context, path: String): Uri =
            Uri.Builder().scheme("content").authority(ctx.packageName + ".files")
                .appendPath("v").appendQueryParameter("p", path).build()

        private val EXT = setOf("mp4", "m4v", "3gp", "3g2", "mkv", "webm", "mov", "avi", "ts", "mts", "m2ts", "wmv", "flv", "mpg", "mpeg", "vob")
    }

    private fun fileOf(uri: Uri): File? {
        val p = uri.getQueryParameter("p") ?: return null
        val f = try { File(p).canonicalFile } catch (_: Throwable) { return null }
        val root = try { Environment.getExternalStorageDirectory().canonicalPath } catch (_: Throwable) { return null }
        if (!f.path.startsWith("$root/")) return null
        if (f.extension.lowercase() !in EXT) return null
        return if (f.isFile) f else null
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? {
        val f = fileOf(uri) ?: return null
        return when (f.extension.lowercase()) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp", "3g2" -> "video/3gpp"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "mts", "m2ts" -> "video/mp2t"
            else -> "video/mp4"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("read only")
        val f = fileOf(uri) ?: throw java.io.FileNotFoundException()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val f = fileOf(uri) ?: return null
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any>(f.name, f.length()))
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
