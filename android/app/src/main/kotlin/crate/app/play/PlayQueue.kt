package crate.app.play

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import crate.app.graph
import crate.app.has
import crate.core.Places
import crate.core.ServerError
import crate.core.Shuffle
import crate.core.Similar
import crate.core.Song
import crate.core.isVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.concurrent.Executors

/**
 * What plays, and what comes next: the order, the part of it a speaker holds, what follows when it runs out,
 * and how it all is found again after a restart. [PlaybackService] makes the sound and answers the outside.
 * Main thread only.
 */
class PlayQueue(private val context: Context, private val phone: ExoPlayer, private val host: Host) : Closeable {
    interface Host {
        /** The phone's player, or the one that can move to a speaker. */
        val player: Player
        val casting: Boolean

        /** The sleep timer ends the music with this song. */
        val stopsHere: Boolean
        fun stopCasting()

        /** The queue is about to have this many songs. */
        fun announce(songs: Int)
        fun onShuffled()
    }

    private val graph = context.graph
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val player get() = host.player
    private val casting get() = host.casting
    val window = CastWindow()

    /** The account the queue belongs to. Empty while there is none, or while queues are being swapped. */
    var account = ""
        private set

    /**
     * Whether the queue is in a shuffled order. The phone's player has a switch for it and a speaker has
     * none, so while casting this is the switch, and the app is told of it through the session.
     */
    var shuffled = false

    /** Entries that played to their end. They can lie ahead again once a queue has started over. */
    private val heard = mutableSetOf<String>()

    fun heard(item: MediaItem?) {
        item?.queueEntry()?.let { heard += it.entry }
    }

    /** The account whose queue went to the speaker. */
    private var castAccount = ""

    fun open() {
        restore(SavedQueue.load(context, graph.accountKey))
        account = graph.accountKey
    }

    override fun close() = saver.close()

    fun ready(item: MediaItem): MediaItem =
        item.buildUpon().setUri(songUri(item.mediaId)).setCustomCacheKey(graph.downloads.key(item.mediaId)).build()

    fun speakerPlays(item: MediaItem) = Casting.canPlay(item, graph.crate.extras.value.speakersPlayVideos)

    /** Songs to add: as many of them as the speaker takes now, if one is playing. */
    fun adding(items: List<MediaItem>) =
        if (casting) window.fit(items.filter { speakerPlays(it) }) else items.also { host.announce(player.mediaItemCount + it.size) }

    /** A new queue. What was added by hand and not heard yet comes along. A speaker gets the part around the first song to play. */
    fun queueOf(wanted: List<MediaItem>, at: Int, positionMs: Long): MediaSession.MediaItemsWithStartPosition {
        val items = withAdded(wanted, at.coerceAtLeast(0))
        if (!casting) {
            if (items.size > PlaybackService.LONGEST_SHARED) host.announce(items.size)
            return MediaSession.MediaItemsWithStartPosition(items, at, positionMs)
        }
        val playable = items.filter { speakerPlays(it) }
        if (playable.isEmpty()) throw UnsupportedOperationException("Nothing a speaker can play")
        castAccount = account
        val start = items.take(at.coerceAtLeast(0)).count { speakerPlays(it) }.coerceAtMost(playable.size - 1)
        val part = window.open(playable, start)
        return MediaSession.MediaItemsWithStartPosition(part.items, part.index, positionMs)
    }

    /** [items] with the songs that were added by hand to the queue until now, straight after the one at [at]. */
    private fun withAdded(items: List<MediaItem>, at: Int): List<MediaItem> {
        val first = items.getOrNull(at) ?: return items
        val ahead = (player.currentMediaItemIndex + 1 until player.mediaItemCount).map { player.getMediaItemAt(it) } + if (casting) window.rest else emptyList()
        // The song that was picked now has its turn already.
        val added = ahead.mapNotNull { it.queueEntry() }.filter { it.added && it.entry !in heard && it.song.id != first.mediaId }
        heard.clear()
        val place = first.queueEntry()?.place ?: 0.0
        val kept = added.mapIndexed { i, entry -> ready(entry.song.toMediaItem(place + (i + 1) / 10_000.0, entry.from, added = true)) }
        return items.take(at + 1) + kept + items.drop(at + 1)
    }

    /** After everything else that was added by hand. False when a speaker is on that can't play it. */
    fun addFromGuest(song: Song) = add(song, GUESTS)

    /** From crate's web page, which is as good as by hand. */
    fun addFromPage(song: Song) = add(song, null)

