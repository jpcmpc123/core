package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 [AudioProcessor] that attenuates playback by the sleep timer's fade-out gain.
 *
 * This exists as a *second, independent volume line*. The crossfade ramp owns the player's own
 * `volume` and rewrites it fifty times per transition, so anything else sharing that line either
 * gets overwritten or has to be folded into every single write to it. Down here the two lines
 * simply multiply inside the audio pipeline and neither has to know the other exists — the same
 * split mpv gives us on desktop, where the crossfade rides the software volume while the sleep
 * fade rides the device mixer.
 *
 * Key design:
 * - [gain] is read fresh on every buffer rather than captured, so a fade that starts — or keeps
 *   advancing — in the middle of a crossfade still reaches the output.
 * - One instance per player, because an [AudioProcessor] carries per-stream state (format, output
 *   buffer) and cannot be shared across two of them. They all read the same gain, which is what
 *   makes a single write cover every player at once.
 * - At full gain the samples are passed through untouched, which is every moment except the last
 *   few seconds of a sleep timer.
 * - Supports PCM 16-bit, matching [CrossfadeFilterAudioProcessor] and what the YouTube sources
 *   decode to.
 */
@UnstableApi
class SleepFadeAudioProcessor(
    private val gain: () -> Float,
) : BaseAudioProcessor() {
    private var encoding = C.ENCODING_INVALID

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        encoding = inputAudioFormat.encoding
        return inputAudioFormat
    }

    override fun isActive(): Boolean =
        super.isActive() && com.maxrave.domain.data.player.AudioPipelinePolicy.isSleepFadeRequired(gain())

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val output = replaceOutputBuffer(remaining)
        val currentGain = gain().coerceIn(0f, 1f)

        if (currentGain >= 1f) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        inputBuffer.order(ByteOrder.nativeOrder())
        output.order(ByteOrder.nativeOrder())
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> {
                while (inputBuffer.remaining() >= 4) {
                    output.putFloat(inputBuffer.float * currentGain)
                }
            }
            C.ENCODING_PCM_16BIT -> {
                while (inputBuffer.remaining() >= 2) {
                    val scaled = (inputBuffer.short * currentGain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    output.putShort(scaled.toShort())
                }
            }
            else -> output.put(inputBuffer)
        }
        while (inputBuffer.hasRemaining()) {
            output.put(inputBuffer.get())
        }

        output.flip()
    }

    override fun onReset() {
        super.onReset()
        encoding = C.ENCODING_INVALID
    }
}

