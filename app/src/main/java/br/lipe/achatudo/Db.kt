package br.lipe.achatudo

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** done = indexação concluída; next = próxima página do PDF; tries = tentativas sem avanço. */
data class Doc(
    val id: Long, val key: String, val root: String, val name: String, val uri: String,
    val size: Long, val date: Long, val done: Boolean = false, val next: Int = 0,
    val tries: Int = 0, val note: String = "",
)

class Db private constructor(c: Context) : SQLiteOpenHelper(c, "achatudo.db", null, 2) {
    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE docs(id INTEGER PRIMARY KEY, key TEXT UNIQUE, root TEXT, name TEXT, uri TEXT, size INTEGER, date INTEGER, done INTEGER, next INTEGER, tries INTEGER, note TEXT)")
        db.execSQL("CREATE TABLE chunks(id INTEGER PRIMARY KEY, doc INTEGER, body TEXT)")
        db.execSQL("CREATE INDEX chunks_doc ON chunks(doc)")
        // Índice de palavras. Não duplica o texto: ele fica só em chunks.
        db.execSQL("CREATE VIRTUAL TABLE ft USING fts4(content=\"chunks\", body, tokenize=unicode61)")
        db.execSQL("CREATE VIRTUAL TABLE terms USING fts4aux(ft)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        listOf("terms", "ft", "chunks", "docs").forEach { db.execSQL("DROP TABLE IF EXISTS $it") }
        onCreate(db)
    }

    private fun values(d: Doc) = ContentValues().apply {
        put("key", d.key); put("root", d.root); put("name", d.name); put("uri", d.uri)
        put("size", d.size); put("date", d.date); put("done", if (d.done) 1 else 0)
        put("next", d.next); put("tries", d.tries); put("note", d.note)
    }

    private fun docs(where: String, vararg args: String): List<Doc> =
        readableDatabase.rawQuery("SELECT id,key,root,name,uri,size,date,done,next,tries,note FROM docs $where", args).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Doc(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5),
                        c.getLong(6), c.getInt(7) == 1, c.getInt(8), c.getInt(9), c.getString(10))
                )
            }
        }

    fun all() = docs("")
    fun doc(id: Long) = docs("WHERE id=?", id.toString()).firstOrNull()
    fun byRoot(root: String) = docs("WHERE root=?", root).associateBy { it.key }

    fun insert(d: Doc): Long = writableDatabase.insertOrThrow("docs", null, values(d))
    fun update(d: Doc) { writableDatabase.update("docs", values(d), "id=?", arrayOf(d.id.toString())) }

    private fun <T> tx(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    /** Grava um bloco de texto e, junto, o ponto de retomada. */
    fun addChunk(d: Doc, body: String, next: Int) = tx {
        val rowid = insertOrThrow("chunks", null, ContentValues().apply { put("doc", d.id); put("body", body) })
        execSQL("INSERT INTO ft(docid,body) VALUES(?,?)", arrayOf<Any>(rowid, body))
        execSQL("UPDATE docs SET next=?, tries=0 WHERE id=?", arrayOf<Any>(next, d.id))
    }

    fun clearText(id: Long) = tx {
        // Em FTS4 com tabela externa, o índice é apagado antes do conteúdo.
        execSQL("DELETE FROM ft WHERE docid IN (SELECT id FROM chunks WHERE doc=?)", arrayOf<Any>(id))
        execSQL("DELETE FROM chunks WHERE doc=?", arrayOf<Any>(id))
    }

    fun delete(id: Long) {
        clearText(id)
        writableDatabase.delete("docs", "id=?", arrayOf(id.toString()))
    }

    fun clearAll() = tx { onUpgrade(this, 0, 0) }

    fun vocabulary(): List<String> =
        readableDatabase.rawQuery("SELECT term FROM terms WHERE col='*'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    /** Pares (documento, bloco) que casam com a expressão do índice. */
    fun find(match: String): List<Pair<Long, Long>> =
        readableDatabase.rawQuery(
            "SELECT chunks.doc, chunks.id FROM ft JOIN chunks ON chunks.id=ft.docid WHERE ft MATCH ?", arrayOf(match),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) } }

    fun chunkIds(doc: Long): LongArray =
        readableDatabase.rawQuery("SELECT id FROM chunks WHERE doc=? ORDER BY id", arrayOf(doc.toString())).use { c ->
            LongArray(c.count) { c.moveToNext(); c.getLong(0) }
        }

    fun chunk(id: Long): String =
        readableDatabase.rawQuery("SELECT body FROM chunks WHERE id=?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }

    companion object {
        @Volatile private var instance: Db? = null
        fun get(c: Context) = instance ?: synchronized(this) { instance ?: Db(c.applicationContext).also { instance = it } }
    }
}
