package br.lipe.achatudo

import java.text.Normalizer

/** Núcleo de busca: Kotlin puro, sem dependências do Android. */
object Query {
    private val WORD = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*")
    private val MARKS = Regex("\\p{M}+")
    private val TOKEN = Regex("-?\"[^\"]*\"|\\(|\\)|-(?=\\()|[^\\s()\"]+")

    fun norm(s: String) = MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase()

    sealed class Node
    data class Term(val text: String) : Node()
    data class Phrase(val text: String) : Node()
    data class And(val a: Node, val b: Node) : Node()
    data class Or(val a: Node, val b: Node) : Node()
    data class Not(val a: Node) : Node()

    /** Aceita E/AND, OU/OR, NAO/NÃO/NOT/-, parênteses e "frase exata". */
    fun parse(q: String): Node? {
        val t = TOKEN.findAll(q).map { it.value }.toList()
        var i = 0
        fun join(a: Node?, b: Node?, f: (Node, Node) -> Node) = if (a == null) b else if (b == null) a else f(a, b)
        lateinit var or: () -> Node?
        fun unary(): Node? {
            val x = t.getOrNull(i++) ?: return null
            return when {
                x == "NOT" || x == "NAO" || x == "NÃO" || x == "-" -> unary()?.let { Not(it) }
                x == "(" -> or().also { if (t.getOrNull(i) == ")") i++ }
                x == ")" || x == "E" || x == "AND" || x == "OU" || x == "OR" -> unary()
                x.startsWith("-\"") -> Not(Phrase(x.drop(2).dropLast(1)))
                x.startsWith("\"") -> x.trim('"').takeIf { it.isNotBlank() }?.let { Phrase(it) }
                else -> {
                    val words = WORD.findAll(norm(x)).map { Term(it.value) as Node }.toList()
                    val n = words.reduceOrNull { a, b -> And(a, b) }
                    if (x.startsWith("-")) n?.let { Not(it) } else n
                }
            }
        }
        fun and(): Node? {
            var n = unary()
            while (i < t.size && t[i] != ")" && t[i] != "OU" && t[i] != "OR") n = join(n, unary(), ::And)
            return n
        }
        or = {
            var n = and()
            while (t.getOrNull(i) == "OU" || t.getOrNull(i) == "OR") { i++; n = join(n, and(), ::Or) }
            n
        }
        var root = or()
        while (i < t.size) { i++; root = join(root, or(), ::And) }
        return root
    }

    /** Damerau-Levenshtein, interrompido quando passa de [max]. */
    fun distance(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        var p2 = IntArray(b.length + 1)
        var p = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val c = IntArray(b.length + 1)
            c[0] = i
            var low = i
            for (j in 1..b.length) {
                var x = minOf(p[j] + 1, c[j - 1] + 1, p[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) x = minOf(x, p2[j - 2] + 1)
                c[j] = x
                low = minOf(low, x)
            }
            if (low > max) return max + 1
            p2 = p
            p = c
        }
        return p[b.length]
    }

    data class Match(val score: Int, val hits: List<IntRange>)

    /** Use uma instância por busca: guarda o cache de palavras parecidas. */
    class Matcher(private val root: Node, private val fuzzy: Boolean) {
        private val cache = HashMap<String, HashMap<String, Int>>()

        private fun wordScore(term: String, word: String): Int = cache.getOrPut(term) { HashMap() }.getOrPut(word) {
            val max = if (!fuzzy || term.all { it.isDigit() } || term.length < 4) 0 else if (term.length < 8) 1 else 2
            when {
                word == term -> 10
                word.startsWith(term) -> 6
                term.length >= 3 && term in word -> 4
                max > 0 -> distance(term, word, max).let { if (it <= max) 3 - it else 0 }
                else -> 0
            }
        }

