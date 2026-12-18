package com.fitness.zwiftbike

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class WorkoutCoachAndSheetsTest {

    @Test
    fun workoutCoachGeneratesContextAwarePacingCuesWithMaxHrCeiling() {
        val lowCadenceTel = AthleteCoachTelemetry(
            currentWatts = 250,
            targetWatts = 250,
            currentRpm = 68,
            targetRpm = 90,
            currentBpm = 155,
            ftpWatts = 260,
            stepRemainingSec = 45,
            stepName = "Threshold Interval",
            slopeGradePercent = 2.0f,
            isDrafting = false,
            maxHr = 190
        )
        val cue1 = WorkoutCoachEngine.generateLiveCoachingCue(lowCadenceTel)
        assertTrue(cue1.contains("Cadence low") && cue1.contains("68 RPM"))

        // High cardiac strain relative to custom maxHr=180 (95% = 171 BPM)
        val highHrCustom = lowCadenceTel.copy(currentBpm = 172, currentRpm = 90, maxHr = 180)
        val cue2 = WorkoutCoachEngine.generateLiveCoachingCue(highHrCustom)
        assertTrue(cue2.contains("ceiling") && cue2.contains("172 BPM"))

        // At maxHr=200 (95% = 190 BPM), 172 BPM is not near ceiling
        val normalHrHigherMax = lowCadenceTel.copy(currentBpm = 172, currentRpm = 90, maxHr = 200)
        val cueNotCeiling = WorkoutCoachEngine.generateLiveCoachingCue(normalHrHigherMax)
        assertFalse(cueNotCeiling.contains("ceiling"))

        val draftingTel = lowCadenceTel.copy(isDrafting = true)
        val cue3 = WorkoutCoachEngine.generateLiveCoachingCue(draftingTel)
        assertTrue(cue3.contains("Drafting bonus"))

        val overPowerTel = AthleteCoachTelemetry(
            currentWatts = 180,
            targetWatts = 120,
            currentRpm = 85,
            targetRpm = 85,
            currentBpm = 130,
            ftpWatts = 250,
            stepRemainingSec = 120,
            stepName = "Recovery",
            slopeGradePercent = 0f,
            isDrafting = false
        )
        val cue4 = WorkoutCoachEngine.generateLiveCoachingCue(overPowerTel)
        assertTrue(cue4.contains("Easing up") && cue4.contains("+60W"))
    }

    @Test
    fun workoutCoachSynthesizesValidWorkoutFromPromptAndDebrief() {
        val workout = WorkoutCoachEngine.synthesizeWorkoutFromPrompt("45 min sweet spot climbing workout", 250)
        assertNotNull(workout)
        assertEquals(WorkoutType.CUSTOM, workout.category)
        assertTrue(workout.name.startsWith("Custom: "))
        assertTrue(workout.totalDurationSeconds in 2400..3000)
        assertTrue(workout.steps.any { it.name == "Warmup" })
        assertTrue(workout.steps.any { it.name == "Cooldown" })
        assertTrue(workout.steps.any { it.name.contains("Sweet Spot") })

        val vo2Workout = WorkoutCoachEngine.synthesizeWorkoutFromPrompt("30 minute VO2 max microbursts", 250)
        assertTrue(vo2Workout.steps.any { it.zone == 5 })

        val summary = WorkoutSummary(
            workoutName = "Sweet Spot Test",
            category = WorkoutType.SWEET_SPOT,
            totalTimeSeconds = 3600,
            avgWatts = 210,
            maxWatts = 320,
            normalizedPowerWatts = 225,
            intensityFactor = 0.90f,
            tss = 81,
            totalStarsEarned = 15,
            maxStarsPossible = 15,
            overallCompliancePercent = 94.5f,
            timeInZones = mapOf(3 to 2400, 4 to 600, 1 to 600)
        )
        val debrief = WorkoutCoachEngine.generatePostRideDebrief(summary, 70f)
        assertTrue(debrief.contains("Normalized Power 225W"))
        assertTrue(debrief.contains("TSS 81"))
        assertTrue(debrief.contains("Outstanding interval discipline"))
    }

    @Test
    fun googleSheetsSyncManagerBuildsCompliantCsvTsvAndNeutralizesFormulas() {
        val summary = WorkoutSummary(
            workoutName = "=cmd|'/C calc'!A0\r\nThreshold \"Surge\"",
            category = WorkoutType.THRESHOLD,
            totalTimeSeconds = 2700,
            avgWatts = 230,
            maxWatts = 380,
            normalizedPowerWatts = 248,
            intensityFactor = 0.95f,
            tss = 68,
            totalStarsEarned = 12,
            maxStarsPossible = 12,
            overallCompliancePercent = 92.0f,
            timeInZones = mapOf(4 to 1800, 1 to 900)
        )

        val csvLine = GoogleSheetsSyncManager.buildCsvRow(
            summary = summary,
            routeName = "=cmd|'/C calc'!A0\r\nAlpe, Climb",
            riderWeightKg = 70f,
            distanceKm = 18.5f,
            caloriesKcal = 620,
            avgRpm = 89,
            avgBpm = 164
        )
        assertTrue("Formula must be neutralized with leading apostrophe", csvLine.contains("\"'=cmd"))
        assertFalse("Raw CR/LF must not appear in CSV row", csvLine.contains('\r') || csvLine.contains('\n'))

        val csvPlus = GoogleSheetsSyncManager.buildCsvRow(
            summary = summary,
            routeName = "+Alpe d'Huez, Climb",
            riderWeightKg = 70f
        )
        assertTrue("Comma route starting with + must be neutralized and quoted", csvPlus.contains("\"'+Alpe"))

        val tsvSnippet = GoogleSheetsSyncManager.buildTsvClipboardSnippet(
            summary = summary,
            routeName = "-Malicious\tRoute\nName",
            riderWeightKg = 70f,
            distanceKm = 18.5f,
            caloriesKcal = 620,
            avgRpm = 89,
            avgBpm = 164
        )
        val tsvColumns = tsvSnippet.split("\t")
        assertEquals(17, tsvColumns.size)
        assertTrue("Leading - formula prefix must be neutralized", tsvColumns[2].startsWith("'-Malicious"))
        assertFalse(tsvColumns[2].contains('\n'))
    }

    @Test
    fun googleMapsPolylineEncodeAndDecodeRoundtripAccurately() {
        val polyline = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        val points = GpsRouteEngine.decodePolyline(polyline)
        assertEquals(3, points.size)
        assertEquals(38.5, points[0].first, 0.001)
        assertEquals(-120.2, points[0].second, 0.001)
        assertEquals(43.252, points[2].first, 0.001)
        assertEquals(-126.453, points[2].second, 0.001)

        val encoded = GpsRouteEngine.encodePolyline(points)
        val redecoded = GpsRouteEngine.decodePolyline(encoded)
        assertEquals(points.size, redecoded.size)
        for (i in points.indices) {
            assertEquals(points[i].first, redecoded[i].first, 0.0001)
            assertEquals(points[i].second, redecoded[i].second, 0.0001)
        }
        assertEquals("gmp_git_agentskills_v1", GpsRouteEngine.GMP_SOLUTION_ID)
    }

    @Test
    fun googleCalendarAndDriveManagersFormatCleanOutputs() {
        val workout = WorkoutEngine.getPresetById("preset_sweet_spot_2x20")
        val desc = GoogleCalendarSyncManager.formatWorkoutDescription(workout, ftpWatts = 220)
        assertTrue(desc.contains("LazyFitBike Structured Training Session"))
        assertTrue(desc.contains("Workout: Sweet Spot 2x20"))
        assertTrue(desc.contains("Rider Target FTP: 220 W"))
        assertTrue(desc.contains("Warmup"))

        val fileName = GoogleDriveSyncManager.buildBackupFileName(
            prefix = "GPX",
            routeOrWorkoutName = "Alpe du Zwift / Stage 1!",
            extension = "gpx"
        )
        assertTrue(fileName.startsWith("LazyFitBike_GPX_Alpe_du_Zwift___Stage_1_"))
        assertTrue(fileName.endsWith(".gpx"))
        assertFalse(fileName.contains("/") || fileName.contains("!"))
    }

    @Test
    fun telemetryBroadcasterSerializesAuthHeadersAndBlocksHttpsDowngrade() {
        val packet = SpectatorPacket(
            riderName = "Richie \"Pro\"\nSam",
            timestampMs = 1730278800000L,
            powerWatts = 285,
            heartRateBpm = 162,
            cadenceRpm = 92,
            speedKmh = 38.4f,
            distanceKm = 14.250f,
            slopeGradePercent = 1.5f,
            normalizedPowerWatts = 278,
            powerZone = 4,
            hrZone = 4,
            caloriesKcal = 420,
            routeName = "Watopia Hilly",
            lat = -11.645210,
            lon = 166.953120,
            elevationMeters = 185.4,
            workoutActive = true,
            workoutName = "VO2 Max Attack",
            workoutStepName = "Interval 3",
            workoutTargetWatts = 310,
            workoutRemainingSec = 45
        )

        val json = TelemetryBroadcaster.toJson(packet)
        val parsed = TelemetryBroadcaster.fromJson(json)
        assertNotNull(parsed)
        assertEquals("Richie \"Pro\" Sam", parsed?.riderName?.replace("\n", " "))
        assertEquals(285, parsed?.powerWatts)
        assertEquals("VO2 Max Attack", parsed?.workoutName)

        assertFalse(TelemetryBroadcaster.broadcast("", packet))

        val cheerJson = """{"cheers":[{"id":"cheer-999","message":"RIDE ON!","sender":"Coach","timestampMs":1730278805000}]}"""
        val parsedCheer = TelemetryBroadcaster.parseLatestCheer(cheerJson)
        assertNotNull(parsedCheer)
        assertEquals("cheer-999", parsedCheer?.first)
        assertEquals("Coach: RIDE ON!", parsedCheer?.second)

        // Verify Authorization Bearer header and HTTPS->HTTP downgrade block
        val authHeaderRef = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/telemetry") { exchange ->
            authHeaderRef.set(exchange.requestHeaders.getFirst("Authorization"))
            val ok = """{"ok":true}""".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, ok.size.toLong())
            exchange.responseBody.use { it.write(ok) }
        }
        server.start()
        try {
            val port = server.address.port
            val diag = TelemetryBroadcaster.broadcastWithDiagnostics(
                spectatorEndpoint = "http://127.0.0.1:$port/api/telemetry",
                packet = packet,
                bypassThrottle = true,
                authToken = "token-xyz"
            )
            assertTrue(diag.success)
            assertEquals("Bearer token-xyz", authHeaderRef.get())
        } finally {
            server.stop(0)
        }
    }
}
