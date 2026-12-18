package com.fitness.zwiftbike.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CadenceEstimatorTest {

    @Test
    fun stationaryGyroSamplesReturnZeroRpm() {
        val estimator = CadenceEstimator()
        var ts = 1_000_000_000L
        repeat(20) {
            val rpm = estimator.onGyroSample(0.05f, -0.04f, 0.02f, ts)
            assertEquals(0f, rpm, 0.01f)
            ts += 50_000_000L // 50ms
        }
    }

    @Test
    fun activePedalingGyroProducesExpectedCadenceAndTimesOutWhenStopped() {
        val estimator = CadenceEstimator()
        val targetRpm = 85f
        // omega = (2 * PI * targetRpm * 0.85) / 60
        val expectedOmega = ((2.0 * PI * targetRpm * 0.85) / 60.0).toFloat()

        var ts = 1_000_000_000L
        var lastRpm = 0f
        repeat(40) {
            lastRpm = estimator.onGyroSample(0f, 0f, expectedOmega, ts)
            ts += 50_000_000L // 20 Hz
        }

        assertTrue("Expected cadence near 85 RPM, got $lastRpm", lastRpm in 80f..90f)

        // Advance time by 3.0 seconds without pedaling -> should drop to 0 RPM
        val afterStopRpm = estimator.getCurrentRpm(ts + 3_000_000_000L)
        assertEquals(0f, afterStopRpm, 0.01f)
    }

    @Test
    fun getCurrentRpmPreservesRpmDuringActivePedaling() {
        val estimator = CadenceEstimator()
        val expectedOmega = ((2.0 * PI * 90.0 * 0.85) / 60.0).toFloat()
        var ts = 10_000_000_000L
        repeat(30) {
            estimator.onGyroSample(0f, 0f, expectedOmega, ts)
            ts += 50_000_000L
        }
        val currentRpm = estimator.getCurrentRpm(ts + 80_000_000L) // 80ms later
        assertTrue("Expected RPM > 80, got $currentRpm", currentRpm > 80f)
    }

    @Test
    fun casualWristTiltsBelowDeadbandAreSuppressedToZeroRpm() {
        val estimator = CadenceEstimator()
        var ts = 10_000_000_000L
        // Tilting wrist at 0.5 rad/s (below 0.75 rad/s deadband)
        repeat(15) {
            val rpm = estimator.onGyroSample(0.5f, 0.1f, 0.05f, ts)
            assertEquals("Expected casual wrist movement to yield 0 RPM, got $rpm", 0f, rpm, 0.01f)
            ts += 50_000_000L
        }
    }

    @Test
    fun stiffAnkleSinusoidalOscillationRecoversAccurateCadence() {
        val estimator = CadenceEstimator()
        val targetRpm = 80f
        val freqHz = targetRpm / 60.0
        var ts = 1_000_000_000L
        var lastRpm = 0f
        // Simulate stiff ankle tilting back-and-forth with peak amplitude 2.2 rad/s (mean omega ~1.4 rad/s, which alone would under-read as ~15 RPM)
        repeat(60) { step ->
            val tSec = step * 0.05
            val wz = (2.2 * kotlin.math.sin(2.0 * PI * freqHz * tSec)).toFloat()
            lastRpm = estimator.onGyroSample(0f, 0f, wz, ts)
            ts += 50_000_000L
        }
        assertTrue("Expected cycle-fused RPM >= 60 for 80 RPM stiff-ankle pedaling, got $lastRpm", lastRpm in 60f..85f)
    }

    @Test
    fun ignoresNonFiniteAndOutOfOrderSamples() {
        val estimator = CadenceEstimator()
        val omega = ((2.0 * PI * 85.0 * 0.85) / 60.0).toFloat()
        var ts = 2_000_000_000L
        repeat(25) {
            estimator.onGyroSample(0f, omega, 0f, ts)
            ts += 50_000_000L
        }
        val validRpm = estimator.getCurrentRpm(ts)
        assertTrue(validRpm > 70f)

        // NaN sample must not poison state
        val afterNaN = estimator.onGyroSample(Float.NaN, 0f, 0f, ts + 50_000_000L)
        assertEquals(validRpm, afterNaN, 0.01f)

        // Out-of-order past timestamp must not wipe accumulated cadence
        val afterOutOfOrder = estimator.onGyroSample(0f, omega, 0f, ts - 200_000_000L)
        assertEquals(validRpm, afterOutOfOrder, 0.01f)
    }
}
