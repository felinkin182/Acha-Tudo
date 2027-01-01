package br.lipe.achatudo

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Operações sobre um arquivo do índice. Falhas viram exceção com mensagem para a tela. */
object FileOps {
    private fun direct(d: Doc) = d.uri.startsWith("file:")
    private fun file(d: Doc) = File(Uri.parse(d.uri).path!!)
    fun fileName(d: Doc) = d.name.substringAfterLast('/')

    fun mime(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(Extract.ext(name)) ?: "application/octet-stream"

    /** Endereço que outros apps podem ler. */
    fun shareUri(c: Context, d: Doc): Uri =
        if (direct(d)) FileProvider.getUriForFile(c, "${c.packageName}.files", file(d)) else Uri.parse(d.uri)

    private fun validName(name: String) {
        require(name.isNotBlank() && '/' !in name && name != "." && name != "..") { "Nome inválido" }
    }

    fun rename(c: Context, d: Doc, name: String) {
        validName(name)
        if (direct(d)) {
            val source = file(d)
            val target = File(source.parentFile, name)
            check(!target.exists()) { "Já existe um arquivo com esse nome" }
            check(source.renameTo(target)) { "Não foi possível renomear" }
        } else {
            DocumentsContract.renameDocument(c.contentResolver, Uri.parse(d.uri), name)
                ?: error("Não foi possível renomear")
        }
    }

    fun delete(c: Context, d: Doc) {
        val done = if (direct(d)) file(d).delete()
        else DocumentsContract.deleteDocument(c.contentResolver, Uri.parse(d.uri))
        check(done) { "Não foi possível excluir" }
    }

    /** Copia tudo e devolve quantos bytes foram gravados. */
    private fun pipe(input: InputStream, output: OutputStream): Long = input.use { i -> output.use { o -> i.copyTo(o) } }

    private fun source(c: Context, d: Doc): InputStream =
        c.contentResolver.openInputStream(Uri.parse(d.uri)) ?: error("Não foi possível ler o arquivo")

    /** Copia para uma pasta escolhida no seletor. Nunca sobrescreve. */
    fun copyToTree(c: Context, d: Doc, tree: Uri) {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val name = fileName(d)
        val target = DocumentsContract.createDocument(c.contentResolver, parent, mime(name), name)
            ?: error("Não foi possível criar a cópia")
        var ok = false
        try {
            val n = pipe(source(c, d), c.contentResolver.openOutputStream(target) ?: error("Sem acesso ao destino"))
            check(n == d.size) { "A cópia ficou incompleta" }
            ok = true
        } finally {
            if (!ok) DocumentsContract.deleteDocument(c.contentResolver, target)
        }
    }

    /** Copia para uma pasta acessada diretamente (Download). Nunca sobrescreve. */
    fun copyToDirectory(c: Context, d: Doc, directory: File) {
        val name = fileName(d)
        val stem = name.substringBeforeLast('.')
        val ext = name.substring(stem.length)
        var target = File(directory, name)
        var i = 1
        while (target.exists()) target = File(directory, "$stem (${i++})$ext")
        var ok = false
        try {
            val n = pipe(source(c, d), target.outputStream())
            check(n == d.size) { "A cópia ficou incompleta" }
            ok = true
        } finally {
            if (!ok) target.delete()
        }
    }
}
