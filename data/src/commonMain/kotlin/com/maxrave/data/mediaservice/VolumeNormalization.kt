package com.maxrave.data.mediaservice

internal data class VolumeNormalizationResult(
    val gainDb: Float,
)

/**
 * YouTube's `-14 LUFS` baseline target with cut-only ReplayGain.
 * Leaves tracks at or below `-14 LUFS` at exact unity (`0 dB`) without blind positive boost
 * (since `loudnessDb` carries no true-peak headroom metadata), and gently attenuates hotter
 * commercial masters down to `-5 dB` inside our 64-bit float DSP chain.
 */
internal const val NORMALIZATION_REFERENCE_OFFSET_DB = 0.0f
internal const val NORMALIZATION_MIN_GAIN_DB = -5.0f
internal const val NORMALIZATION_MAX_BOOST_DB = 0.0f

/**
 * Computes pure linear ReplayGain adjustment in dB from YouTube's `loudnessDb` metadata.
 *
 * Unlike Android's `LoudnessEnhancer` (which injects `AdaptiveDynamicRangeCompression` inside
 * AOSP's audio HAL and crushes micro-dynamics), applying this gain linearly in 64-bit float inside
 * `EqualizerKernel` yields 0% compression and bit-transparent dynamics below `-1.0 dBFS`.
 */
internal fun computeVolumeNormalization(loudnessDb: Float?): VolumeNormalizationResult {
    if (loudnessDb == null || !loudnessDb.isFinite() || loudnessDb !in -20f..20f || loudnessDb == 0f) {
        return VolumeNormalizationResult(gainDb = 0f)
    }
    val gainDb =
        when {
            loudnessDb > NORMALIZATION_REFERENCE_OFFSET_DB -> {
                (NORMALIZATION_REFERENCE_OFFSET_DB - loudnessDb).coerceIn(NORMALIZATION_MIN_GAIN_DB, 0f)
            }
            loudnessDb < 0f -> {
                (-loudnessDb).coerceIn(0f, NORMALIZATION_MAX_BOOST_DB)
            }
            else -> 0f
        }
    return VolumeNormalizationResult(gainDb = gainDb)
}

