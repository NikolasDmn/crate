package crate.core

/** What to do when a song doesn't play: wait, try again or go on, so that the music doesn't just stop. */
class Stumbles {
    enum class Why {
        /** No connection, or a server that is busy or down. */
        LOST,
        /** The file can't be played. What was kept of it may be damaged. */
        BROKEN,
        /** The server hasn't got it any more, or can't get it. */
        GONE,
        /** Something that the next song would run into as well, such as a sign-in that ended. */
        OTHER,
    }

    sealed interface Step {
        /** Load the same song again after a while. [fresh] means without what was kept of it. */
        data class Again(val afterS: Int, val fresh: Boolean = false) : Step
        data object Next : Step

        /** The next song that is on the phone. */
        data object NextHere : Step
        data object Stop : Step
    }

    private var waits = 0
    private var fresh = false
    private var skipped = 0

    /** [offline]: the phone has no network at all. [underWay]: part of the song was heard. [here]: a later song is on the phone. */
    fun next(why: Why, offline: Boolean, underWay: Boolean, here: Boolean): Step = when (why) {
        // For nine minutes, a long tunnel, so music goes on by itself. Not for longer, as music starting by itself much
        // later would be a surprise.
        Why.LOST -> if (here && (waits >= PATIENCE || offline && !underWay)) Step.NextHere
            else WAITS_S.getOrNull(waits++)?.let { Step.Again(it) } ?: Step.Stop
        Why.BROKEN -> if (fresh) skip() else Step.Again(0, fresh = true).also { fresh = true }
        Why.GONE -> skip()
        Why.OTHER -> Step.Stop
    }

    // When nothing plays, the trouble is not with the songs. Racing through the queue would only lose the place in it.
    private fun skip() = if (skipped++ < MOST_SKIPPED) Step.Next else Step.Stop

    /** The song is loaded. */
    fun loaded() { waits = 0 }

    /** Somebody pressed play again, so it is worth trying as long as the first time. */
    fun asked() {
        waits = 0
        skipped = 0
    }

    /** Another song is up. */
    fun moved() {
        waits = 0
        fresh = false
    }

    /** Music was heard for a while. */
    fun heard() { skipped = 0 }

    private companion object {
        val WAITS_S = listOf(2, 5, 10, 20, 30) + List(8) { 60 }
        const val PATIENCE = 2
        const val MOST_SKIPPED = 3
    }
}
