package br.lipe.achatudo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds as K
import android.provider.DocumentsContract as DC
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File

object Indexer {
    const val CONTACTS = "contatos"
    const val APPS = "apps"

    /** Trechos de nome ou caminho que ficam fora do índice, um por linha. */
    fun excluded(c: Context): List<String> =
        c.getSharedPreferences("config", 0).getString("excluir", "").orEmpty()
            .lines().map { Query.norm(it.trim()) }.filter { it.isNotEmpty() }

    @Synchronized
    fun sync(c: Context, progress: (String) -> Unit = {}): Int {
        val db = Db.get(c)
        var changed = 0
        for (source in listOf<() -> Int>({ contacts(c, db) }, { apps(c, db) })) {
            try { changed += source() } catch (e: Exception) { Log.w("AchaTudo", "Fonte não lida", e) }
        }
        for (perm in c.contentResolver.persistedUriPermissions) {
            try {
                changed += folder(c, db, perm.uri, progress)
            } catch (e: Exception) {
                Log.w("AchaTudo", "Pasta inacessível: ${perm.uri}", e)
            }
        }
        // Sem a permissão, o que já está indexado é mantido.
        if (Folders.allFiles()) for (root in Folders.direct(c)) {
            try {
                changed += directory(c, db, root, progress)
            } catch (e: Exception) {
                Log.w("AchaTudo", "Pasta inacessível: $root", e)
            }
        }
        return changed
    }

    private fun folder(c: Context, db: Db, tree: Uri, progress: (String) -> Unit): Int {
        val root = tree.toString()
        val old = db.byRoot(root)
        val skip = excluded(c)
        val seen = HashSet<String>()
        var changed = 0
        var complete = true
        val queue = ArrayDeque(listOf(DC.getTreeDocumentId(tree) to ""))
        val cols = arrayOf(
            DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME, DC.Document.COLUMN_MIME_TYPE,
            DC.Document.COLUMN_SIZE, DC.Document.COLUMN_LAST_MODIFIED,
        )
        while (queue.isNotEmpty()) {
            val (dir, path) = queue.removeFirst()
            val cursor = c.contentResolver.query(DC.buildChildDocumentsUriUsingTree(tree, dir), cols, null, null, null)
            if (cursor == null) { complete = false; continue }
            cursor.use {
                while (it.moveToNext()) {
                    val docId = it.getString(0)
                    val name = it.getString(1) ?: continue
                    val full = path + name
                    if (skip.any { s -> s in Query.norm(full) }) continue
                    if (it.getString(2) == DC.Document.MIME_TYPE_DIR) { queue.add(docId to "$full/"); continue }
                    if (!Extract.supported(name)) continue
                    val size = it.getLong(3)
                    val date = it.getLong(4)
                    val key = "$root|$docId"
                    seen.add(key)
                    val before = old[key]
                    val same = before != null && before.size == size && before.date == date
                    if (same && before!!.done) continue
                    val uri = DC.buildDocumentUriUsingTree(tree, docId)
                    progress(full)
                    index(c, db, before, same, Doc(0, key, root, full, uri.toString(), size, date), name)
                    changed++
                }
            }
        }
        if (complete) for ((key, d) in old) if (key !in seen) { db.delete(d.id); changed++ }
        return changed
    }

    private fun directory(c: Context, db: Db, root: String, progress: (String) -> Unit): Int {
        val base = File(Uri.parse(root).path!!)
        val old = db.byRoot(root)
        val skip = excluded(c)
        val seen = HashSet<String>()
        var changed = 0
        var complete = true
        val queue = ArrayDeque(listOf(base to ""))
        while (queue.isNotEmpty()) {
            val (dir, path) = queue.removeFirst()
            val children = dir.listFiles()
            if (children == null) { complete = false; continue }
            for (f in children) {
                val full = path + f.name
                if (f.name.startsWith(".") || skip.any { it in Query.norm(full) }) continue
                if (f.isDirectory) { queue.add(f to "$full/"); continue }
                if (!Extract.supported(f.name)) continue
                val size = f.length()
                val date = f.lastModified()
                val key = "$root|$full"
                seen.add(key)
                val before = old[key]
                val same = before != null && before.size == size && before.date == date
                if (same && before!!.done) continue
                progress(full)
                index(c, db, before, same, Doc(0, key, root, full, Uri.fromFile(f).toString(), size, date), f.name)
                changed++
            }
        }
        if (complete) for ((key, d) in old) if (key !in seen) { db.delete(d.id); changed++ }
        return changed
    }

