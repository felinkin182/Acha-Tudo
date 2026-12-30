package br.lipe.achatudo

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/** Texto de livros PalmDOC (.pdb/.prc) e MOBI/AZW sem DRM. Kotlin puro. */
object Books {
    class Unsupported(message: String) : Exception(message)

    /** Junta o texto em blocos de cerca de [size] caracteres, sem partir palavras. */
    class Chunker(private val size: Int = 20_000, private val sink: (String) -> Unit) {
        private val buffer = StringBuilder()
        fun add(s: CharSequence) {
            buffer.append(s)
            while (buffer.length >= size) {
                var cut = size
                while (cut > size / 2 && !buffer[cut - 1].isWhitespace()) cut--
                if (cut <= size / 2) cut = size
                sink(buffer.substring(0, cut))
                buffer.delete(0, cut)
            }
        }
        fun flush() {
            if (buffer.isNotBlank()) sink(buffer.toString())
            buffer.setLength(0)
        }
    }

    private val NOISE = Regex("(?is)<(script|style|noscript)\\b.*?</\\1>|data:[^\"')\\s>]+")
    private val BLOB = Regex("[A-Za-z0-9+/=]{80,}")

    /** Tira da marcação o que não é texto legível. */
    fun clean(html: String) = BLOB.replace(NOISE.replace(html, " "), " ")

    fun decompress(data: ByteArray, length: Int = data.size): ByteArray {
        var out = ByteArray(maxOf(8192, length * 2))
        var n = 0
        fun put(b: Int) {
            if (n == out.size) out = out.copyOf(n * 2)
            out[n++] = b.toByte()
        }
        var i = 0
        while (i < length) {
            val c = data[i++].toInt() and 255
            if (c in 1..8) {
                repeat(c) { if (i < length) put(data[i++].toInt()) }
            } else if (c < 128) {
                put(c)
            } else if (c >= 192) {
                put(32)
                put(c xor 128)
            } else if (i < length) {
                val pair = ((c shl 8) or (data[i++].toInt() and 255)) and 0x3FFF
                val back = pair shr 3
                if (back in 1..n) repeat((pair and 7) + 3) { put(out[n - back].toInt()) }
            }
        }
        return out.copyOf(n)
    }

    /** Tamanho útil do registro, descontando os dados extras que o MOBI põe no final. */
    private fun payload(r: ByteArray, flags: Int): Int {
        var end = r.size
        var f = flags shr 1
        while (f != 0) {
            if (f and 1 != 0) {
                var value = 0
                var shift = 0
                var i = end - 1
                while (i >= 0) {
                    val b = r[i--].toInt() and 255
                    value = value or ((b and 127) shl shift)
                    shift += 7
                    if (b and 128 != 0 || shift >= 28) break
                }
                end = maxOf(0, end - value)
            }
            f = f shr 1
        }
        if (flags and 1 != 0 && end > 0) end = maxOf(0, end - ((r[end - 1].toInt() and 3) + 1))
        return end
    }

    /** Devolve o texto (pode conter marcação HTML, no caso do MOBI). */
    fun palm(file: File): String = RandomAccessFile(file, "r").use { f ->
        fun read(at: Long, n: Int) = ByteArray(n).also { f.seek(at); f.readFully(it) }
        fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 255) shl 8) or (b[o + 1].toInt() and 255)
        fun u32(b: ByteArray, o: Int) = (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()

        val head = read(0, 78)
        val kind = String(head, 60, 8, Charsets.ISO_8859_1)
        if (kind != "BOOKMOBI" && kind != "TEXtREAd") throw Unsupported("tipo de PDB não suportado: $kind")
        val count = u16(head, 76)
        val table = read(78, count * 8)
        fun record(i: Int): ByteArray {
            val start = u32(table, i * 8)
            val end = if (i + 1 < count) u32(table, (i + 1) * 8) else f.length()
            return read(start, (end - start).toInt())
        }

        val first = record(0)
        val compression = u16(first, 0)
        val textRecords = u16(first, 8)
        var charset = charset("windows-1252")
        var flags = 0
        if (kind == "BOOKMOBI") {
            if (u16(first, 12) != 0) throw Unsupported("livro protegido por DRM")
            val headerLength = u32(first, 20)
            if (u32(first, 28) == 65001L) charset = Charsets.UTF_8
            if (headerLength >= 0xE4 && first.size >= 0xF4) flags = u16(first, 0xF2)
        }
        if (compression != 1 && compression != 2) throw Unsupported("compressão HUFF/CDIC não suportada")

        val bytes = ByteArrayOutputStream()
        for (i in 1..minOf(textRecords, count - 1)) {
            val r = record(i)
            val n = payload(r, flags)
            bytes.write(if (compression == 2) decompress(r, n) else r.copyOf(n))
        }
        bytes.toString(charset.name())
    }
}
