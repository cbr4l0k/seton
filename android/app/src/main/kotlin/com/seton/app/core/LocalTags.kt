package com.seton.app.core

/** [LocalCoreBridge]'s copy of seton-core's `logic/suggestions.rs` and `extract_inline_tags`. */
internal object LocalTags {
    private const val MAX_SUGGESTIONS = 6
    private val FENCE = Regex("^\\s*(```|~~~)")
    // Code spans and links are matched first, so a `#` inside them is never a tag.
    private val TOKEN = Regex("""`[^`]*(?:`|$)|https?://\S*|(?<![^\s(\[{,;"'])#(\p{L}[\p{L}\p{N}_/-]*)""")
    private val HEX_COLOR = Regex("(?=.*[0-9])(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})")

    fun extract(body: String): List<String> {
        var fenced = false
        return body.lines().flatMap { line ->
            if (FENCE.containsMatchIn(line)) {
                fenced = !fenced
                return@flatMap emptyList()
            }
            if (fenced) emptyList() else TOKEN.findAll(line).map { it.groupValues[1].trimEnd('-', '_', '/') }.toList()
        }.filter { it.isNotEmpty() && !HEX_COLOR.matches(it) }.distinctBy { it.lowercase() }
    }

    fun rank(query: String, selected: List<String>, vocabulary: TagVocabulary): List<String> {
        val wanted = query.trim().lowercase()
        val taken = selected.mapTo(mutableSetOf()) { it.trim().lowercase() }
        val boosts = mutableMapOf<String, Long>()
        for (pair in vocabulary.pairs) {
            val left = pair.left.lowercase()
            val right = pair.right.lowercase()
            if (left in taken) boosts.merge(right, pair.useCount * 10, Long::plus)
            if (right in taken) boosts.merge(left, pair.useCount * 10, Long::plus)
        }
        return vocabulary.tags
            .filter { it.label.lowercase() !in taken }
            .mapNotNull { tag ->
                val key = tag.label.lowercase()
                match(wanted, key)?.let { tag to it + (boosts[key] ?: 0) }
            }
            .sortedWith(
                compareByDescending<Pair<KnownTag, Long>> { it.second }
                    .thenByDescending { it.first.useCount }
                    .thenBy { it.first.label.lowercase() }
            )
            .take(MAX_SUGGESTIONS)
            .map { it.first.label }
    }

    private fun match(query: String, label: String): Long? = when {
        query.isEmpty() -> 0
        label == query -> 1000
        label.startsWith(query) -> 700
        query in label -> 500
        label.fold(0) { found, c -> if (found < query.length && query[found] == c) found + 1 else found } ==
            query.length -> 300
        else -> null
    }
}
