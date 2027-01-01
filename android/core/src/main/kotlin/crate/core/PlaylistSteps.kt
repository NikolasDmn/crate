package crate.core

/** One small change to a playlist on the server. */
sealed interface PlaylistStep {
    /** At the end of the list, in this order. */
    data class Add(val songIds: List<String>) : PlaylistStep

    /** So that it is at [to] afterwards. */
    data class Move(val songId: String, val to: Int) : PlaylistStep

    data class Remove(val songIds: List<String>) : PlaylistStep
}

/**
 * How to turn the playlist [from] into [to] without ever taking away a song that stays: new songs
 * come first, then moves, and removals last. Stopping anywhere leaves every wanted song in place.
 *
 * Null when it can't be done in small steps: more than [mostMoves] songs change place, or a song that
 * is on the list twice is involved, which the server can't tell apart.
 */
fun playlistSteps(from: List<String>, to: List<String>, mostMoves: Int = 40): List<PlaylistStep>? {
    val before = from.groupingBy { it }.eachCount()
    val after = to.groupingBy { it }.eachCount()
    val added = after.keys.filter { it !in before }
    val removed = before.keys.filter { it !in after }
    val both = before.keys.filter { it in after }
    if (added.any { after.getValue(it) > 1 } || both.any { before[it] != after[it] }) return null

    val here = from.toMutableList()
    val steps = mutableListOf<PlaylistStep>()
    val new = to.filter { it !in before }
    if (new.isNotEmpty()) {
        steps += PlaylistStep.Add(new)
        here += new
    }
    // The songs in the longest run that is already in the right order stay put.
    val settled = longestRun(here.filter { it in after }, to)
    var moves = 0
    var at = -1 // where the previous wanted song is
    for ((i, song) in to.withIndex()) {
        if (i !in settled) {
            if (after.getValue(song) > 1 || ++moves > mostMoves) return null
            val old = here.indexOf(song)
            here.removeAt(old)
            val next = (if (old < at) at - 1 else at) + 1
            here.add(next, song)
            steps += PlaylistStep.Move(song, next)
            at = next
        } else {
            at = (at + 1 until here.size).first { here[it] == song }
        }
    }
    if (removed.isNotEmpty()) steps += PlaylistStep.Remove(removed)
    return steps
}

/** Indexes into [to] of the songs that are already in that order in [here]. Both hold the same songs. */
private fun longestRun(here: List<String>, to: List<String>): Set<Int> {
    val places = mutableMapOf<String, ArrayDeque<Int>>()
    here.forEachIndexed { i, song -> places.getOrPut(song) { ArrayDeque() } += i }
    val place = to.map { places.getValue(it).removeFirst() }
    val tails = mutableListOf<Int>()
    val previous = IntArray(to.size) { -1 }
    for (i in to.indices) {
        val at = tails.binarySearchBy(place[i]) { place[it] }.let { if (it < 0) -it - 1 else it }
        if (at > 0) previous[i] = tails[at - 1]
        if (at == tails.size) tails += i else tails[at] = i
    }
    val kept = mutableSetOf<Int>()
    var i = tails.lastOrNull() ?: -1
    while (i >= 0) {
        kept += i
        i = previous[i]
    }
    return kept
}
