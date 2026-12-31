package crate.app.play

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface Sleep {
    data class At(val time: Long) : Sleep
    data object EndOfSong : Sleep
    data object EndOfAlbum : Sleep
}

/** Set by the interface, obeyed by [PlaybackService]. */
object SleepTimer {
    private val _sleep = MutableStateFlow<Sleep?>(null)
    val sleep: StateFlow<Sleep?> = _sleep.asStateFlow()

    fun inMinutes(minutes: Int) {
        _sleep.value = Sleep.At(System.currentTimeMillis() + minutes * 60_000L)
    }

    fun addMinutes(to: Sleep.At, minutes: Int) {
        _sleep.value = Sleep.At(to.time + minutes * 60_000L)
    }

    fun atEndOfSong() {
        _sleep.value = Sleep.EndOfSong
    }

    fun atEndOfAlbum() {
        _sleep.value = Sleep.EndOfAlbum
    }

    fun off() {
        _sleep.value = null
    }
}
