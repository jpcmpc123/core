package com.maxrave.media3.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.maxrave.domain.data.player.EqualizerConfig
import com.maxrave.media3.waveform.PlaybackWaveforms
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class AudioPipelineBypassAndOffloadTest {
    @Test
    fun equalizerProcessorIsInactiveInBypassAndActivatesOnMidTrackFlushWithoutFormatMismatch() {
        var config = EqualizerConfig.FLAT
        var normGainDb = 0f
        val processor =
            EqualizerAudioProcessor(
                configSupplier = { config },
                normalizationGainDbSupplier = { normGainDb },
                promoteToFloat = true,
            )
        val pipeline = AudioProcessingPipeline(ImmutableList.of(processor))
        val pcm16 = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)

        // Track starts neutral: pipeline must stay non-operational (zero software copies/float conversion)
        val outFormat = pipeline.configure(pcm16)
        pipeline.flush()
        assertEquals(C.ENCODING_PCM_16BIT, outFormat.encoding)
        assertFalse(processor.isActive())
        assertFalse(pipeline.isOperational())

        // User enables EQ mid-track and adapter triggers audioSink.flush() -> pipeline.flush()
        config =
            EqualizerConfig(
                enabled = true,
                bandsDb = listOf(4f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            )
        pipeline.flush()
        assertTrue(processor.isActive())
        assertTrue(pipeline.isOperational())
        // Output encoding remains PCM_16BIT matching the already-open AudioTrack
        assertEquals(C.ENCODING_PCM_16BIT, pipeline.outputAudioFormat.encoding)
    }

    @Test
    fun equalizerProcessorPromotesToFloatWhenActiveAtConfigureTimeAndStaysActiveAcrossSeek() {
        var config =
            EqualizerConfig(
                enabled = true,
                bandsDb = listOf(3f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            )
        val processor =
            EqualizerAudioProcessor(
                configSupplier = { config },
                normalizationGainDbSupplier = { 0f },
                promoteToFloat = true,
            )
        val pipeline = AudioProcessingPipeline(ImmutableList.of(processor))
        val pcm16 = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)

        val outFormat = pipeline.configure(pcm16)
        pipeline.flush()
        assertEquals(C.ENCODING_PCM_FLOAT, outFormat.encoding)
        assertTrue(processor.isActive())
        assertTrue(pipeline.isOperational())

        // Turning EQ off mid-track and seeking must NOT drop the PCM16->FLOAT widener on a FLOAT AudioTrack
        config = EqualizerConfig.FLAT
        pipeline.flush()
        assertTrue(processor.isActive())
        assertTrue(pipeline.isOperational())
    }

    @Test
    fun playbackWaveformsTracksObserverActivityForOffloadGating() =
        runBlocking {
            val waveforms = PlaybackWaveforms()
            val transitions = mutableListOf<Boolean>()
            waveforms.onObserverActivityChanged = { transitions.add(it) }

            assertFalse(waveforms.hasActiveObservers())
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    waveforms.observe("vid_offload") {}
                }
            assertTrue(waveforms.hasActiveObservers())
            assertEquals(listOf(true), transitions)

            job.cancel()
            job.join()
            assertFalse(waveforms.hasActiveObservers())
            assertEquals(listOf(true, false), transitions)
        }
}