    private fun add(song: Song, from: String?): Boolean {
        val now = player.currentMediaItem?.queueEntry()
        if (now == null) {
            player.setMediaItem(ready(song.toMediaItem(from = from ?: song.album, added = true)))
            player.prepare()
            player.play()
            return true
        }
        val ranOut = player.playbackState == Player.STATE_ENDED
        val at = player.currentMediaItemIndex
        val ahead = (at + 1 until player.mediaItemCount).takeWhile { player.getMediaItemAt(it).queueEntry()?.added == true }.size
        // Stays next to the playing song when shuffle is turned off.
        val items = adding(listOf(ready(song.toMediaItem(now.place + (1 + ahead) / 10_000.0, from ?: now.from, added = true))))
        player.addMediaItems(at + 1 + ahead, items)
        // It moves up rather than playing twice, when an album or a long shuffle would have come to it later.
        if (!casting) (player.mediaItemCount - 1 downTo at + 2 + ahead).forEach { if (player.getMediaItemAt(it).mediaId == song.id) player.removeMediaItem(it) }
        // The music had stopped for want of songs, so it goes on with this one.
        if (ranOut && items.isNotEmpty()) player.seekToDefaultPosition(at + 1)
        return items.isNotEmpty()
    }

    /** The playing song and those added by hand or by guests that wait behind it, by id. The rest of a queue can be hours away. */
    fun coming(): Set<String> {
        val at = player.currentMediaItemIndex
        return (at until player.mediaItemCount).map { player.getMediaItemAt(it) }
            .filterIndexed { i, item -> i == 0 || item.queueEntry()?.added == true }.mapTo(mutableSetOf()) { it.mediaId }
    }

    // --- Moving to a speaker and back ---

    /** The queue goes along to the speaker, and comes back whole and paused when casting ends. */
    fun move(from: Player, to: Player) {
        val items = List(from.mediaItemCount) { from.getMediaItemAt(it) }
        val at = from.currentMediaItemIndex
        if (to === phone) {
            to.playWhenReady = false
            // Nothing arrived there, or another account's queue is here by now.
            if (items.isEmpty() || account != castAccount) return window.clear()
            val whole = window.close(items, at)
            to.repeatMode = from.repeatMode
            to.shuffleModeEnabled = shuffled
            to.setMediaItems(whole.items, whole.index, from.currentPosition)
        } else {
            castAccount = account
            host.onShuffled()
            val playable = items.filter { speakerPlays(it) }
            if (playable.isEmpty()) return
            val next = items.take(at).count { speakerPlays(it) }.coerceAtMost(playable.size - 1)
            val part = window.open(playable, next)
            to.playWhenReady = from.playWhenReady
            to.repeatMode = from.repeatMode
            to.setMediaItems(part.items, part.index, if (speakerPlays(items[at])) from.currentPosition else 0)
        }
    }

    // --- After the queue ---

    /** Adds similar songs once the last one plays. Whatever was added by hand meanwhile stays in front. */
    suspend fun goOn() {
        val library = graph.store.value?.catalog?.value ?: return
        val last = player.currentMediaItem?.queueEntry()?.takeIf { !it.song.isVideo } ?: return
        val owner = account
        val offline = graph.sync.state.value.noServer
        val suggested = if (offline) emptyList() else try {
            withTimeoutOrNull(15_000) { graph.server?.similar(last.song.id, 40) }.orEmpty()
        } catch (e: ServerError) {
            emptyList()
        }
        val heard = List(player.mediaItemCount) { player.getMediaItemAt(it) }.mapNotNull { it.queueEntry()?.song }
        val copies = graph.downloads.copies.value
        val skipped = graph.settings.choices.value.skipped
        val more = withContext(Dispatchers.Default) {
            Similar.pick(library, heard, suggested, MORE, skipped) { !offline || copies.has(it) }
        }
        // Everything may have changed while the server was thinking.
        if (account != owner || !atTheEnd() || player.currentMediaItem?.queueEntry()?.entry != last.entry) return
        val place = List(player.mediaItemCount) { player.getMediaItemAt(it).queueEntry()?.place ?: 0.0 }.max()
        player.addMediaItems(more.mapIndexed { i, song -> ready(song.toMediaItem(place + i + 1, "Similar songs")) })
    }

    fun atTheEnd() = graph.settings.choices.value.goOn && !casting && player.mediaItemCount > 0 &&
        player.currentMediaItemIndex == player.mediaItemCount - 1 && player.repeatMode == Player.REPEAT_MODE_OFF &&
        !host.stopsHere

    // --- Remembering the queue ---

    fun restore(saved: SavedQueue?) {
        if (saved == null || saved.entries.isEmpty()) return
        phone.repeatMode = saved.repeat
        shuffled = saved.shuffle
        phone.shuffleModeEnabled = saved.shuffle
        phone.setMediaItems(
            saved.entries.also { host.announce(it.size) }.map { ready(it.song.toMediaItem(it.place, it.from, it.added)) },
            saved.index.coerceIn(saved.entries.indices), saved.positionMs,
        )
    }

