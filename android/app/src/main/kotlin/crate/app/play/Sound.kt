package crate.app.play

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import crate.core.Mono
import crate.core.Equaliser
import crate.core.Tone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

/** Where the sound comes out. Each has its own [Tone], found by [key]. */
data class Output(val key: String, val name: String)

/** Watches what is plugged in or connected. */
class Outputs(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val _now = MutableStateFlow(find())
    val now: StateFlow<Output> = _now.asStateFlow()

    init {
        audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { _now.value = find() }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { _now.value = find() }
        }, Handler(Looper.getMainLooper()))
    }

    // Android plays music on the first of these that is there.
    private fun find(): Output {
        val there = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        there.firstOrNull { it.type in WIRELESS }?.let { return Output("bluetooth ${it.productName}", "${it.productName}") }
        there.firstOrNull { it.type in USB }?.let { return Output("usb ${it.productName}", "${it.productName}") }
        if (there.any { it.type in WIRED }) return Output("wired", "wired headphones")
        return Output("speaker", "the phone’s speaker")
    }

    private companion object {
        // 26 and 27 are the newer Bluetooth headsets and speakers, 22 is a USB headset.
        val WIRELESS = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 26, 27, 30)
        val USB = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, 22)
        val WIRED = setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET)
    }
}

/** Puts the player's sound through an [Equaliser]. A flat one passes every byte on as it is. */
class Shaper : BaseAudioProcessor() {
    private var equaliser: Equaliser? = null

    @Volatile
    private var bands = Tone.FLAT

    fun set(bands: List<Float>) {
        this.bands = bands
        equaliser?.set(bands)
    }

    @Volatile
    var mono = false

    override fun onConfigure(format: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (format.encoding == C.ENCODING_PCM_16BIT) format else throw AudioProcessor.UnhandledAudioFormatException(format)

    override fun onFlush() {
        val format = inputAudioFormat
        if (format == made) equaliser?.clear() else {
            made = format
            equaliser = Equaliser(format.sampleRate, format.channelCount)
        }
        equaliser?.set(bands)
    }

    private var made: AudioProcessor.AudioFormat? = null

    override fun queueInput(input: ByteBuffer) {
        if (!input.hasRemaining()) return
        val output = replaceOutputBuffer(input.remaining())
        equaliser?.process(input, output) ?: output.put(input)
        output.flip()
        if (mono) Mono.fold(output, output.position(), output.limit(), inputAudioFormat.channelCount)
    }

    override fun onReset() {
        equaliser = null
        made = null
    }
}
