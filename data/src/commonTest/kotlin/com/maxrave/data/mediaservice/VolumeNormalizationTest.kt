package com.maxrave.data.mediaservice

import kotlin.test.Test
import kotlin.test.assertEquals

class VolumeNormalizationTest {
    @Test
    fun cutOnlyNormalizationAtMinus14Lufs() {
        assertEquals(-5.0f, computeVolumeNormalization(6.0f).gainDb, 0.001f)
        assertEquals(-5.0f, computeVolumeNormalization(12.0f).gainDb, 0.001f)
        assertEquals(-2.5f, computeVolumeNormalization(2.5f).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(0.0f).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(-1.5f).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(-6.0f).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(null).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(Float.NaN).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(Float.POSITIVE_INFINITY).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(25.0f).gainDb, 0.001f)
        assertEquals(0.0f, computeVolumeNormalization(-25.0f).gainDb, 0.001f)
    }
}