    /** Another account is on screen: its queue comes back where it stopped, and this one is put away. */
    suspend fun swap(to: String) {
        if (graph.account(account) != null) save()
        account = ""
        SleepTimer.off()
        if (casting) host.stopCasting()
        phone.stop()
        phone.clearMediaItems()
        phone.shuffleModeEnabled = false
        shuffled = false
        host.onShuffled()
        val saved = withContext(saver) { SavedQueue.load(context, to) }
        if (phone.mediaItemCount == 0) restore(saved)
        account = to
    }

    /** Remembers how far a long recording got. */
    fun note(item: MediaItem?, position: Long) {
        val song = item?.queueEntry()?.song ?: return
        if (account.isEmpty()) return
        val places = graph.settings.choices.value.places
        val next = Places.note(places, "$account/${song.id}", position, song.durationMs, PlaybackService.longSong)
        if (next != places) graph.settings.change { it.copy(places = next) }
    }

    /** A long recording that was left in the middle goes on from there. */
    fun resume(reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT || casting || player.currentPosition > 2_000) return
        val song = player.currentMediaItem?.queueEntry()?.song ?: return
        if (song.durationMs < PlaybackService.longSong) return
        graph.settings.choices.value.places["$account/${song.id}"]?.let(player::seekTo)
    }

    fun save() {
        val account = account.ifEmpty { return }
        note(player.currentMediaItem, player.currentPosition)
        val items = List(player.mediaItemCount) { player.getMediaItemAt(it) }
        // A speaker that is still starting has nothing yet, or still has another account's queue.
        if (casting && (items.isEmpty() || account != castAccount)) return
        val whole = if (casting) window.before + items + window.rest else items
        val entries = whole.mapNotNull { it.queueEntry() }
        val queue = if (entries.isEmpty()) null else SavedQueue(
            entries.map { SavedQueue.Entry(it.song, it.place, it.from, it.added) },
            player.currentMediaItemIndex + if (casting) window.before.size else 0, player.currentPosition, shuffled, player.repeatMode,
        )
        saver.executor.execute { runCatching { SavedQueue.save(context, account, queue) } }
    }

    /** Shuffles everything around the playing song, or puts it back in order, without touching what is playing. */
    fun reorder(shuffle: Boolean) {
        val count = player.mediaItemCount
        if (count < 1) return
        val current = player.currentMediaItemIndex
        // On a speaker the queue goes on beyond the part it holds.
        val earlier = if (casting) window.before else emptyList()
        val later = if (casting) window.rest else emptyList()
        val items = earlier + List(count) { player.getMediaItemAt(it) } + later
        if (items.size < 2) return
        val at = earlier.size + current
        val others = items.filterIndexed { i, _ -> i != at }
        val (before, after) = if (shuffle) {
            emptyList<MediaItem>() to mixed(others, after = items[at].queueEntry()?.song)
        } else {
            val places = items.map { it.queueEntry()?.place ?: 0.0 }
            if (places.zipWithNext().all { (a, b) -> a <= b }) return
            val place = places[at]
            others.sortedBy { it.queueEntry()?.place ?: 0.0 }.partition { (it.queueEntry()?.place ?: 0.0) < place }
        }
        var first = before
        var then = after
        if (casting) {
            val part = window.open(before + items[at] + after, before.size)
            first = part.items.take(part.index)
            then = part.items.drop(part.index + 1)
        }
        player.removeMediaItems(current + 1, count)
        player.removeMediaItems(0, current)
        // In front of the playing song, wherever a speaker that is still answering says it is.
        player.addMediaItems(player.currentMediaItemIndex, first)
        player.addMediaItems(then)
    }

    /**
     * A shuffled queue on repeat is mixed again while its last song plays, or every round would be the same.
     * The song before stays where it is, for the previous button.
     */
    fun freshRound() {
        val last = player.mediaItemCount - 1
        if (casting || !shuffled || player.repeatMode != Player.REPEAT_MODE_ALL || last < 3 || player.currentMediaItemIndex != last) return
        val round = List(last - 1) { player.getMediaItemAt(it) }
        player.replaceMediaItems(0, last - 1, mixed(round, after = player.currentMediaItem?.queueEntry()?.song))
    }

    fun mixed(items: List<MediaItem>, after: Song? = null) =
        if (items.any { it.queueEntry() == null }) items.shuffled() else Shuffle.spread(items, { it.queueEntry()!!.song }, after)

    companion object {
        /** What a guest's song says in place of the album or playlist it came from. */
        const val GUESTS = "Guests"
        private const val MORE = 20
    }
}
