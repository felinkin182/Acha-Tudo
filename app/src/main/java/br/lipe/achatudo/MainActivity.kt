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
import android.os.Environment
import android.provider.Settings
import android.view.ViewGroup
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
    /** Arquivo que aguarda a escolha da pasta de destino. */
    private var pending: Doc? = null
    private var moving = false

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
            button("+ Pasta") { addFolder() },
            button("Pastas") { folders() },
        )
        line(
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
        // Cada linha tem o texto e o botão ⋮ com o menu do arquivo.
        adapter = object : ArrayAdapter<String>(this, 0, mutableListOf<String>()) {
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                val row = recycled as? LinearLayout ?: LinearLayout(context).apply {
                    addView(TextView(context).apply { textSize = 15f; setPadding(16, 20, 8, 20) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                        text = "⋮"; textSize = 22f; contentDescription = "Opções do arquivo"
                        isFocusable = false; minWidth = 0; minimumWidth = 0
                    }, LinearLayout.LayoutParams(140, -2))
                }
                (row.getChildAt(0) as TextView).text = getItem(position)
                row.getChildAt(1).setOnClickListener { rows.getOrNull(position)?.let { actions(it) } }
                return row
            }
        }
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, i, _ -> rows.getOrNull(i)?.let { open(it) } }
            setOnItemLongClickListener { _, _, i, _ -> rows.getOrNull(i)?.let { actions(it) }; true }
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
        val uri = data?.data
        if (request == 4) { val d = pending; pending = null; if (d != null && uri != null && result == RESULT_OK) transfer(d, moving) { FileOps.copyToTree(this, d, uri) } }
        if (request == 1 && uri != null && result == RESULT_OK) {
            // Escrita é necessária para renomear, excluir e mover.
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            sync()
        }
    }

    private fun addFolder() {
        val picker = { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1) }
        if (android.os.Build.VERSION.SDK_INT < 30) return picker()
        AlertDialog.Builder(this).setTitle("Adicionar pasta")
            .setItems(arrayOf("Escolher uma pasta", "Download inteiro")) { _, i -> if (i == 0) picker() else addDownload() }
            .show()
    }

    private fun addDownload() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        Folders.addDirect(this, Folders.downloadRoot())
        if (Folders.allFiles()) return sync()
        AlertDialog.Builder(this).setTitle("Acesso a todos os arquivos")
            .setMessage("O Android não deixa escolher a raiz de Download no seletor. Para monitorá-la, ative o acesso a todos os arquivos para o AchaTudo. O app continua sem usar a internet.")
            .setPositiveButton("Abrir configurações") { _, _ ->
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Cancelar") { _, _ -> Folders.remove(this, Folders.downloadRoot()) }
            .setOnCancelListener { Folders.remove(this, Folders.downloadRoot()) }
            .show()
    }

    private fun folders() {
        val roots = Folders.all(this)
        if (roots.isEmpty()) return toast("Nenhuma pasta monitorada")
        val direct = Folders.direct(this)
        val names = roots.map { Folders.label(it) + if (it in direct && !Folders.allFiles()) " (sem permissão)" else "" }
        val keep = BooleanArray(roots.size) { true }
        AlertDialog.Builder(this).setTitle("Pastas monitoradas")
            .setMultiChoiceItems(names.toTypedArray(), keep) { _, i, checked -> keep[i] = checked }
            .setPositiveButton("Salvar") { _, _ ->
                val gone = roots.filterIndexed { i, _ -> !keep[i] }
                if (gone.isNotEmpty()) {
                    status.text = "Removendo do índice…"
                    val app = applicationContext
                    io.execute {
                        gone.forEach { Folders.remove(app, it) }
                        ui.post { if (!isDestroyed) { status.text = "${gone.size} pasta(s) desmarcada(s)"; search() } }
                    }
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun actions(row: Row) {
        val d = row.doc
        val items = when (d.root) {
            Indexer.APPS -> listOf("Abrir", "Informações")
            Indexer.CONTACTS -> listOf("Abrir", "Compartilhar", "Informações")
            else -> listOf("Compartilhar", "Abrir com", "Renomear", "Excluir", "Mover para", "Copiar para", "Informações do arquivo")
        }
        AlertDialog.Builder(this).setTitle(FileOps.fileName(d))
            .setItems(items.toTypedArray()) { _, i ->
                when (items[i]) {
                    "Abrir" -> open(row)
                    "Compartilhar" -> share(d)
                    "Abrir com" -> openWith(d)
                    "Renomear" -> rename(d)
                    "Excluir" -> confirmDelete(d)
                    "Mover para" -> destination(d, true)
                    "Copiar para" -> destination(d, false)
                    else -> info(d)
                }
            }.show()
    }

    private fun share(d: Doc) {
        try {
            val send = Intent(Intent.ACTION_SEND)
            if (d.root == Indexer.CONTACTS) {
                send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, Db.get(this).chunkIds(d.id).joinToString("\n") { Db.get(this).chunk(it) })
            } else {
                val uri = FileOps.shareUri(this, d)
                send.setType(FileOps.mime(d.name)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = android.content.ClipData.newRawUri(null, uri)
            }
            startActivity(Intent.createChooser(send, "Compartilhar"))
        } catch (e: Exception) {
            toast("Não foi possível compartilhar: ${e.message}")
        }
    }

    private fun openWith(d: Doc) {
        try {
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(FileOps.shareUri(this, d), FileOps.mime(d.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(view, "Abrir com"))
        } catch (e: Exception) {
            toast("Não foi possível abrir: ${e.message}")
        }
    }

    /** Executa uma operação fora da tela e atualiza o índice em seguida. */
    private fun run(done: String, block: () -> Unit) {
        status.text = "Aguarde…"
        io.execute {
            val message = try {
                block()
                done
            } catch (e: SecurityException) {
                "Sem permissão de escrita. Toque em + Pasta e escolha a mesma pasta de novo."
            } catch (e: Exception) {
                "Falhou: ${e.message}"
            }
            ui.post { if (!isDestroyed) { toast(message); sync() } }
        }
    }

    private fun rename(d: Doc) {
        val box = EditText(this).apply { setText(FileOps.fileName(d)); setSingleLine() }
        AlertDialog.Builder(this).setTitle("Renomear").setView(box)
            .setPositiveButton("Renomear") { _, _ ->
                val name = box.text.toString().trim()
                if (name != FileOps.fileName(d)) { val app = applicationContext; run("Renomeado") { FileOps.rename(app, d, name) } }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun confirmDelete(d: Doc) {
        AlertDialog.Builder(this).setTitle("Excluir definitivamente?")
            .setMessage("${FileOps.fileName(d)}\n\nNão há lixeira: o arquivo não poderá ser recuperado.")
            .setPositiveButton("Excluir") { _, _ -> val app = applicationContext; run("Excluído") { FileOps.delete(app, d) } }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun destination(d: Doc, move: Boolean) {
        val pick = {
            pending = d
            moving = move
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 4)
        }
        if (!Folders.allFiles()) return pick()
        AlertDialog.Builder(this).setTitle(if (move) "Mover para" else "Copiar para")
            .setItems(arrayOf("Download (raiz)", "Escolher pasta…")) { _, i ->
                if (i == 1) pick()
                else {
                    val app = applicationContext
                    transfer(d, move) {
                        FileOps.copyToDirectory(app, d, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
                    }
                }
            }.show()
    }

    /** Mover = copiar, conferir o tamanho e só então apagar o original. */
    private fun transfer(d: Doc, move: Boolean, copy: () -> Unit) {
        val app = applicationContext
        run(if (move) "Movido" else "Copiado") {
            copy()
            if (move) try {
                FileOps.delete(app, d)
            } catch (e: Exception) {
                error(
                    "a cópia foi feita, mas o original não pôde ser apagado" +
                        if (e is SecurityException) ". Toque em + Pasta, escolha de novo a pasta de origem e apague o original" else ""
                )
            }
        }
    }

    private fun info(d: Doc) {
        val message = if (d.root == Indexer.APPS) "Pacote: ${d.uri}"
        else if (d.root == Indexer.CONTACTS) "Contato do aparelho"
        else buildString {
            append("Tipo: ${Extract.ext(d.name).uppercase()}\n")
            append("Tamanho: ${d.size / 1024} KB\n")
            append("Modificado: ${DateFormat.getDateTimeInstance().format(Date(d.date))}\n")
            append("Local: ${Folders.label(d.root)}${d.name}\n")
            append("Trechos indexados: ${Db.get(this@MainActivity).chunkIds(d.id).size}")
            if (d.note.isNotEmpty()) append("\nObservação: ${d.note}")
        }
        AlertDialog.Builder(this).setTitle(FileOps.fileName(d)).setMessage(message).setPositiveButton("Fechar", null).show()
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