        fun match(name: String, text: String): Match? {
            val words = WORD.findAll(text).map { norm(it.value) to it.range }.toList()
            val nname = norm(name)
            val (normText, map) = if (hasPhrase(root)) fold(text) else "" to IntArray(0)

            fun eval(n: Node): Match? = when (n) {
                is Term -> {
                    var best = 0
                    val hits = ArrayList<IntRange>()
                    for ((w, r) in words) {
                        val s = wordScore(n.text, w)
                        if (s > 0) { hits.add(r); best = maxOf(best, s) }
                    }
                    val inName = n.text in nname
                    if (hits.isEmpty() && !inName) null
                    else Match(best * 10 + minOf(hits.size, 50) + if (inName) 40 else 0, hits)
                }
                is Phrase -> {
                    val p = norm(n.text).trim().replace(Regex("\\s+"), " ")
                    val hits = ArrayList<IntRange>()
                    var at = normText.indexOf(p)
                    while (p.isNotEmpty() && at >= 0) {
                        hits.add(map[at]..map[at + p.length - 1])
                        at = normText.indexOf(p, at + p.length)
                    }
                    if (hits.isEmpty() && p !in nname) null else Match(100 + hits.size, hits)
                }
                is And -> eval(n.a)?.let { a -> eval(n.b)?.let { b -> Match(a.score + b.score, a.hits + b.hits) } }
                is Or -> {
                    val a = eval(n.a)
                    val b = eval(n.b)
                    if (a == null) b else if (b == null) a else Match(a.score + b.score, a.hits + b.hits)
                }
                is Not -> if (eval(n.a) == null) Match(0, emptyList()) else null
            }

            val m = eval(root) ?: return null
            val clean = ArrayList<IntRange>()
            for (h in m.hits.sortedBy { it.first }) if (clean.isEmpty() || h.first > clean.last().last) clean.add(h)
            return Match(m.score, clean)
        }

        private fun hasPhrase(n: Node): Boolean = when (n) {
            is Phrase -> true
            is Term -> false
            is And -> hasPhrase(n.a) || hasPhrase(n.b)
            is Or -> hasPhrase(n.a) || hasPhrase(n.b)
            is Not -> hasPhrase(n.a)
        }

        /** Texto sem acentos e com espaços unificados, com o índice original de cada caractere. */
        private fun fold(s: String): Pair<String, IntArray> {
            val out = StringBuilder()
            val map = ArrayList<Int>(s.length)
            s.forEachIndexed { i, c ->
                val f = if (c.isWhitespace()) " " else if (c.code < 128) c.lowercaseChar().toString() else norm(c.toString())
                for (x in f) if (x != ' ' || out.lastOrNull() != ' ') { out.append(x); map.add(i) }
            }
            return out.toString() to map.toIntArray()
        }
    }

    /** Palavras do vocabulário que atendem ao termo, das mais parecidas para as menos. */
    fun expand(term: String, vocab: Sequence<String>, fuzzy: Boolean, limit: Int = 200): List<String> {
        val max = if (!fuzzy || term.all { it.isDigit() } || term.length < 4) 0 else if (term.length < 8) 1 else 2
        return vocab.mapNotNull { w ->
            val s = when {
                w == term -> 10
                w.startsWith(term) -> 6
                term.length >= 3 && term in w -> 4
                max > 0 -> distance(term, w, max).let { if (it <= max) 3 - it else 0 }
                else -> 0
            }
            if (s > 0) w to s else null
        }.toList().sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Combina os conjuntos de documentos de cada termo conforme os operadores. */
    fun <T> eval(n: Node, all: Set<T>, leaf: (Node) -> Set<T>): Set<T> = when (n) {
        is Term, is Phrase -> leaf(n)
        is And -> eval(n.a, all, leaf) intersect eval(n.b, all, leaf)
        is Or -> eval(n.a, all, leaf) union eval(n.b, all, leaf)
        is Not -> all - eval(n.a, all, leaf)
    }

    /** Termos e frases que devem ser destacados (os negados ficam de fora). */
    fun positives(n: Node): List<Node> = when (n) {
        is Term, is Phrase -> listOf(n)
        is And -> positives(n.a) + positives(n.b)
        is Or -> positives(n.a) + positives(n.b)
        is Not -> emptyList()
    }

    fun highlight(root: Node, text: String, fuzzy: Boolean): List<IntRange> {
        val clean = ArrayList<IntRange>()
        positives(root).flatMap { Matcher(it, fuzzy).match("", text)?.hits.orEmpty() }
            .sortedBy { it.first }
            .forEach { if (clean.isEmpty() || it.first > clean.last().last) clean.add(it) }
        return clean
    }
}
