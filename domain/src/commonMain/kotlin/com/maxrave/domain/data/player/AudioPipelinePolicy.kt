package com.maxrave.domain.data.player

import kotlin.math.abs

/**
 * Immutable snapshot of the active audio pipeline controls for a single player instance, used to
 * decide (1) whether software [AudioProcessor]s can be genuinely bypassed (`isActive() == false`)
 * and (2) whether Android Media3 Audio Offload is safe to enable.
 */
data class AudioPipelineState(
    val equalizerConfig: EqualizerConfig = EqualizerConfig.FLAT,
    val replayGainDb: Float = 0f,
    val audioEffects: AudioEffects = AudioEffects.NONE,
    val eightDActive: Boolean = false,
    val sleepFadeFactor: Float = 1f,
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val skipSilenceEnabled: Boolean = false,
    val crossfadeFilterActive: Boolean = false,
    val crossfadeArmed: Boolean = false,
    val waveformObserved: Boolean = false,
    val isVideoTrack: Boolean = false,
    val isLiveTrack: Boolean = false,
    val isCastActive: Boolean = false,
    val isPrecachePlayer: Boolean = false,
)

/**
 * Pure, platform-independent policy governing software DSP bypass and conditional Audio Offload.
 *
 * Kept free of Android/Media3 types so all guards are unit-tested directly on the JVM.
 */
object AudioPipelinePolicy {
    private const val GAIN_EPSILON_DB = 1e-4f
    private const val SLEEP_FADE_UNITY_THRESHOLD = 0.999f
    private const val SPEED_PITCH_EPSILON = 1e-4f

    /** Matches `VolumeNormalization.kt` cut-only `-14 LUFS` ReplayGain (`[-5.0, 0.0]` dB). */
    fun computeCutOnlyReplayGainDb(loudnessDb: Float?): Float {
        if (loudnessDb == null || !loudnessDb.isFinite() || loudnessDb !in -20f..20f || loudnessDb <= 0f) {
            return 0f
        }
        return (-loudnessDb).coerceIn(-5.0f, 0f)
    }

    fun isReplayGainActive(replayGainDb: Float): Boolean =
        replayGainDb.isFinite() && abs(replayGainDb) > GAIN_EPSILON_DB

    fun isEqualizerOrReplayGainRequired(
        config: EqualizerConfig,
        replayGainDb: Float,
    ): Boolean = !config.isBypass || isReplayGainActive(replayGainDb)

    fun isEchoRequired(effects: AudioEffects): Boolean = effects.delay != null

    fun isReverbRequired(effects: AudioEffects): Boolean = effects.reverb != null

    fun isSleepFadeRequired(sleepFadeFactor: Float): Boolean =
        sleepFadeFactor.isFinite() && sleepFadeFactor < SLEEP_FADE_UNITY_THRESHOLD

    fun isSpeedOrPitchChanged(
        speed: Float,
        pitch: Float,
    ): Boolean =
        !speed.isFinite() ||
            !pitch.isFinite() ||
            abs(speed - 1f) > SPEED_PITCH_EPSILON ||
            abs(pitch - 1f) > SPEED_PITCH_EPSILON

    fun isAnySoftwareDspRequired(state: AudioPipelineState): Boolean =
        isEqualizerOrReplayGainRequired(state.equalizerConfig, state.replayGainDb) ||
            isEchoRequired(state.audioEffects) ||
            isReverbRequired(state.audioEffects) ||
            state.eightDActive ||
            isSleepFadeRequired(state.sleepFadeFactor) ||
            isSpeedOrPitchChanged(state.speed, state.pitch) ||
            state.skipSilenceEnabled ||
            state.crossfadeFilterActive

    /**
     * Audio Offload is only enabled when every software DSP stage is inactive AND no feature that
     * needs decoded PCM or dual-player overlap (crossfade, SoundCloud waveform, video, live, cast,
     * precache) is active. Hardware/codec fallback is handled automatically by Media3.
     */
    fun isAudioOffloadEligible(state: AudioPipelineState): Boolean =
        !isAnySoftwareDspRequired(state) &&
            !state.crossfadeArmed &&
            !state.waveformObserved &&
            !state.isVideoTrack &&
            !state.isLiveTrack &&
            !state.isCastActive &&
            !state.isPrecachePlayer

    fun describePipelineMode(
        offloadEnabled: Boolean,
        softwareDspBypassed: Boolean,
    ): String =
        when {
            offloadEnabled -> "offload"
            softwareDspBypassed -> "dsp-bypass"
            else -> "software float32"
        }

    fun describePipelineMode(state: AudioPipelineState): String =
        describePipelineMode(
            offloadEnabled = isAudioOffloadEligible(state),
            softwareDspBypassed = !isAnySoftwareDspRequired(state),
        )
}