    private fun index(c: Context, db: Db, before: Doc?, same: Boolean, fresh: Doc, name: String) {
        // PDF interrompido continua da página em que parou; os demais recomeçam.
        val resume = if (same && Extract.ext(name) == "pdf") before!!.next else 0
        val tries = if (same) before!!.tries + 1 else 1
        var d = fresh.copy(id = before?.id ?: 0, next = resume, tries = tries)
        if (d.id == 0L) d = d.copy(id = db.insert(d)) else db.update(d)
        if (resume == 0) db.clearText(d.id)
        var next = resume
        var note = ""
        try {
            when {
                d.size > Extract.MAX_FILE -> note = "acima de 150 MB: só o nome"
                tries > 3 -> note = "falhou 3 vezes: só o nome"
                else -> Extract.run(c, Uri.parse(d.uri), name, resume) { body, page ->
                    db.addChunk(d, body, page)
                    next = page
                }
            }
        } catch (e: Books.Unsupported) {
            note = e.message.orEmpty()
        } catch (e: Exception) {
            Log.w("AchaTudo", "Falha em $name", e)
            note = "erro ao ler o conteúdo"
        } catch (e: OutOfMemoryError) {
            note = "faltou memória: conteúdo incompleto"
        }
        db.update(d.copy(done = true, next = next, tries = 0, note = note))
    }

    /** Itens curtos (contatos e apps): um bloco cada; o hash serve de carimbo. */
    private fun replace(db: Db, root: String, items: Map<String, Triple<String, String, String>>): Int {
        val old = db.byRoot(root)
        var changed = 0
        for ((key, item) in items) {
            val (name, uri, body) = item
            val stamp = body.hashCode().toLong()
            val before = old[key]
            if (before != null && before.done && before.date == stamp) continue
            before?.let { db.delete(it.id) }
            var d = Doc(0, key, root, name, uri, body.length.toLong(), stamp)
            d = d.copy(id = db.insert(d))
            db.addChunk(d, body, 0)
            db.update(d.copy(done = true))
            changed++
        }
        for ((key, d) in old) if (key !in items) { db.delete(d.id); changed++ }
        return changed
    }

    private fun apps(c: Context, db: Db): Int {
        val pm = c.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val items = pm.queryIntentActivities(launcher, 0).associate {
            val pkg = it.activityInfo.packageName
            val label = it.loadLabel(pm).toString()
            "$APPS|$pkg" to Triple(label, pkg, "$label\n$pkg")
        }
        return replace(db, APPS, items)
    }

    private fun contacts(c: Context, db: Db): Int {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return replace(db, CONTACTS, emptyMap())
        val wanted = setOf(
            K.Phone.CONTENT_ITEM_TYPE, K.Email.CONTENT_ITEM_TYPE, K.Organization.CONTENT_ITEM_TYPE,
            K.Note.CONTENT_ITEM_TYPE, K.StructuredPostal.CONTENT_ITEM_TYPE,
        )
        val names = HashMap<String, String>()
        val lines = HashMap<String, LinkedHashSet<String>>()
        val cursor = c.contentResolver.query(
            ContactsContract.Data.CONTENT_URI, arrayOf("lookup", "display_name", "mimetype", "data1"), null, null, null,
        ) ?: return 0
        cursor.use {
            while (it.moveToNext()) {
                val key = it.getString(0) ?: continue
                names[key] = it.getString(1) ?: continue
                val set = lines.getOrPut(key) { LinkedHashSet() }
                if (it.getString(2) in wanted) it.getString(3)?.let(set::add)
            }
        }
        val items = names.entries.associate { (key, name) ->
            val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_LOOKUP_URI, key).toString()
            "$CONTACTS|$key" to Triple(name, uri, (listOf(name) + lines[key].orEmpty()).joinToString("\n"))
        }
        return replace(db, CONTACTS, items)
    }
}

/** Verificação periódica em segundo plano (mínimo de 15 minutos no Android). */
class SyncWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun doWork(): Result {
        Indexer.sync(applicationContext)
        return Result.success()
    }
}
