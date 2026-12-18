package com.fitness.zwiftbike

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

data class PhysicsStepResult(
    val watts: Float,
    val wattsPerKg: Float,
    val effectiveRpm: Float,
    val speedKmh: Float,
    val distanceMeters: Float,
    val elevationMeters: Float,
    val slopeGradePercent: Float,
    val caloriesKcal: Float
)

data class PhysicsConstants(
    val cdaAero: Float = 0.32f,
    val crrRolling: Float = 0.004f,
    val airDensityRho: Float = 1.225f,
    val draftingAeroFactor: Float = 0.75f,
    val trainerDifficultyFactor: Float = 0.40f
)

/**
 * Deterministic road cycling physics engine converting either Ankle RPM or Wrist Heart Rate
 * into estimated Power (Watts), Road Speed (km/h), Elevation Gain (m), and Course Slope (%).
 */
class CyclingPhysics(
    var riderWeightKg: Float = 70f,
    var bikeWeightKg: Float = 9f,
    var restingHr: Float = 60f,
    var maxHr: Float = 190f,
    var ftpWatts: Float = 220f,
    var constants: PhysicsConstants = PhysicsConstants()
) {
    var currentSpeedKmh: Float = 0f
        private set
    var totalDistanceMeters: Float = 0f
        private set
    var totalElevationMeters: Float = 0f
        private set
    var totalCaloriesKcal: Float = 0f
        private set

    fun updateProfile(
        riderWeightKg: Float,
        bikeWeightKg: Float,
        ftpWatts: Float,
        restingHr: Float,
        maxHr: Float
    ) {
        val safeWeight = if (riderWeightKg.isFinite()) riderWeightKg.coerceIn(35f, 180f) else this.riderWeightKg
        val safeBike = if (bikeWeightKg.isFinite()) bikeWeightKg.coerceIn(5f, 25f) else this.bikeWeightKg
        val safeFtp = if (ftpWatts.isFinite()) ftpWatts.coerceIn(60f, 550f) else this.ftpWatts
        val safeRestHr = if (restingHr.isFinite()) restingHr.coerceIn(35f, 100f) else this.restingHr
        val safeMaxHr = if (maxHr.isFinite()) maxHr.coerceIn(130f, 230f) else this.maxHr
        this.riderWeightKg = safeWeight
        this.bikeWeightKg = safeBike
        this.ftpWatts = safeFtp
        this.restingHr = safeRestHr
        this.maxHr = safeMaxHr.coerceAtLeast(this.restingHr + 30f)
    }

    companion object {
        fun computePowerZone(watts: Int, ftpWatts: Float): Int {
            if (watts <= 0) return 1
            val safeFtp = if (ftpWatts.isFinite()) ftpWatts.coerceAtLeast(60f) else 220f
            val pct = watts / safeFtp
            return when {
                pct < 0.55f -> 1
                pct <= 0.75f -> 2
                pct <= 0.90f -> 3
                pct <= 1.05f -> 4
                else -> 5
            }
        }

        fun computeHrZone(bpm: Int, maxHr: Float): Int {
            if (bpm <= 0) return 1
            val safeMax = if (maxHr.isFinite()) maxHr.coerceAtLeast(120f) else 190f
            val pct = bpm / safeMax
            return when {
                pct < 0.60f -> 1
                pct <= 0.70f -> 2
                pct <= 0.80f -> 3
                pct <= 0.90f -> 4
                else -> 5
            }
        }

        fun zoneShortName(zone: Int): String = when (zone) {
            1 -> "Z1 REC"
            2 -> "Z2 END"
            3 -> "Z3 TMP"
            4 -> "Z4 THR"
            else -> "Z5 MAX"
        }

        /** Tanaka formula: 208 - (0.7 * age) */
        fun estimateMaxHrFromAge(age: Int): Int {
            val safeAge = age.coerceIn(12, 95)
            return (208.0 - 0.7 * safeAge).toInt().coerceIn(135, 215)
        }

        /** Estimates FTP (Watts) from rider weight and fitness level ("BEGINNER", "INTERMEDIATE", "ADVANCED"). */
        fun estimateFtpFromWeightAndLevel(weightKg: Float, level: String): Int {
            val wPerKg = when (level.uppercase()) {
                "BEGINNER" -> 2.0f
                "ADVANCED" -> 3.6f
                else -> 2.8f // INTERMEDIATE
            }
            return (weightKg.coerceIn(35f, 180f) * wPerKg).toInt().coerceIn(80, 500)
        }
    }

    private fun computeHrPowerAndRpm(bpm: Int): Pair<Float, Float> {
        val safeRestHr = if (restingHr.isFinite()) restingHr.coerceIn(35f, 100f) else 60f
        val safeMaxHr = (if (maxHr.isFinite()) maxHr.coerceIn(130f, 230f) else 190f).coerceAtLeast(safeRestHr + 30f)
        val safeFtp = if (ftpWatts.isFinite()) ftpWatts.coerceIn(60f, 550f) else 220f
        if (bpm < safeRestHr + 8f) return 0f to 0f
        val hrr = ((bpm - safeRestHr) / (safeMaxHr - safeRestHr)).coerceIn(0f, 1.2f)
        val watts = (safeFtp * hrr.pow(1.35f)).coerceIn(0f, 900f)
        val syntheticRpm = if (watts > 0f) {
            (55f + (watts / safeFtp) * 35f).coerceIn(50f, 110f)
        } else {
            0f
        }
        return watts to syntheticRpm
    }

    private fun computeRpmPower(rpm: Float, safeGear: Int): Pair<Float, Float> {
        if (!rpm.isFinite() || rpm < 5f) return 0f to 0f
        val clampedRpm = rpm.coerceIn(0f, 220f)
        val gearMultiplier = 0.50f + (safeGear * 0.12f)
        val watts = (gearMultiplier * 0.032f * clampedRpm.pow(1.85f)).coerceIn(0f, 1200f)
        return watts to clampedRpm.coerceIn(0f, 160f)
    }

    fun computePowerWatts(
        mode: String,
        rpm: Float,
        bpm: Int,
        gear: Int
    ): Pair<Float, Float> {
        val safeGear = gear.coerceIn(1, 12)
        val safeRpm = if (rpm.isFinite()) rpm else 0f
        return if (mode == "WRIST") {
            val (hrWatts, hrRpm) = computeHrPowerAndRpm(bpm)
            if (safeRpm >= 5f) {
                val (rpmWatts, activeRpm) = computeRpmPower(safeRpm, safeGear)
                if (rpmWatts > hrWatts) rpmWatts to activeRpm else hrWatts to hrRpm
            } else {
                hrWatts to hrRpm
            }
        } else {
            // ANKLE mode: strictly pedal-cadence driven so stopping feet (0 RPM) coasts to a stop
            computeRpmPower(safeRpm, safeGear)
        }
    }

    /**
     * Returns road gradient (%) at a given course distance along the 4000m loop.
     */
    fun getCourseGradePercent(distanceMeters: Float): Float {
        if (!distanceMeters.isFinite()) return 0f
        val loopPos = ((distanceMeters % 4000f) + 4000f) % 4000f
        return when {
            loopPos < 1000f -> {
                // Flat Velodrome Sprint: 0.0% to +0.6%
                val t = loopPos / 1000f
                (0.6f * sin(t * PI)).toFloat()
            }
            loopPos < 2200f -> {
                // Alpine Switchback Climb: +2.0% to +7.5%
                val t = (loopPos - 1000f) / 1200f
                2.0f + 5.5f * sin(t * PI).toFloat()
            }
            loopPos < 3200f -> {
                // Coastal Ridge Descent: -1.5% to -5.5%
                val t = (loopPos - 2200f) / 1000f
                -1.5f - 4.0f * sin(t * PI).toFloat()
            }
            else -> {
                // Valley Flats: -0.4% to +0.4%
                val t = (loopPos - 3200f) / 800f
                0.4f * sin(t * 2.0 * PI).toFloat()
            }
        }
    }

    fun step(
        dtSeconds: Float,
        mode: String,
        rpm: Float,
        bpm: Int,
        gear: Int,
        isDrafting: Boolean = false,
        overrideGradePercent: Float? = null
    ): PhysicsStepResult {
        val dt = if (dtSeconds.isFinite()) dtSeconds.coerceIn(0.001f, 1.0f) else 0.05f
        val safeGear = gear.coerceIn(1, 12)
        val (watts, effectiveRpm) = computePowerWatts(mode, rpm, bpm, safeGear)
        val rawGrade = overrideGradePercent?.takeIf { it.isFinite() } ?: getCourseGradePercent(totalDistanceMeters)
        val gradePercent = rawGrade.coerceIn(-25f, 25f)

        val safeRiderWeight = if (riderWeightKg.isFinite()) riderWeightKg.coerceIn(35f, 180f) else 70f
        val safeBikeWeight = if (bikeWeightKg.isFinite()) bikeWeightKg.coerceIn(5f, 25f) else 9f
        val vMs = currentSpeedKmh / 3.6f
        val totalMass = safeRiderWeight + safeBikeWeight

        val dragFactor = if (isDrafting) constants.draftingAeroFactor else 1.0f
        val fAero = 0.5f * constants.airDensityRho * constants.cdaAero * dragFactor * vMs * vMs
        val fRoll = totalMass * 9.81f * constants.crrRolling

        // Indoor Trainer Difficulty (default 40%) + virtual cassette mechanical advantage
        val effectiveGrade = if (gradePercent > 0f) {
            val gearClimbFactor = (0.75f + (safeGear - 1) * 0.045f).coerceIn(0.75f, 1.25f)
            (gradePercent * constants.trainerDifficultyFactor * gearClimbFactor).coerceAtMost(6.0f)
        } else {
            gradePercent * 0.60f
        }
        val fGrav = totalMass * 9.81f * (effectiveGrade / 100f)

        val minCrawlVMs = if (watts > 0.5f) {
            (0.9f + (watts / 85f)).coerceIn(1.1f, 4.5f)
        } else {
            0f
        }

        val accelMs2 = if (watts <= 0.5f) {
            // Smooth coast-down combining road drag/gravity with gradual indoor flywheel resistance
            val naturalCoast = (0f - fAero - fRoll - fGrav) / totalMass
            val trainerBrake = -0.60f * ((gradePercent + 1.5f) / 1.5f).coerceIn(0f, 1f)
            naturalCoast + trainerBrake
        } else {
            val fDrive = watts / max(vMs, 0.8f)
            val rawAccel = (fDrive - fAero - fRoll - fGrav) / totalMass
            if (vMs < minCrawlVMs && rawAccel < 0.85f) {
                0.85f
            } else {
                rawAccel
            }
        }

        val nextVMs = (vMs + accelMs2 * dt).coerceIn(0f, 22.2f)
        currentSpeedKmh = if (nextVMs < 0.15f && watts == 0f) 0f else nextVMs * 3.6f

        val deltaDist = (currentSpeedKmh / 3.6f) * dt
        totalDistanceMeters += deltaDist
        if (gradePercent > 0f && deltaDist > 0f) {
            totalElevationMeters += deltaDist * (gradePercent / 100f)
        }

        // Human mechanical efficiency ~24%: 1 Watt-second = 1 Joule ~ 0.000997 kcal of metabolic energy
        totalCaloriesKcal += (watts * dt) * 0.000997f

        return PhysicsStepResult(
            watts = watts,
            wattsPerKg = watts / safeRiderWeight,
            effectiveRpm = effectiveRpm,
            speedKmh = currentSpeedKmh,
            distanceMeters = totalDistanceMeters,
            elevationMeters = totalElevationMeters,
            slopeGradePercent = gradePercent,
            caloriesKcal = totalCaloriesKcal
        )
    }

    fun reset() {
        currentSpeedKmh = 0f
        totalDistanceMeters = 0f
        totalElevationMeters = 0f
        totalCaloriesKcal = 0f
    }
}
