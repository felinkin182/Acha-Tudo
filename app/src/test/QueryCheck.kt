import br.lipe.achatudo.Books
import br.lipe.achatudo.Query
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

var fails = 0
fun check(label: String, ok: Boolean) { if (!ok) fails++; println("${if (ok) "ok" else "FALHOU"} $label") }

fun main() {
    val docs = mapOf(
        1 to "Contrato de locação em Fortaleza. Vence em março.",
        2 to "Aluguel do contrato: 1200",
        3 to "Reunião sobre orçamento.",
    )
    val vocab = docs.values.flatMap { Query.norm(it).split(Regex("[^\\p{L}\\p{N}]+")) }.filter { it.isNotEmpty() }.distinct()
    fun search(q: String, fuzzy: Boolean = true) = Query.eval(Query.parse(q)!!, docs.keys) { leaf ->
        if (leaf is Query.Term) {
            val words = Query.expand(leaf.text, vocab.asSequence(), fuzzy).toSet()
            docs.filterValues { t -> Query.norm(t).split(Regex("[^\\p{L}\\p{N}]+")).any { it in words } }.keys
        } else docs.filterValues { Query.highlight(leaf, it, false).isNotEmpty() }.keys
    }
    fun q(s: String, vararg want: Int, fuzzy: Boolean = true) = check(s, search(s, fuzzy) == want.toSet())
    q("contrato", 1, 2)
    q("contarto", 1, 2)
    q("contarto", fuzzy = false)
    q("contrato E aluguel", 2)
    q("aluguel OU orçamento", 2, 3)
    q("contrato -aluguel", 1)
    q("(locacao OU reuniao) -marco", 3)
    q("\"locacao em fortaleza\"", 1)
    val h = Query.highlight(Query.parse("locacao -xyz OU marco")!!, docs.getValue(1), true)
    check("destaques", h.map { docs.getValue(1).substring(it) } == listOf("locação", "março"))
    for (s in listOf("(", ")", "-", "OU", "\"", "((a", "a))b", "NOT")) Query.parse(s)

    // PalmDOC: literal, espaço+letra, cópia de trecho anterior e bloco de bytes crus
    val packed = byteArrayOf(97, 98, 99, 0x80.toByte(), 0x18, 0xE1.toByte(), 2, 0xC3.toByte(), 0xA9.toByte())
    check("descompressão", Books.decompress(packed).toString(Charsets.UTF_8) == "abcabc aé")

    val text = "Protocolo de exemplo".toByteArray()
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).apply {
        write(ByteArray(60)); writeBytes("TEXtREAd"); write(ByteArray(8)); writeShort(2)
        writeInt(94); writeInt(0); writeInt(110); writeInt(0)
        writeShort(1); writeShort(0); writeInt(text.size); writeShort(1); writeShort(4096); writeInt(0)
        write(text)
    }
    val file = File.createTempFile("teste", ".pdb").apply { writeBytes(bytes.toByteArray()) }
    check("pdb PalmDOC", Books.palm(file) == "Protocolo de exemplo")
    file.delete()

    val parts = ArrayList<String>()
    val big = "palavra ".repeat(100_000)
    Books.Chunker { parts.add(it) }.apply { add(big); flush() }
    check("blocos sem perda", parts.joinToString("") == big && parts.all { it.length <= 20_000 })

    val page = "<p>texto bom</p><script>var x=017</script><img src=\"data:image/png;base64,AAAA017\"> " + "Ab01".repeat(40)
    val visible = Books.clean(page)
    check("limpeza de HTML", "texto bom" in visible && "017" !in visible && "Ab01Ab01" !in visible)
    println(if (fails == 0) "TUDO OK" else "$fails falhas")
}
