package com.maxrave.domain.data.player

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EqualizerConfigTest {
    @Test
    fun computePeakResponseDbCapturesAdjacentBandOverlap() {
        val bassBoost =
            EqualizerConfig(
                enabled = true,
                bandsDb = listOf(6f, 5.5f, 4.5f, 2.5f, 0.5f, 0f, 0f, 0f, 0f, 0f),
                enhancements = EqualizerEnhancements(subsonicFilterEnabled = false),
            )
        val peakDb = computePeakResponseDb(bassBoost, 48_000.0)
        assertTrue(
            peakDb > 7.0f,
            "Overlapping bass bands should produce > 7 dB summed peak (was $peakDb)",
        )

        // Balanced mode cuts 85% of peak above +0.3 dB (capped at -12 dB), leaving ~1 dB for the true-peak limiter.
        val balancedPre = bassBoost.copy(enhancements = bassBoost.enhancements.copy(preampMode = PreampMode.AUTO_BALANCED)).effectivePreampDb()
        assertTrue(balancedPre in -7.5f..-5.0f, "AUTO_BALANCED preamp should sit cleanly between -7.5 and -5.0 dB (was $balancedPre)")

        // Strict mode cuts full peak + 0.5 dB margin.
        val strictPre = bassBoost.copy(enhancements = bassBoost.enhancements.copy(preampMode = PreampMode.AUTO_STRICT)).effectivePreampDb()
        assertTrue(strictPre <= -(peakDb + 0.4f), "AUTO_STRICT preamp should cover full summed peak (was $strictPre, peak=$peakDb)")
    }

    @Test
    fun defaultPreampModeIsAutoStrict() {
        val defaultEnh = EqualizerEnhancements()
        assertEquals(PreampMode.AUTO_STRICT, defaultEnh.preampMode)

        val config =
            EqualizerConfig(
                enabled = true,
                bandsDb = listOf(6f, 5.5f, 4.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            )
        val peakDb = computePeakResponseDb(config, 48_000.0)
        assertTrue(
            config.effectivePreampDb(48_000.0) <= -(peakDb + 0.4f),
            "Default EqualizerConfig should apply full AUTO_STRICT headroom",
        )
    }

    @Test
    fun subsonicFilterTriggersOnAutoEqBassBoost() {
        val bassAutoEq =
            EqualizerConfig(
                enabled = true,
                autoEqLayer =
                    AutoEqLayer(
                        enabled = true,
                        label = "OpenBack",
                        path = "test/openback",
                        bands =
                            listOf(
                                ParametricBand(BiquadFilterKind.LOW_SHELF, 105f, 4.5f, 0.71f),
                                ParametricBand(BiquadFilterKind.PEAKING, 3_000f, -2.0f, 1.5f),
                            ),
                    ),
            )
        assertTrue(bassAutoEq.shouldEnableSubsonicFilter())
        assertTrue(bassAutoEq.tonalBiquadStages().any { it.kind == BiquadFilterKind.HIGH_PASS })

        val midOnlyAutoEq =
            bassAutoEq.copy(
                autoEqLayer =
                    bassAutoEq.autoEqLayer?.copy(
                        bands = listOf(ParametricBand(BiquadFilterKind.PEAKING, 4_000f, 3.0f, 1.41f)),
                    ),
            )
        assertFalse(midOnlyAutoEq.shouldEnableSubsonicFilter())

        val disabledAutoEq = bassAutoEq.copy(autoEqLayer = bassAutoEq.autoEqLayer?.copy(enabled = false))
        assertFalse(disabledAutoEq.shouldEnableSubsonicFilter())
    }

    @Test
    fun savedEqualizerProfileDetectsMatchesAndModifications() {
        val enh = EqualizerEnhancements(bassBoostDb = 3.5f, trebleBoostDb = 2f, stereoWidth = 1.2f, spatialStage = 0.3f)
        val profile =
            SavedEqualizerProfile(
                id = "p1",
                name = "Galaxy Buds Core",
                bandsDb = listOf(2f, 2f, 0f, 0f, 0f, 0.5f, 1.5f, 2f, 1.5f, 2f),
                preampMode = enh.preampMode,
                bassBoostDb = enh.bassBoostDb,
                trebleBoostDb = enh.trebleBoostDb,
                stereoWidth = enh.stereoWidth,
                bassMonoEnabled = enh.bassMonoEnabled,
                spatialStage = enh.spatialStage,
                loudnessAmount = enh.loudnessAmount,
                subsonicFilterEnabled = enh.subsonicFilterEnabled,
                limiterEnabled = enh.limiterEnabled,
            )

        assertTrue(profile.matches(profile.bandsDb, 0f, enh, null))
        assertFalse(profile.matches(listOf(4f, 2f, 0f, 0f, 0f, 0.5f, 1.5f, 2f, 1.5f, 2f), 0f, enh, null))
        assertFalse(profile.matches(profile.bandsDb, 0f, enh.copy(bassBoostDb = 5f), null))
        assertFalse(profile.matches(profile.bandsDb, 0f, enh.copy(spatialStage = 0f), null))
    }

    @Test
    fun audioOutputKeyForProducesDeviceSpecificAndFallbackKeys() {
        val buds = AudioOutput(id = "bt1", name = "Galaxy Buds Core", kind = AudioOutputKind.BLUETOOTH, isActive = true)
        assertEquals("BLUETOOTH:Galaxy Buds Core", audioOutputKeyFor(buds))
        assertEquals("BLUETOOTH", audioOutputFallbackKeyFor(buds))

        val speaker = AudioOutput(id = "spk", name = "Phone Speaker", kind = AudioOutputKind.DEVICE_SPEAKER, isActive = true)
        assertEquals("DEVICE_SPEAKER", audioOutputKeyFor(speaker))
    }

    @Test
    fun stereoWidthAndSpatialStageReserveHeadroomEvenWhenTrebleIsCut() {
        val wideNegativeTreble =
            EqualizerConfig(
                enabled = true,
                bandsDb = emptyList(),
                enhancements =
                    EqualizerEnhancements(
                        preampMode = PreampMode.AUTO_BALANCED,
                        trebleBoostDb = -2f,
                        stereoWidth = 1.35f,
                        spatialStage = 0.35f,
                        subsonicFilterEnabled = false,
                    ),
            )
        val peak = computePeakResponseDb(wideNegativeTreble, 48_000.0)
        assertTrue(peak > 1.2f, "Expected positive combined peak from stereoWidth + spatialStage (got $peak)")
        val pre = wideNegativeTreble.effectivePreampDb(48_000.0)
        assertTrue(pre < -0.3f, "Expected AUTO_BALANCED to allocate negative preamp for stereo/spatial headroom (got $pre)")
    }

    @Test
    fun highShelfCoefficientsRemainFiniteWithoutResonantNanForAllValidQ() {
        for (q in listOf(0.3f, 0.7071f, 1.0f, 1.41f, 2.0f)) {
            val coeffs =
                computeNormalizedBiquad(
                    ParametricBand(BiquadFilterKind.HIGH_SHELF, 16_000f, 9f, q),
                    48_000.0,
                )
            assertTrue(coeffs != null && coeffs.all { it.isFinite() }, "Expected valid finite HIGH_SHELF coeffs for q=$q")
        }
    }

    @Test
    fun legacySavedProfileJsonInfersAutoEqBehaviorAndBassMonoMode() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val legacyWithAutoEq =
            """
            {
              "id": "legacy1",
              "name": "Legacy Phones",
              "bandsDb": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
              "bassMonoEnabled": true,
              "autoEqLayer": {
                "enabled": true,
                "label": "HD 600",
                "path": "autoeq/hd600"
              }
            }
            """.trimIndent()
        val parsedWithAuto = json.decodeFromString(SavedEqualizerProfile.serializer(), legacyWithAutoEq)
        assertEquals(SavedAutoEqBehavior.APPLY_SAVED, parsedWithAuto.resolvedAutoEqBehavior)
        assertEquals(BassMonoMode.AUTO_ON_WIDEN, parsedWithAuto.resolvedBassMonoMode)
        assertTrue(parsedWithAuto.toEnhancements().isNeutral)

        val legacyWithoutAutoEq =
            """
            {
              "id": "legacy2",
              "name": "Legacy Flat",
              "bandsDb": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
              "bassMonoEnabled": false
            }
            """.trimIndent()
        val parsedWithoutAuto = json.decodeFromString(SavedEqualizerProfile.serializer(), legacyWithoutAutoEq)
        assertEquals(SavedAutoEqBehavior.KEEP_CURRENT, parsedWithoutAuto.resolvedAutoEqBehavior)
        assertEquals(BassMonoMode.OFF, parsedWithoutAuto.resolvedBassMonoMode)
    }

    @Test
    fun explicitSavedAutoEqBehaviorClearAndKeepMatchesSemantics() {
        val enh = EqualizerEnhancements()
        val layerA = AutoEqLayer(enabled = true, label = "Phones A", path = "autoeq/a")
        val layerB = AutoEqLayer(enabled = true, label = "Phones B", path = "autoeq/b")

        val keepProfile =
            SavedEqualizerProfile(
                id = "keep",
                name = "Keep Active",
                bandsDb = List(10) { 0f },
                preampMode = enh.preampMode,
                autoEqBehavior = SavedAutoEqBehavior.KEEP_CURRENT,
            )
        assertTrue(keepProfile.matches(keepProfile.bandsDb, 0f, enh, null))
        assertTrue(keepProfile.matches(keepProfile.bandsDb, 0f, enh, layerA))

        val clearProfile =
            SavedEqualizerProfile(
                id = "clear",
                name = "No AutoEq",
                bandsDb = List(10) { 0f },
                preampMode = enh.preampMode,
                autoEqBehavior = SavedAutoEqBehavior.CLEAR,
            )
        assertTrue(clearProfile.matches(clearProfile.bandsDb, 0f, enh, null))
        assertTrue(clearProfile.matches(clearProfile.bandsDb, 0f, enh, layerA.copy(enabled = false)))
        assertFalse(clearProfile.matches(clearProfile.bandsDb, 0f, enh, layerA))

        val applyProfile =
            SavedEqualizerProfile(
                id = "apply",
                name = "With AutoEq",
                bandsDb = List(10) { 0f },
                preampMode = enh.preampMode,
                autoEqLayer = layerA,
                autoEqBehavior = SavedAutoEqBehavior.APPLY_SAVED,
            )
        assertTrue(applyProfile.matches(applyProfile.bandsDb, 0f, enh, layerA))
        assertFalse(applyProfile.matches(applyProfile.bandsDb, 0f, enh, null))
        assertFalse(applyProfile.matches(applyProfile.bandsDb, 0f, enh, layerB))
    }

    @Test
    fun bassMonoAlwaysExitsNeutralEvenAtUnityStereoWidth() {
        val alwaysEnh = EqualizerEnhancements(stereoWidth = 1.0f, bassMonoMode = BassMonoMode.ALWAYS)
        assertFalse(alwaysEnh.isNeutral)
        assertFalse(EqualizerConfig(enabled = true, enhancements = alwaysEnh).isBypass)

        val offEnh = alwaysEnh.withBassMonoMode(BassMonoMode.OFF)
        assertFalse(offEnh.bassMonoEnabled)
        assertEquals(BassMonoMode.OFF, offEnh.resolvedBassMonoMode)
        assertTrue(offEnh.isNeutral)
    }
}
