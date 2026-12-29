package com.maxrave.domain.data.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioPipelinePolicyTest {
    @Test
    fun cutOnlyReplayGainMatchesVolumeNormalization() {
        assertEquals(0f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(null))
        assertEquals(0f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(Float.NaN))
        assertEquals(0f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(-4.5f))
        assertEquals(0f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(0f))
        assertEquals(-2.5f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(2.5f))
        assertEquals(-5.0f, AudioPipelinePolicy.computeCutOnlyReplayGainDb(8.0f))
    }

    @Test
    fun softwareDspBypassRequiresAllStagesNeutral() {
        val neutral = AudioPipelineState()
        assertFalse(AudioPipelinePolicy.isAnySoftwareDspRequired(neutral))
        assertTrue(AudioPipelinePolicy.isAudioOffloadEligible(neutral))

        val eqActive =
            EqualizerConfig(
                enabled = true,
                bandsDb = listOf(3f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            )
        assertTrue(AudioPipelinePolicy.isAnySoftwareDspRequired(neutral.copy(equalizerConfig = eqActive)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(neutral.copy(equalizerConfig = eqActive)))

        assertTrue(AudioPipelinePolicy.isAnySoftwareDspRequired(neutral.copy(replayGainDb = -1.5f)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(neutral.copy(replayGainDb = -1.5f)))
    }

    @Test
    fun audioOffloadEligibleOnlyWhenEverySafetyGuardPasses() {
        val clean = AudioPipelineState()
        assertTrue(AudioPipelinePolicy.isAudioOffloadEligible(clean))

        assertFalse(
            AudioPipelinePolicy.isAudioOffloadEligible(
                clean.copy(audioEffects = AudioEffects(delay = DelayEffect(timeMs = 250, feedback = 0.3f, mix = 0.25f), reverb = null)),
            ),
        )
        assertFalse(
            AudioPipelinePolicy.isAudioOffloadEligible(
                clean.copy(audioEffects = AudioEffects(delay = null, reverb = ReverbEffect(preset = ReverbPreset.entries.first(), mix = 0.25f))),
            ),
        )
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(eightDActive = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(sleepFadeFactor = 0.8f)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(speed = 1.25f)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(pitch = 0.95f)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(skipSilenceEnabled = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(crossfadeFilterActive = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(crossfadeArmed = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(waveformObserved = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(isVideoTrack = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(isLiveTrack = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(isCastActive = true)))
        assertFalse(AudioPipelinePolicy.isAudioOffloadEligible(clean.copy(isPrecachePlayer = true)))
    }

    @Test
    fun describePipelineModeReflectsOffloadBypassAndSoftwareFloat32() {
        val clean = AudioPipelineState()
        kotlin.test.assertEquals("offload", AudioPipelinePolicy.describePipelineMode(clean))
        kotlin.test.assertEquals("dsp-bypass", AudioPipelinePolicy.describePipelineMode(clean.copy(crossfadeArmed = true)))
        kotlin.test.assertEquals("software float32", AudioPipelinePolicy.describePipelineMode(clean.copy(replayGainDb = -2.5f)))
        kotlin.test.assertEquals("offload", AudioPipelinePolicy.describePipelineMode(offloadEnabled = true, softwareDspBypassed = true))
        kotlin.test.assertEquals("dsp-bypass", AudioPipelinePolicy.describePipelineMode(offloadEnabled = false, softwareDspBypassed = true))
        kotlin.test.assertEquals("software float32", AudioPipelinePolicy.describePipelineMode(offloadEnabled = false, softwareDspBypassed = false))
    }
}
