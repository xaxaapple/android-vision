package dev.kurucan.vision

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** A short soft tick for buttons and keys. */
class ClickSound {
    private val track: AudioTrack? = runCatching {
        val rate = 48000
        val data = ShortArray(rate / 50) { i -> (sin(2 * PI * 1900 * i / rate) * exp(-i / (rate * 0.0035)) * 5000).toInt().toShort() }
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(data.size * 2)
            .build().also { it.write(data, 0, data.size) }
    }.getOrNull()

    fun play() {
        runCatching {
            track?.stop()
            track?.playbackHeadPosition = 0
            track?.play()
        }
    }
}
