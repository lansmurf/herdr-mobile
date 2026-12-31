package io.github.lansmurf.herdr

private val whitespace = Regex("""\s+""")
private val wordBreak = Regex("""[\s._/-]+""")

internal fun ranked(peers: List<Peer>, query: String, recent: List<String>): List<Peer> {
    val tokens = query.trim().lowercase().split(whitespace)
    val phrase = tokens.joinToString(" ")
    return peers.mapNotNull { peer ->
        val name = peer.name.lowercase()
        val space = peer.space.lowercase()
        val prefixes = (space + " " + name).split(wordBreak)
        val detail = (peer.title + " " + peer.preview).lowercase()
        val score = when {
            name.startsWith(phrase) -> 0
            space.startsWith(phrase) -> 1
            tokens.size > 1 && tokens.all { token -> prefixes.any { it.startsWith(token) } } -> 2
            tokens.all { token -> name.startsWith(token) || space.startsWith(token) || token in detail } -> 3
            else -> return@mapNotNull null
        }
        peer to score
    }.sortedWith(compareBy({ it.second },
        { recent.indexOf(it.first.terminal).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE },
        { it.first.priority })).map { it.first }
}
