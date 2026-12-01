package com.maxrave.data.mediaservice

/**
 * Media3/ExoPlayer error codes eligible for a single automatic re-prepare attempt at the
 * interrupted position so the platform audio pipeline (AudioTrack or MediaCodec decoder) can
 * be recreated:
 * - `5000..5999`: AudioTrack init/write/underrun failures
 * - `4001`: `ERROR_CODE_DECODER_INIT_FAILED`
 * - `4003`: `ERROR_CODE_DECODING_FAILED`
 * - `4006`: `ERROR_CODE_DECODING_RESOURCES_RECLAIMED` (OS reclaimed codec under background memory trim)
 */
internal fun isSingleShotHardwareRecoveryError(errorCode: Int): Boolean =
    errorCode in 5000..5999 ||
        errorCode == 4001 ||
        errorCode == 4003 ||
        errorCode == 4006
