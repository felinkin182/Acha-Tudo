package br.lipe.achatudo

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract

/**
 * Pastas monitoradas. As escolhidas no seletor do Android são "content://".
 * A raiz de Download não pode ser escolhida lá, então entra como "file://"
 * e exige o acesso a todos os arquivos.
 */
object Folders {
    fun allFiles() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    fun downloadRoot(): String =
        Uri.fromFile(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)).toString()

    private fun prefs(c: Context) = c.getSharedPreferences("config", 0)

    fun direct(c: Context): Set<String> = prefs(c).getStringSet("pastas", emptySet()).orEmpty().toSet()

    fun addDirect(c: Context, root: String) =
        prefs(c).edit().putStringSet("pastas", direct(c) + root).apply()

    fun all(c: Context): List<String> =
        c.contentResolver.persistedUriPermissions.map { it.uri.toString() } + direct(c)

    fun label(root: String): String {
        val uri = Uri.parse(root)
        if (uri.scheme == "file") return uri.path.orEmpty().removePrefix("/storage/emulated/0") + "/"
        val id = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: IllegalArgumentException) { return root }
        val volume = id.substringBefore(':')
        val path = "/" + id.substringAfter(':') + "/"
        return if (volume == "primary") path else "$volume: $path"
    }

    /** Deixa de monitorar e tira do índice. Os arquivos não são tocados. */
    fun remove(c: Context, root: String) {
        if (root in direct(c)) prefs(c).edit().putStringSet("pastas", direct(c) - root).apply()
        else for (p in c.contentResolver.persistedUriPermissions.filter { it.uri.toString() == root }) {
            var flags = 0
            if (p.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (p.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            c.contentResolver.releasePersistableUriPermission(p.uri, flags)
        }
        val db = Db.get(c)
        db.byRoot(root).values.forEach { db.delete(it.id) }
    }
}
