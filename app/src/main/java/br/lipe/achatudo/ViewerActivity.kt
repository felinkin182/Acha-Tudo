package br.lipe.achatudo

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.widget.*

class ViewerActivity : Activity() {
    private var blocks = LongArray(0)
    private var block = 0
    private var node: Query.Node? = null
    private var hits = listOf<IntRange>()
    private var current = 0
    private var mark: BackgroundColorSpan? = null
    private var doc: Doc? = null
    private lateinit var view: TextView
    private lateinit var scroll: ScrollView
    private lateinit var count: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val db = Db.get(this)
        val d = db.doc(intent.getLongExtra("id", 0)) ?: return finish()
        doc = d
        title = d.name
        node = Query.parse(intent.getStringExtra("query").orEmpty())
        // Só os blocos com ocorrência; se a busca casou pelo nome, o livro todo.
        blocks = intent.getLongArrayExtra("chunks")?.takeIf { it.isNotEmpty() } ?: db.chunkIds(d.id)

        // Pressão longa seleciona a palavra; o Android oferece Copiar e Selecionar tudo.
        view = TextView(this).apply { textSize = 16f; setPadding(32, 16, 32, 64); setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(view) }
        count = TextView(this).apply { setPadding(24, 0, 24, 0) }
        val bar = LinearLayout(this).apply {
            fun button(label: String, action: () -> Unit) = addView(Button(this@ViewerActivity).apply { this.text = label; setOnClickListener { action() } })
            button("▲") { go(-1) }
            button("▼") { go(1) }
            button("Abrir original") { openOriginal() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(bar)
            addView(count)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        load(0, false)
    }

    /** Carrega um bloco por vez, para livros grandes não travarem a tela. */
    private fun load(index: Int, last: Boolean) {
        if (blocks.isEmpty()) { view.text = doc?.note?.ifEmpty { "Sem texto extraído." }; return }
        block = index
        val body = Db.get(this).chunk(blocks[block])
        hits = node?.let { Query.highlight(it, body, intent.getBooleanExtra("fuzzy", true)) }.orEmpty().take(2000)
        val text = SpannableString(body)
        for (h in hits) {
            text.setSpan(BackgroundColorSpan(Color.rgb(255, 226, 122)), h.first, h.last + 1, 0)
            text.setSpan(ForegroundColorSpan(Color.BLACK), h.first, h.last + 1, 0)
        }
        mark = null
        view.setText(text, TextView.BufferType.SPANNABLE)
        current = if (last) maxOf(0, hits.size - 1) else 0
        scroll.scrollTo(0, 0)
        view.post { show() }
    }

    private fun go(step: Int) {
        val next = current + step
        if (next in hits.indices) { current = next; show() }
        else if (block + step in blocks.indices) load(block + step, step < 0)
    }

    private fun show() {
        count.text = "Trecho ${block + 1}/${blocks.size} · ocorrência ${if (hits.isEmpty()) 0 else current + 1}/${hits.size}"
        val h = hits.getOrNull(current) ?: return
        val text = view.text as android.text.Spannable
        mark?.let { text.removeSpan(it) }
        mark = BackgroundColorSpan(Color.rgb(255, 157, 60)).also { text.setSpan(it, h.first, h.last + 1, 0) }
        view.layout?.let { scroll.smoothScrollTo(0, maxOf(0, it.getLineTop(it.getLineForOffset(h.first)) - scroll.height / 3)) }
    }

    private fun openOriginal() {
        val d = doc ?: return
        try {
            val uri = FileOps.shareUri(this, d)
            val open = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, if (d.root == Indexer.CONTACTS) contentResolver.getType(uri) else FileOps.mime(d.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(open)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Nenhum app abre este arquivo", Toast.LENGTH_SHORT).show()
        } catch (e: IllegalArgumentException) {
            Toast.makeText(this, "Não foi possível abrir o arquivo", Toast.LENGTH_SHORT).show()
        }
    }
}
