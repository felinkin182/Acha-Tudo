package br.lipe.achatudo

data class Hit(val doc: Doc, val chunks: List<Long>)

object Search {
    fun run(db: Db, root: Query.Node, fuzzy: Boolean): List<Hit> {
        val docs = db.all().associateBy { it.id }
        val names = docs.mapValues { Query.norm(it.value.name) }
        val vocabulary by lazy { db.vocabulary() }
        val found = HashMap<Query.Node, Map<Long, List<Long>>>()

        fun leaf(n: Query.Node): Set<Long> {
            val text = when (n) {
                is Query.Term -> n.text
                is Query.Phrase -> Query.norm(n.text).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.joinToString(" ")
                else -> ""
            }
            val pairs = if (text.isEmpty()) emptyList() else if (n is Query.Phrase) db.find("\"$text\"")
            else Query.expand(text, vocabulary.asSequence(), fuzzy).chunked(50).flatMap { db.find(it.joinToString(" OR ")) }
            val byDoc = pairs.distinct().groupBy({ it.first }, { it.second })
            found[n] = byDoc
            val byName = if (text.isEmpty()) emptySet() else names.filterValues { text in it }.keys
            return byDoc.keys + byName
        }

        val ids = Query.eval(root, docs.keys, ::leaf)
        val positive = Query.positives(root)
        return ids.mapNotNull { id ->
            val d = docs[id] ?: return@mapNotNull null
            Hit(d, positive.flatMap { found[it]?.get(id).orEmpty() }.distinct().sorted())
        }
    }
}
