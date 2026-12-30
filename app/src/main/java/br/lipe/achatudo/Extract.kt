package br.lipe.achatudo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.text.Html
import android.util.Xml
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

object Extract {
    const val MAX_FILE = 150L * 1024 * 1024
    private val PLAIN = setOf("txt", "md", "csv", "tsv", "json", "xml", "log", "ini", "srt")
    private val HTML = setOf("html", "htm", "xhtml")
    private val OFFICE = setOf("docx", "xlsx", "pptx", "odt", "ods", "odp")
    private val PALM = setOf("mobi", "azw", "azw3", "prc", "pdb")
    /** Aparecem na busca pelo nome; o conteúdo ainda não é lido. */
    private val NAME_ONLY = setOf("chm", "djvu", "djv", "doc", "xls")

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun supported(name: String) = ext(name).let {
        it == "pdf" || it == "epub" || it in PLAIN || it in HTML || it in OFFICE || it in PALM || it in NAME_ONLY
    }

    /**
     * Extrai o texto em blocos, sem limite de caracteres. [start] é a página do PDF
     * de onde continuar. [sink] recebe o bloco e a próxima página.
     */
    fun run(c: Context, uri: Uri, name: String, start: Int, sink: (String, Int) -> Unit) {
        val e = ext(name)
        if (e in NAME_ONLY) throw Books.Unsupported("formato ${e.uppercase()}: só o nome é pesquisável")
        fun open() = c.contentResolver.openInputStream(uri) ?: error("sem acesso a $name")
        val chunker = Books.Chunker { sink(it, 0) }
        when {
            e == "pdf" -> copy(c, ::open) { pdf(c, it, start, sink) }
            e in PALM -> copy(c, ::open) { markup(Books.palm(it), chunker) }
            e == "epub" -> open().use { epub(it, chunker) }
            e in OFFICE -> open().use { office(it, chunker) }
            e in HTML -> open().use { markup(decode(it.readBytes()), chunker) }
            else -> open().use { plain(it, chunker) }
        }
        chunker.flush()
    }

    private fun copy(c: Context, open: () -> InputStream, block: (File) -> Unit) {
        val file = File.createTempFile("livro", ".tmp", c.cacheDir)
        try {
            open().use { input -> file.outputStream().use { input.copyTo(it) } }
            block(file)
        } finally {
            file.delete()
        }
    }

    private fun decode(bytes: ByteArray): String {
        val utf = String(bytes, Charsets.UTF_8)
        return if ('\uFFFD' in utf) String(bytes, charset("windows-1252")) else utf
    }

    /** Lê aos poucos; decide a codificação pelo começo do arquivo. */
    private fun plain(input: InputStream, out: Books.Chunker) {
        val stream = input.buffered(1 shl 17)
        stream.mark(1 shl 16)
        val head = ByteArray(1 shl 16)
        var n = 0
        while (n < head.size) {
            val r = stream.read(head, n, head.size - n)
            if (r < 0) break
            n += r
        }
        stream.reset()
        val utf = '\uFFFD' !in String(head, 0, maxOf(0, n - 4), Charsets.UTF_8)
        val reader = stream.reader(if (utf) Charsets.UTF_8 else charset("windows-1252"))
        val buffer = CharArray(8192)
        while (true) {
            val r = reader.read(buffer)
            if (r < 0) break
            out.add(String(buffer, 0, r))
        }
    }

    /** Remove a marcação em pedaços, para não estourar a memória em livros grandes. */
    private fun markup(source: String, out: Books.Chunker) {
        val html = Books.clean(source)
        var at = 0
        while (at < html.length) {
            var end = minOf(html.length, at + 50_000)
            if (end < html.length) {
                val tag = html.lastIndexOf('<', end)
                if (tag > at) end = tag
            }
            out.add(Html.fromHtml(html.substring(at, end), Html.FROM_HTML_MODE_LEGACY).toString().replace("\uFFFC", ""))
            at = end
        }
    }

    private fun epub(input: InputStream, out: Books.Chunker) {
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: break
            if (ext(entry.name) in HTML) {
                markup(decode(zip.readBytes()).replace(Regex("(?is)<head\\b.*?</head>"), ""), out)
                out.add("\n")
            }
        }
    }

    private fun pdf(c: Context, file: File, start: Int, sink: (String, Int) -> Unit) {
        PDFBoxResourceLoader.init(c)
        val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { document ->
                PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                    val stripper = PDFTextStripper()
                    for (page in start until document.numberOfPages) {
                        stripper.startPage = page + 1
                        stripper.endPage = page + 1
                        var text = stripper.getText(document)
                        var label = "Página ${page + 1}"
                        // Página sem texto: provavelmente digitalizada, então passa pelo OCR.
                        if (text.isBlank() && page < renderer.pageCount) {
                            renderer.openPage(page).use { p ->
                                val width = 1600
                                val height = (width.toLong() * p.height / p.width).toInt().coerceIn(1, 4000)
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                bitmap.eraseColor(Color.WHITE)
                                p.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                text = Tasks.await(ocr.process(InputImage.fromBitmap(bitmap, 0))).text
                                label += " (OCR)"
                                bitmap.recycle()
                            }
                        }
                        sink("— $label —\n$text", page + 1)
                    }
                }
            }
        } finally {
            ocr.close()
        }
    }

    private fun office(input: InputStream, out: Books.Chunker) {
        val wanted = Regex("word/(document|footnotes|header\\d*|footer\\d*)\\.xml|ppt/slides/slide\\d+\\.xml|xl/sharedStrings\\.xml|xl/worksheets/sheet\\d+\\.xml|content\\.xml")
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: break
            if (!wanted.matches(entry.name)) continue
            val p = Xml.newPullParser()
            p.setInput(zip, null)
            // Em planilhas, o texto está em sharedStrings; das abas entram só os números.
            val sheet = entry.name.startsWith("xl/worksheets/")
            var shared = false
            var keep = false
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                val tag = p.name?.substringAfter(':')
                when (p.eventType) {
                    XmlPullParser.START_TAG -> {
                        if (tag == "c") shared = p.getAttributeValue(null, "t") == "s"
                        keep = if (sheet) (tag == "v" && !shared) || tag == "t" else tag != "instrText"
                    }
                    XmlPullParser.TEXT -> if (keep) { out.add(p.text); if (sheet) out.add(" ") }
                    XmlPullParser.END_TAG -> {
                        if (tag == "p" || tag == "h" || tag == "si" || tag == "row") out.add("\n")
                        if (tag == "v" || tag == "t") keep = false
                    }
                }
            }
        }
    }
}
