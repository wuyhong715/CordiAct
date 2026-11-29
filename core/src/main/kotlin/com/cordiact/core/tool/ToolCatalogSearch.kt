package com.cordiact.core.tool

private val QUERY_TERMS = Regex("[\\p{L}\\p{N}_]+")

/** Scores only definitions the host has already admitted to the turn. */
internal fun rankToolSearch(candidates: Sequence<ToolDefinition>, query: String, limit: Int): List<ToolDefinition> {
    val normalized = query.trim().lowercase()
    require(normalized.length in 1..MAX_TOOL_SEARCH_QUERY_CHARS)
    val terms = QUERY_TERMS.findAll(normalized).map { it.value }.distinct().toList()
    if (terms.isEmpty()) return emptyList()
    return candidates.mapNotNull { definition ->
        val descriptor = definition.descriptor
        val id = descriptor.id.lowercase()
        val name = descriptor.name.lowercase()
        val text = buildString {
            append(id).append(' ').append(name).append(' ').append(descriptor.description.lowercase())
            append(' ').append(descriptor.ownerPluginId.lowercase())
            descriptor.searchKeywords.forEach { append(' ').append(it.lowercase()) }
            descriptor.inputSchema.parameters.forEach {
                append(' ').append(it.name.lowercase())
                it.description?.let { description -> append(' ').append(description.lowercase()) }
            }
        }
        val relevance = when (normalized) {
            id -> 4 * terms.size + 2
            name -> 4 * terms.size + 1
            else -> terms.fold(0) { score, term ->
                score + when {
                    term in id || term in name -> 3
                    term in text -> 1
                    else -> 0
                }
            }
        }
        if (relevance > 0) relevance to definition else null
    }.sortedWith(compareByDescending<Pair<Int, ToolDefinition>> { it.first }.thenBy { it.second.descriptor.id })
        .take(limit).map { it.second }.toList()
}
