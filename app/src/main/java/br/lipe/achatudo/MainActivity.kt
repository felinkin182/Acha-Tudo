package br.lipe.achatudo

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.view.WindowManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.*
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private data class Row(val doc: Doc, val chunks: List<Long>)

    private val io = Executors.newSingleThreadExecutor()
    private val searcher = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val delayed = Runnable { search() }
    @Volatile private var generation = 0
    private var rows = listOf<Row>()
    private lateinit var query: EditText
    private lateinit var fuzzy: CheckBox
    private var order = 0
    private var sizeFilter = 0
    private lateinit var status: TextView
    private lateinit var adapter: ArrayAdapter<String>

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setPadding(24, 24, 24, 0) }
        fun line(vararg views: View) = root.addView(LinearLayout(this).apply { views.forEach { addView(it) } })
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }
        // Botão que mostra a escolha atual e abre a lista de opções.
        fun chooser(title: String, items: Array<String>, picked: (Int) -> Unit): Button {
            var current = 0
            val view = Button(this).apply { isAllCaps = false; text = "$title: ${items[0]} ▾" }
            view.setOnClickListener {
                AlertDialog.Builder(this).setTitle(title)
                    .setSingleChoiceItems(items, current) { dialog, i ->
                        current = i
                        view.text = "$title: ${items[i]} ▾"
                        picked(i)
                        dialog.dismiss()
                        search()
                    }.show()
            }
            return view
        }
        line(
            button("+ Pasta") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1) },
            button("Contatos") { requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 2) },
            button("Atualizar") { sync() },
            button("Mais") { menu() },
        )
        query = EditText(this).apply { hint = "Buscar: E, OU, NÃO, -, ( ), \"frase\""; setSingleLine() }
        root.addView(query)
        val sort = chooser("Ordem", arrayOf("Relevância", "Mais recentes", "Mais antigos", "Nome", "Maiores")) { order = it }
        val size = chooser("Tamanho", arrayOf("Qualquer", "Até 100 KB", "100 KB a 1 MB", "1 MB a 20 MB", "Acima de 20 MB")) { sizeFilter = it }
        fuzzy = CheckBox(this).apply { text = "Fuzzy"; isChecked = true; setOnClickListener { search() } }
        line(sort, size)
        status = TextView(this).apply { setPadding(24, 0, 0, 0) }
        line(fuzzy, status)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, i, _ -> open(rows[i]) }
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        focus()

        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { ui.removeCallbacks(delayed); ui.postDelayed(delayed, 300) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "sync", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build(),
        )
    }

    override fun onResume() { super.onResume(); sync() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); focus() }

    private fun focus() {
        if (!intent.getBooleanExtra("focus", false)) return
        query.requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun menu() {
        AlertDialog.Builder(this).setItems(arrayOf("Exclusões", "Recriar índice", "Atalho na notificação")) { _, i ->
            when (i) {
                0 -> exclusions()
                1 -> { val db = Db.get(this); io.execute { db.clearAll(); ui.post { sync() } } }
                else -> shortcut()
            }
        }.show()
    }

    private fun exclusions() {
        val prefs = getSharedPreferences("config", 0)
        val box = EditText(this).apply { setText(prefs.getString("excluir", "")); minLines = 4; hint = "Um por linha: pasta, nome ou .extensão" }
        AlertDialog.Builder(this).setTitle("Não indexar").setView(box)
            .setPositiveButton("Salvar") { _, _ -> prefs.edit().putString("excluir", box.text.toString()).apply(); sync() }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun shortcut() {
        if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("atalho", "Atalho de busca", NotificationManager.IMPORTANCE_LOW))
        manager.notify(
            1,
            Notification.Builder(this, "atalho").setSmallIcon(R.drawable.ic_busca)
                .setContentTitle("AchaTudo").setContentText("Toque para buscar")
                .setContentIntent(SearchWidget.open(this)).setOngoing(true).build(),
        )
    }

    override fun onDestroy() { io.shutdown(); searcher.shutdown(); ui.removeCallbacks(delayed); super.onDestroy() }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request == 1 && result == RESULT_OK) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            sync()
        }
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        if (request == 3 && results.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) shortcut() else sync()
    }

    private fun sync() {
        status.text = "Verificando…"
        val app = applicationContext
        io.execute {
            val n = Indexer.sync(app) { name -> ui.post { if (!isDestroyed) status.text = "Lendo: $name" } }
            ui.post { if (!isDestroyed) { status.text = "$n atualização(ões)"; search() } }
        }
    }

    private fun search() {
        if (!::adapter.isInitialized || searcher.isShutdown) return
        val node = Query.parse(query.text.toString())
        val useFuzzy = fuzzy.isChecked
        val order = this.order
        val range = when (sizeFilter) {
            1 -> 0L..102_400L
            2 -> 102_401L..1_048_576L
            3 -> 1_048_577L..20_971_520L
            4 -> 20_971_521L..Long.MAX_VALUE
            else -> null
        }
        val mine = ++generation
        val db = Db.get(this)
        searcher.execute {
            if (mine != generation) return@execute
            val hits = try {
                // Sem busca: mostra os arquivos modificados mais recentemente.
                if (node == null) db.all().filter { it.root != Indexer.CONTACTS && it.root != Indexer.APPS }.map { Hit(it, emptyList()) }
                else Search.run(db, node, useFuzzy)
            } catch (e: android.database.SQLException) {
                ui.post { status.text = "Erro na busca: ${e.message}" }
                return@execute
            }
            fun isFile(d: Doc) = d.root != Indexer.CONTACTS && d.root != Indexer.APPS
            val found = hits.filter { range == null || (isFile(it.doc) && it.doc.size in range) }
            val recent = found.sortedByDescending { if (isFile(it.doc)) it.doc.date else 0L }
            val sorted = when (order) {
                1 -> recent
                2 -> found.sortedBy { if (isFile(it.doc)) it.doc.date else Long.MAX_VALUE }
                3 -> found.sortedBy { Query.norm(it.doc.name) }
                4 -> found.sortedByDescending { if (isFile(it.doc)) it.doc.size else 0L }
                else -> if (node == null) recent else found.sortedByDescending { it.chunks.size }
            }.take(300)
            val lines = sorted.map { h ->
                val d = h.doc
                val info = when (d.root) {
                    Indexer.CONTACTS -> "Contato"
                    Indexer.APPS -> "Aplicativo"
                    else -> "${d.size / 1024} KB · ${DateFormat.getDateInstance().format(Date(d.date))}"
                }
                var extra = if (d.note.isEmpty()) "" else "\n${d.note}"
                val first = h.chunks.firstOrNull()
                if (node != null && first != null) {
                    val body = db.chunk(first)
                    val at = Query.highlight(node, body, useFuzzy).firstOrNull()?.first ?: 0
                    extra += "\n" + body.substring(maxOf(0, at - 40), minOf(body.length, at + 80)).replace('\n', ' ')
                }
                "${d.name}\n$info$extra"
            }
            ui.post {
                if (mine != generation || isDestroyed) return@post
                rows = sorted.map { Row(it.doc, it.chunks) }
                adapter.clear()
                adapter.addAll(lines)
            }
        }
    }

    private fun open(row: Row) {
        val d = row.doc
        if (d.root == Indexer.APPS) {
            packageManager.getLaunchIntentForPackage(d.uri)?.let { startActivity(it) }
            return
        }
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra("id", d.id).putExtra("chunks", row.chunks.toLongArray())
                .putExtra("query", query.text.toString()).putExtra("fuzzy", fuzzy.isChecked),
        )
    }
}
