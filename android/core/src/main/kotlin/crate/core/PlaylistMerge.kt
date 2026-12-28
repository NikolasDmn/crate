package crate.core

/** The outcome of a merge. [otherOrderLost] is true when both sides reordered and the phone's order was used. */
data class Merged(val songIds: List<String>, val otherOrderLost: Boolean)

/**
 * Settles a playlist that changed on the phone and on the server since [base].
 *
 * - Songs added on either side are kept, next to the song they were added after.
 * - A song removed on one side goes, unless the other side moved it.
 * - One side's new order is used. If both have one, the phone's wins.
 *
 * A song can be on a playlist more than once, so each occurrence counts on its own.
 */
fun mergePlaylist(base: List<String>, phone: List<String>, server: List<String>): Merged {
    val b = occurrences(base)
    val p = occurrences(phone)
    val s = occurrences(server)
    if (p == b) return Merged(server, false)
    if (s == b || s == p) return Merged(phone, false)

    val inBase = b.toSet()
    val inPhone = p.toSet()
    val inServer = s.toSet()
    val movedOnPhone = moved(b, p)
    val movedOnServer = moved(b, s)
    val removed = inBase.filterTo(mutableSetOf()) {
        (it !in inPhone && it !in movedOnServer) || (it !in inServer && it !in movedOnPhone)
    }

    val (lead, follow) = if (movedOnPhone.isNotEmpty() || movedOnServer.isEmpty()) p to s else s to p
    val result = lead.filterTo(mutableListOf()) { it !in removed }
    val placed = result.toMutableSet()
    var after: Occurrence? = null
    for (song in follow) {
        if (song in removed) continue
        if (placed.add(song)) result.add(if (after == null) 0 else result.indexOf(after) + 1, song)
        after = song
    }
    return Merged(result.map { it.songId }, movedOnPhone.isNotEmpty() && movedOnServer.isNotEmpty())
}

private data class Occurrence(val songId: String, val number: Int)

private fun occurrences(songs: List<String>): List<Occurrence> {
    val seen = mutableMapOf<String, Int>()
    return songs.map { id -> Occurrence(id, seen.merge(id, 1, Int::plus)!!) }
}

/** The songs that changed place, as few as possible: the ones outside the longest run still in the old order. */
private fun moved(base: List<Occurrence>, now: List<Occurrence>): Set<Occurrence> {
    val place = base.withIndex().associate { (i, song) -> song to i }
    val common = now.filter { it in place }
    val tails = mutableListOf<Int>() // indexes into common, by run length
    val previous = IntArray(common.size) { -1 }
    common.forEachIndexed { i, song ->
        val at = tails.binarySearchBy(place.getValue(song)) { place.getValue(common[it]) }.let { if (it < 0) -it - 1 else it }
        if (at > 0) previous[i] = tails[at - 1]
        if (at == tails.size) tails += i else tails[at] = i
    }
    val kept = mutableSetOf<Occurrence>()
    var i = tails.lastOrNull() ?: -1
    while (i >= 0) {
        kept += common[i]
        i = previous[i]
    }
    return common.filterTo(mutableSetOf()) { it !in kept }
}
