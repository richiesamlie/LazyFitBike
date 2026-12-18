package com.fitness.zwiftbike

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

enum class ConnectionState {
    WAITING_FOR_WATCH,
    LIVE_WATCH,
    SIGNAL_LOST,
    DEMO_MODE
}

data class PacerBot(
    val name: String,
    val wPerKg: Float,
    val speedMetersPerSec: Float,
    var distanceMeters: Float
)

data class RideUiState(
    val connectionState: ConnectionState = ConnectionState.WAITING_FOR_WATCH,
    val sensorMode: String = "ANKLE",
    val watts: Int = 0,
    val wattsPerKg: Float = 0f,
    val rpm: Int = 0,
    val bpm: Int = 0,
    val speedKmh: Float = 0f,
    val distanceKm: Float = 0f,
    val distanceMeters: Float = 0f,
    val elapsedSeconds: Int = 0,
    val caloriesKcal: Int = 0,
    val slopeGradePercent: Float = 0f,
    val elevationMeters: Float = 0f,
    val gear: Int = 7,
    val cameraMode: String = "CHASE",
    val demoSliderEffort: Float = 86f,
    val isDrafting: Boolean = false,
    val nearestBotLabel: String = "Bot C (2.5 W/kg) +12m",
    val activeRouteId: String = "alpe_dhuez",
    val activeRouteName: String = "Alpe d'Huez Climb",
    val activeRouteRegion: String = "French Alps, FR",
    val activeRouteDistanceMeters: Float = 4000f,
    val activeRoutePolylineJson: String = "[]",
    val activeRouteWaypoints: List<GpsWaypoint> = emptyList(),
    val currentLat: Double = 45.0592,
    val currentLon: Double = 6.0358,
    val currentEleMeters: Double = 724.0,
    val currentCurvature: Float = 0f,
    val recordedTrackPointsCount: Int = 0,
    val avgWatts: Int = 0,
    val avgBpm: Int = 0,
    val avgRpm: Int = 0,
    val isMapModalOpen: Boolean = false,
    val isStravaModalOpen: Boolean = false,
    val isUpdateModalOpen: Boolean = false,
    val isProfileModalOpen: Boolean = false,
    val isWorkoutModalOpen: Boolean = false,
    val isWorkoutSummaryModalOpen: Boolean = false,
    val isExitConfirmModalOpen: Boolean = false,
    val isWorkoutActive: Boolean = false,
    val workoutName: String = "",
    val workoutTargetWatts: Int = 0,
    val workoutTargetRpm: Int = 0,
    val workoutStepRemainingSec: Int = 0,
    val workoutStepIndex: Int = 0,
    val workoutTotalSteps: Int = 0,
    val workoutStepName: String = "",
    val workoutCompliancePercent: Float = 100f,
    val workoutEarnedStars: Int = 0,
    val workoutPacingPrompt: String = "",
    val workoutIntensityBiasPercent: Int = 0,
    val isWorkoutPaused: Boolean = false,
    val riderWeightKg: Float = 70f,
    val bikeWeightKg: Float = 9f,
    val ftpWatts: Int = 220,
    val restingHr: Int = 60,
    val maxHr: Int = 190,
    val riderAge: Int = 30,
    val powerZone: Int = 1,
    val hrZone: Int = 1,
    val installedVersionName: String = "v${BuildConfig.VERSION_NAME}",
    val latestReleaseTag: String = "Unchecked",
    val latestReleaseName: String = "",
    val latestPhoneApkUrl: String? = null,
    val latestWatchApkUrl: String? = null,
    val latestPhoneApkSha256: String? = null,
    val latestWatchApkSha256: String? = null,
    val updateDownloadProgress: Int = 0,
    val updateStatusMessage: String = "Tap Check GitHub to inspect richiesamlie/LazyFitBike releases.",
    val isCheckingUpdates: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val isUploadingStrava: Boolean = false,
    val statusBannerMessage: String = "",
    val isStatusError: Boolean = false,
    val aiCoachDebrief: String = "",
    val spectatorEndpointUrl: String = "",
    val spectatorAuthToken: String = "",
    val spectatorConnectionStatus: String = "",
    val isSpectatorConnected: Boolean? = null,
    val googleMapsApiKey: String = "",
    val mapCenterTriggerId: Long = 0L,
    val mapCenterLat: Double = 0.0,
    val mapCenterLon: Double = 0.0,
    val mapRouteFailedTriggerId: Long = 0L,
    val mapRouteFailedMessage: String = ""
) {
    val hasOpenFeatureModal: Boolean
        get() = isMapModalOpen ||
            isStravaModalOpen ||
            isUpdateModalOpen ||
            isProfileModalOpen ||
            isWorkoutModalOpen ||
            isWorkoutSummaryModalOpen

    fun reduceBackPress(): RideUiState {
        return when {
            hasOpenFeatureModal -> copy(
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
            isExitConfirmModalOpen -> copy(isExitConfirmModalOpen = false)
            else -> copy(isExitConfirmModalOpen = true)
        }
    }
}

class RideViewModel(application: Application) : AndroidViewModel(application) {

    private val physics = CyclingPhysics()
    private var activeRoute: GpsRoute = GpsRouteEngine.presetRoutes.first()

    private val tonePlayer = WorkoutTonePlayer()
    private val _workoutProgress = MutableStateFlow<WorkoutProgress?>(null)
    val workoutProgress: StateFlow<WorkoutProgress?> = _workoutProgress.asStateFlow()

    private val _workoutSummary = MutableStateFlow<WorkoutSummary?>(null)
    val workoutSummary: StateFlow<WorkoutSummary?> = _workoutSummary.asStateFlow()

    private val workoutWattsHistory = Collections.synchronizedList(ArrayList<Int>())
    private val currentStepWattsSamples = Collections.synchronizedList(ArrayList<Int>())
    private var rampFailureSecondsCount = 0

    private val recordedPoints = Collections.synchronizedList(ArrayList<RecordedTrackPoint>())
    private var lastRecordedElapsedSec: Int = 0
    private var wattsSum: Long = 0L
    private var bpmSum: Long = 0L
    private var rpmSum: Long = 0L

    private val _uiState = MutableStateFlow(
        RideUiState(
            activeRouteId = activeRoute.id,
            activeRouteName = activeRoute.name,
            activeRouteRegion = activeRoute.region,
            activeRouteDistanceMeters = activeRoute.totalDistanceMeters,
            activeRoutePolylineJson = activeRoute.toCompactJsonArray(),
            activeRouteWaypoints = activeRoute.waypoints,
            currentLat = activeRoute.waypoints.first().lat,
            currentLon = activeRoute.waypoints.first().lon,
            currentEleMeters = activeRoute.waypoints.first().ele,
            installedVersionName = resolveInstalledVersion(application)
        )
    )
    val uiState: StateFlow<RideUiState> = _uiState.asStateFlow()

    @Volatile
    private var lastWatchPacketElapsedMs: Long = 0L

    @Volatile
    private var watchRpm: Float = 0f

    @Volatile
    private var watchBpm: Int = 0

    private var elapsedAccumulatorSec: Float = 0f
    private var workoutAccumulatorSec: Float = 0f
    private var lastWorkoutTickSec: Int = 0
    private var lastIdleSpectatorHeartbeatMs: Long = 0L

    private var customRouteJob: Job? = null
    private var locationTimeoutJob: Job? = null
    private var activeLocationManager: LocationManager? = null
    private var activeLocationListener: LocationListener? = null

    private val bots = listOf(
        PacerBot("Bot A", 1.8f, 7.2f, 40f),
        PacerBot("Bot B", 2.2f, 8.1f, 95f),
        PacerBot("Bot C", 2.5f, 8.8f, 18f),
        PacerBot("Bot D", 3.0f, 9.8f, 180f),
        PacerBot("Bot E", 3.6f, 10.9f, 310f)
    )

    private val receiver = TelemetryReceiver(
        context = application,
        onPacket = { packet ->
            lastWatchPacketElapsedMs = SystemClock.elapsedRealtime()
            watchRpm = packet.rpm
            watchBpm = packet.bpm
            _uiState.update { current ->
                if (current.connectionState != ConnectionState.DEMO_MODE) {
                    current.copy(
                        connectionState = ConnectionState.LIVE_WATCH,
                        sensorMode = packet.mode
                    )
                } else {
                    current
                }
            }
        },
        onControl = { command ->
            when {
                command.startsWith("MODE_SYNC:") -> {
                    val mode = command.removePrefix("MODE_SYNC:").trim().uppercase(Locale.US)
                    if (mode == "ANKLE" || mode == "WRIST") {
                        _uiState.update { it.copy(sensorMode = mode) }
                    }
                }
                command == "WATCH_STOPPED" -> {
                    watchRpm = 0f
                    watchBpm = 0
                    lastWatchPacketElapsedMs = 0L
                    _uiState.update { current ->
                        if (current.connectionState != ConnectionState.DEMO_MODE) {
                            current.copy(
                                connectionState = ConnectionState.WAITING_FOR_WATCH,
                                watts = 0,
                                rpm = 0,
                                bpm = 0
                            )
                        } else {
                            current
                        }
                    }
                }
            }
        }
    )

    private fun resolveInstalledVersion(app: Application): String {
        return runCatching {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            val vName = info.versionName ?: BuildConfig.VERSION_NAME
            if (vName.startsWith("v")) vName else "v$vName"
        }.getOrDefault("v${BuildConfig.VERSION_NAME}")
    }

    private fun loadSavedProfile(app: Application) {
        val primaryPrefs = app.getSharedPreferences("lazyfitbike_rider_profile", Context.MODE_PRIVATE)
        val prefs = if (primaryPrefs.all.isEmpty()) {
            app.getSharedPreferences("velopulse_rider_profile", Context.MODE_PRIVATE)
        } else {
            primaryPrefs
        }
        val secretPrefs = app.getSharedPreferences("lazyfitbike_secrets", Context.MODE_PRIVATE)

        val weight = prefs.getFloat("riderWeightKg", 70f).coerceIn(35f, 180f)
        val bikeWeight = prefs.getFloat("bikeWeightKg", 9f).coerceIn(5f, 25f)
        val ftp = prefs.getInt("ftpWatts", 220).coerceIn(60, 550)
        val restHr = prefs.getInt("restingHr", 60).coerceIn(35, 100)
        val maxHrVal = prefs.getInt("maxHr", 190).coerceIn(130, 230)
        val age = prefs.getInt("riderAge", 30).coerceIn(12, 95)
        val rawSpecUrl = prefs.getString("spectatorEndpointUrl", "") ?: ""
        val specUrl = TelemetryBroadcaster.normalizeEndpointUrl(rawSpecUrl)
        if (rawSpecUrl.isNotBlank() && specUrl.isNotBlank() && specUrl != rawSpecUrl) {
            primaryPrefs.edit().putString("spectatorEndpointUrl", specUrl).apply()
        }

        // Migrate legacy API key from unexcluded profile prefs into backup-excluded secrets prefs
        val legacyGmpKey = primaryPrefs.getString("googleMapsApiKey", "") ?: ""
        if (legacyGmpKey.isNotBlank() && secretPrefs.getString("googleMapsApiKey", "").isNullOrBlank()) {
            secretPrefs.edit().putString("googleMapsApiKey", legacyGmpKey).apply()
            primaryPrefs.edit().remove("googleMapsApiKey").apply()
        }
        val savedGmpKey = secretPrefs.getString("googleMapsApiKey", "") ?: ""
        if (savedGmpKey.isNotBlank()) {
            GpsRouteEngine.googleMapsApiKey = savedGmpKey
        }
        val savedSpecToken = secretPrefs.getString("spectatorAuthToken", "") ?: ""

        physics.updateProfile(
            riderWeightKg = weight,
            bikeWeightKg = bikeWeight,
            ftpWatts = ftp.toFloat(),
            restingHr = restHr.toFloat(),
            maxHr = maxHrVal.toFloat()
        )
        _uiState.update {
            it.copy(
                riderWeightKg = weight,
                bikeWeightKg = bikeWeight,
                ftpWatts = ftp,
                restingHr = restHr,
                maxHr = maxHrVal,
                riderAge = age,
                spectatorEndpointUrl = specUrl,
                spectatorAuthToken = savedSpecToken,
                spectatorConnectionStatus = if (specUrl.isNotBlank()) "Ready ($specUrl)" else "",
                googleMapsApiKey = savedGmpKey
            )
        }
    }

    init {
        loadSavedProfile(application)
        receiver.start()
        startPhysicsLoop()
    }

    fun reportStatusError(message: String) {
        _uiState.update { it.copy(statusBannerMessage = message, isStatusError = true) }
    }

    private fun startPhysicsLoop() {
        viewModelScope.launch {
            var lastLoopNs = SystemClock.elapsedRealtimeNanos()
            while (isActive) {
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val dt = ((nowNs - lastLoopNs) / 1_000_000_000f).coerceIn(0.005f, 0.25f)
                lastLoopNs = nowNs

                val nowElapsedMs = SystemClock.elapsedRealtime()
                val nowWallMs = System.currentTimeMillis()
                val current = _uiState.value

                val nextConnState = when (current.connectionState) {
                    ConnectionState.LIVE_WATCH -> {
                        if (nowElapsedMs - lastWatchPacketElapsedMs > 3000L) {
                            ConnectionState.SIGNAL_LOST
                        } else {
                            ConnectionState.LIVE_WATCH
                        }
                    }
                    else -> current.connectionState
                }

                val inputRpm: Float
                val inputBpm: Int
                when (nextConnState) {
                    ConnectionState.DEMO_MODE -> {
                        inputRpm = current.demoSliderEffort
                        inputBpm = if (current.demoSliderEffort < 5f) {
                            68
                        } else {
                            (85f + current.demoSliderEffort * 0.72f).roundToInt().coerceIn(68, 192)
                        }
                    }
                    ConnectionState.LIVE_WATCH -> {
                        inputRpm = watchRpm
                        inputBpm = watchBpm.coerceAtLeast(0)
                    }
                    ConnectionState.WAITING_FOR_WATCH,
                    ConnectionState.SIGNAL_LOST -> {
                        inputRpm = 0f
                        inputBpm = 0
                    }
                }

                val routeTotal = activeRoute.totalDistanceMeters.coerceAtLeast(100f)
                var closestDelta = Float.MAX_VALUE
                var closestBot = bots[2]
                var draftingNow = false

                for (bot in bots) {
                    bot.distanceMeters = (bot.distanceMeters + bot.speedMetersPerSec * dt) % routeTotal
                    val riderLoopDist = current.distanceMeters % routeTotal
                    var delta = bot.distanceMeters - riderLoopDist
                    if (delta < -routeTotal / 2f) delta += routeTotal
                    if (delta > routeTotal / 2f) delta -= routeTotal

                    if (abs(delta) < abs(closestDelta)) {
                        closestDelta = delta
                        closestBot = bot
                    }
                    if (delta in 1.0f..8.5f && current.speedKmh > 12f) {
                        draftingNow = true
                    }
                }

                val gpsNow = GpsRouteEngine.interpolateAtDistance(activeRoute, physics.totalDistanceMeters)

                val stepResult = physics.step(
                    dtSeconds = dt,
                    mode = current.sensorMode,
                    rpm = inputRpm,
                    bpm = inputBpm,
                    gear = current.gear,
                    isDrafting = draftingNow,
                    overrideGradePercent = gpsNow.gradePercent
                )

                val gpsAfterStep = GpsRouteEngine.interpolateAtDistance(activeRoute, stepResult.distanceMeters)

                var didTickWholeSec = false
                val wInt = if (stepResult.watts.isFinite()) stepResult.watts.roundToInt() else 0
                val rInt = if (stepResult.effectiveRpm.isFinite()) stepResult.effectiveRpm.roundToInt() else 0
                if (stepResult.speedKmh > 0.1f || stepResult.watts > 0.5f) {
                    elapsedAccumulatorSec += dt
                    val wholeSec = elapsedAccumulatorSec.toInt()
                    if (wholeSec > lastRecordedElapsedSec) {
                        lastRecordedElapsedSec = wholeSec
                        didTickWholeSec = true
                        synchronized(recordedPoints) {
                            recordedPoints.add(
                                RecordedTrackPoint(
                                    lat = gpsAfterStep.lat,
                                    lon = gpsAfterStep.lon,
                                    eleMeters = gpsAfterStep.ele,
                                    timestampEpochMs = nowWallMs,
                                    watts = wInt,
                                    rpm = rInt,
                                    bpm = inputBpm
                                )
                            )
                        }
                        wattsSum += wInt
                        bpmSum += inputBpm
                        rpmSum += rInt
                    }
                }

                val activeWp = _workoutProgress.value
                val canAdvanceWorkout = nextConnState == ConnectionState.LIVE_WATCH ||
                    nextConnState == ConnectionState.DEMO_MODE
                if (activeWp != null && !activeWp.isPaused && !activeWp.isCompleted && canAdvanceWorkout) {
                    workoutAccumulatorSec += dt
                    val workoutSec = workoutAccumulatorSec.toInt()
                    if (workoutSec > lastWorkoutTickSec) {
                        lastWorkoutTickSec = workoutSec
                        didTickWholeSec = true
                        tickWorkoutSecond(wInt, rInt, inputBpm)
                    }
                }

                val count: Int
                val avgW: Int
                val avgB: Int
                val avgR: Int
                synchronized(recordedPoints) {
                    count = recordedPoints.size
                    avgW = if (count > 0) (wattsSum / count).toInt() else 0
                    avgB = if (count > 0) (bpmSum / count).toInt() else 0
                    avgR = if (count > 0) (rpmSum / count).toInt() else 0
                }

                val signPrefix = if (closestDelta >= 0f) "+" else ""
                val botLabel = buildString {
                    append("${closestBot.name} (${closestBot.wPerKg} W/kg) ")
                    append("$signPrefix${closestDelta.roundToInt()}m")
                    if (draftingNow) append(" [DRAFT]")
                }

                val pZone = CyclingPhysics.computePowerZone(wInt, physics.ftpWatts)
                val hZone = CyclingPhysics.computeHrZone(inputBpm, physics.maxHr)

                val wp = _workoutProgress.value
                val isWorkoutActive = wp != null && !wp.isCompleted
                val wTargetWatts = wp?.targetWatts ?: 0
                val wTargetRpm = wp?.targetCadenceRpm ?: 0
                val wRemaining = wp?.stepRemainingSeconds ?: 0
                val wStepIdx = wp?.currentStepIndex ?: 0
                val wTotalSteps = wp?.workout?.steps?.size ?: 0
                val wStepName = wp?.currentStep?.name ?: ""
                val wComp = wp?.currentStepCompliancePercent ?: 100f
                val wStars = wp?.earnedStars ?: 0
                val wPrompt = wp?.pacingPrompt ?: ""
                val wBias = wp?.intensityBiasPercent ?: 0
                val wPaused = wp?.isPaused ?: false
                val wName = wp?.workout?.name ?: ""

                // Live Spectator Telemetry Broadcasting (1 Hz while moving, 5s keep-alive while idle)
                val spectatorUrl = _uiState.value.spectatorEndpointUrl
                val spectatorToken = _uiState.value.spectatorAuthToken
                if (spectatorUrl.isNotBlank() && (didTickWholeSec || nowElapsedMs - lastIdleSpectatorHeartbeatMs >= 5000L)) {
                    lastIdleSpectatorHeartbeatMs = nowElapsedMs
                    val npWatts = synchronized(workoutWattsHistory) {
                        if (workoutWattsHistory.isNotEmpty()) WorkoutEngine.computeNormalizedPower(ArrayList(workoutWattsHistory)) else wInt
                    }
                    val packet = buildSpectatorPacket(
                        nowMs = nowWallMs,
                        powerWatts = wInt,
                        heartRateBpm = inputBpm,
                        cadenceRpm = rInt,
                        speedKmh = stepResult.speedKmh,
                        distanceKm = stepResult.distanceMeters / 1000f,
                        slopeGradePercent = stepResult.slopeGradePercent,
                        normalizedPowerWatts = npWatts,
                        powerZone = pZone,
                        hrZone = hZone,
                        caloriesKcal = stepResult.caloriesKcal.roundToInt(),
                        routeName = activeRoute.name,
                        lat = gpsAfterStep.lat,
                        lon = gpsAfterStep.lon,
                        elevationMeters = gpsAfterStep.ele,
                        workoutActive = isWorkoutActive,
                        workoutName = wName,
                        workoutStepName = wStepName,
                        workoutTargetWatts = wTargetWatts,
                        workoutRemainingSec = wRemaining
                    )
                    dispatchSpectatorPacket(spectatorUrl, spectatorToken, packet, bypassThrottle = false)
                }

                _uiState.update { latest ->
                    val resolvedConn = if (latest.connectionState == current.connectionState) {
                        nextConnState
                    } else {
                        latest.connectionState
                    }
                    latest.copy(
                        connectionState = resolvedConn,
                        watts = wInt,
                        wattsPerKg = stepResult.wattsPerKg,
                        rpm = rInt,
                        bpm = inputBpm,
                        powerZone = pZone,
                        hrZone = hZone,
                        speedKmh = stepResult.speedKmh,
                        distanceKm = stepResult.distanceMeters / 1000f,
                        distanceMeters = stepResult.distanceMeters,
                        elapsedSeconds = elapsedAccumulatorSec.toInt(),
                        caloriesKcal = stepResult.caloriesKcal.roundToInt(),
                        slopeGradePercent = stepResult.slopeGradePercent,
                        elevationMeters = stepResult.elevationMeters,
                        isDrafting = draftingNow,
                        nearestBotLabel = botLabel,
                        currentLat = gpsAfterStep.lat,
                        currentLon = gpsAfterStep.lon,
                        currentEleMeters = gpsAfterStep.ele,
                        currentCurvature = gpsAfterStep.curvatureNormalized,
                        recordedTrackPointsCount = count,
                        avgWatts = avgW,
                        avgBpm = avgB,
                        avgRpm = avgR,
                        isWorkoutActive = isWorkoutActive,
                        workoutName = wName,
                        workoutTargetWatts = wTargetWatts,
                        workoutTargetRpm = wTargetRpm,
                        workoutStepRemainingSec = wRemaining,
                        workoutStepIndex = wStepIdx,
                        workoutTotalSteps = wTotalSteps,
                        workoutStepName = wStepName,
                        workoutCompliancePercent = wComp,
                        workoutEarnedStars = wStars,
                        workoutPacingPrompt = wPrompt,
                        workoutIntensityBiasPercent = wBias,
                        isWorkoutPaused = wPaused
                    )
                }

                delay(50L)
            }
        }
    }

    fun selectPresetRoute(routeId: String) {
        val route = GpsRouteEngine.getPresetById(routeId)
        applyNewRoute(route, "Loaded preset route: ${route.name}")
    }

    fun importGpxRouteXml(gpxXml: String) {
        val parsed = GpsRouteEngine.parseGpxRoute(gpxXml)
        if (parsed != null) {
            applyNewRoute(parsed, "Imported GPX route: ${parsed.name} (${parsed.waypoints.size} pts)")
        } else {
            _uiState.update {
                it.copy(
                    statusBannerMessage = "Could not parse GPX file: ensure it contains valid <trkpt lat lon> tags.",
                    isStatusError = true
                )
            }
        }
    }

    fun requestCustomOsrmRoute(startLat: Double, startLon: Double, endLat: Double, endLon: Double) {
        if (!startLat.isFinite() || !startLon.isFinite() || !endLat.isFinite() || !endLon.isFinite() ||
            startLat !in -85.0511..85.0511 || endLat !in -85.0511..85.0511 ||
            startLon !in -180.0..180.0 || endLon !in -180.0..180.0
        ) {
            val errMsg = "Invalid map coordinates selected."
            _uiState.update {
                it.copy(
                    statusBannerMessage = errMsg,
                    isStatusError = true,
                    mapRouteFailedTriggerId = it.mapRouteFailedTriggerId + 1L,
                    mapRouteFailedMessage = errMsg
                )
            }
            return
        }

        val hasGmp = !GpsRouteEngine.googleMapsApiKey.isNullOrBlank()
        _uiState.update {
            it.copy(
                statusBannerMessage = if (hasGmp) {
                    "Computing cycling route & elevation via Google Maps..."
                } else {
                    "Fetching online road route from OSRM..."
                },
                isStatusError = false
            )
        }

        customRouteJob?.cancel()
        customRouteJob = viewModelScope.launch {
            val route = GpsRouteEngine.fetchBestRoute(startLat, startLon, endLat, endLon)
            if (route != null) {
                val distKmStr = String.format(Locale.US, "%.1f", route.totalDistanceMeters / 1000f)
                applyNewRoute(
                    route,
                    "Loaded ${route.region} route ($distKmStr km, +${route.totalElevationGainMeters.roundToInt()}m elevation)"
                )
            } else {
                val errMsg = "Route request failed or timed out. Check connection and tap Retry Route."
                _uiState.update {
                    it.copy(
                        statusBannerMessage = errMsg,
                        isStatusError = true,
                        mapRouteFailedTriggerId = it.mapRouteFailedTriggerId + 1L,
                        mapRouteFailedMessage = errMsg
                    )
                }
            }
        }
    }

    private fun applyNewRoute(route: GpsRoute, statusMsg: String) {
        activeRoute = route
        physics.reset()
        synchronized(recordedPoints) {
            recordedPoints.clear()
        }
        lastRecordedElapsedSec = 0
        elapsedAccumulatorSec = 0f
        wattsSum = 0L
        bpmSum = 0L
        rpmSum = 0L
        _workoutSummary.value = null
        val firstWp = route.waypoints.first()
        _uiState.update {
            it.copy(
                activeRouteId = route.id,
                activeRouteName = route.name,
                activeRouteRegion = route.region,
                activeRouteDistanceMeters = route.totalDistanceMeters,
                activeRoutePolylineJson = route.toCompactJsonArray(),
                activeRouteWaypoints = route.waypoints,
                currentLat = firstWp.lat,
                currentLon = firstWp.lon,
                currentEleMeters = firstWp.ele,
                recordedTrackPointsCount = 0,
                statusBannerMessage = statusMsg,
                isStatusError = false
            )
        }
    }

    fun setMapModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isMapModalOpen = open,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
    }

    fun setStravaModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isStravaModalOpen = open,
                isMapModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
    }

    fun setUpdateModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isUpdateModalOpen = open,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
        if (open && _uiState.value.latestReleaseTag == "Unchecked") {
            checkGithubUpdates()
        }
    }

    fun setProfileModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isProfileModalOpen = open,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
    }

    fun setWorkoutModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isWorkoutModalOpen = open,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
    }

    fun setWorkoutSummaryModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isWorkoutSummaryModalOpen = open,
                isWorkoutModalOpen = false,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isExitConfirmModalOpen = false
            )
        }
    }

    fun setExitConfirmModalOpen(open: Boolean) {
        _uiState.update {
            it.copy(
                isExitConfirmModalOpen = open,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false
            )
        }
    }

    fun handleBackPress() {
        _uiState.update { it.reduceBackPress() }
    }

    fun saveRiderProfile(
        riderWeightKg: Float,
        bikeWeightKg: Float,
        ftpWatts: Int,
        restingHr: Int,
        maxHr: Int,
        riderAge: Int
    ) {
        val safeWeight = if (riderWeightKg.isFinite()) riderWeightKg.coerceIn(35f, 180f) else 70f
        val safeBike = if (bikeWeightKg.isFinite()) bikeWeightKg.coerceIn(5f, 25f) else 9f
        val safeFtp = ftpWatts.coerceIn(60, 550)
        val safeRestHr = restingHr.coerceIn(35, 100)
        val safeMaxHr = maxHr.coerceIn(130, 230).coerceAtLeast(safeRestHr + 30)
        val safeAge = riderAge.coerceIn(12, 95)

        physics.updateProfile(
            riderWeightKg = safeWeight,
            bikeWeightKg = safeBike,
            ftpWatts = safeFtp.toFloat(),
            restingHr = safeRestHr.toFloat(),
            maxHr = safeMaxHr.toFloat()
        )

        val prefs = getApplication<Application>()
            .getSharedPreferences("lazyfitbike_rider_profile", Context.MODE_PRIVATE)
        prefs.edit()
            .putFloat("riderWeightKg", safeWeight)
            .putFloat("bikeWeightKg", safeBike)
            .putInt("ftpWatts", safeFtp)
            .putInt("restingHr", safeRestHr)
            .putInt("maxHr", safeMaxHr)
            .putInt("riderAge", safeAge)
            .apply()

        val weightStr = String.format(Locale.US, "%.1f", safeWeight).removeSuffix(".0")
        _uiState.update {
            it.copy(
                riderWeightKg = safeWeight,
                bikeWeightKg = safeBike,
                ftpWatts = safeFtp,
                restingHr = safeRestHr,
                maxHr = safeMaxHr,
                riderAge = safeAge,
                statusBannerMessage = "Saved Rider Profile: ${weightStr}kg, FTP ${safeFtp}W, Max HR $safeMaxHr BPM",
                isStatusError = false
            )
        }

        // Sync Max HR to watch so watch Z1-Z5 colors match the rider's custom threshold
        sendControlMessageToWatch("SET_MAX_HR:$safeMaxHr")
    }

    fun checkGithubUpdates() {
        if (_uiState.value.isCheckingUpdates) return
        _uiState.update {
            it.copy(
                isCheckingUpdates = true,
                updateStatusMessage = "Checking GitHub API (richiesamlie/LazyFitBike)..."
            )
        }
        viewModelScope.launch {
            try {
                val info = GithubUpdater.fetchLatestRelease()
                if (info != null) {
                    val installedClean = _uiState.value.installedVersionName.trim().removePrefix("v")
                    val latestClean = info.tagName.trim().removePrefix("v")
                    val isSameVersion = installedClean.equals(latestClean, ignoreCase = true)
                    val statusMsg = if (isSameVersion) {
                        "Up to date. Installed ${_uiState.value.installedVersionName} matches GitHub latest (${info.tagName})."
                    } else {
                        "Update available: ${info.tagName} (Installed: ${_uiState.value.installedVersionName})"
                    }
                    _uiState.update {
                        it.copy(
                            latestReleaseTag = info.tagName,
                            latestReleaseName = info.releaseName,
                            latestPhoneApkUrl = info.phoneApkUrl,
                            latestWatchApkUrl = info.watchApkUrl,
                            latestPhoneApkSha256 = info.phoneApkSha256,
                            latestWatchApkSha256 = info.watchApkSha256,
                            updateStatusMessage = statusMsg
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            updateStatusMessage = "No release found yet or offline. Push a release to richiesamlie/LazyFitBike."
                        )
                    }
                }
            } finally {
                _uiState.update { it.copy(isCheckingUpdates = false) }
            }
        }
    }

    fun downloadAndInstallPhoneUpdate(context: Context) {
        if (_uiState.value.isDownloadingUpdate) return
        val appCtx = context.applicationContext
        _uiState.update { it.copy(isDownloadingUpdate = true) }
        viewModelScope.launch {
            try {
                var phoneUrl = _uiState.value.latestPhoneApkUrl
                var expectedSha = _uiState.value.latestPhoneApkSha256
                if (phoneUrl.isNullOrEmpty()) {
                    val info = GithubUpdater.fetchLatestRelease()
                    phoneUrl = info?.phoneApkUrl
                    expectedSha = info?.phoneApkSha256
                    if (info != null) {
                        _uiState.update {
                            it.copy(
                                latestReleaseTag = info.tagName,
                                latestPhoneApkUrl = info.phoneApkUrl,
                                latestWatchApkUrl = info.watchApkUrl,
                                latestPhoneApkSha256 = info.phoneApkSha256,
                                latestWatchApkSha256 = info.watchApkSha256
                            )
                        }
                    }
                }
                if (phoneUrl.isNullOrEmpty()) {
                    _uiState.update {
                        it.copy(updateStatusMessage = "No LazyFitBike-phone.apk asset found in latest GitHub release.")
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        updateDownloadProgress = 0,
                        updateStatusMessage = "Downloading LazyFitBike-phone.apk from GitHub..."
                    )
                }
                val file = GithubUpdater.downloadApkToFile(
                    context = appCtx,
                    apkUrl = phoneUrl,
                    targetFileName = "LazyFitBike-phone.apk",
                    expectedSha256 = expectedSha,
                    onProgress = { pct ->
                        _uiState.update { it.copy(updateDownloadProgress = pct) }
                    }
                )
                if (file != null) {
                    val installMsg = GithubUpdater.promptInstallApk(appCtx, file)
                    _uiState.update {
                        it.copy(
                            updateDownloadProgress = 100,
                            updateStatusMessage = installMsg
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(updateStatusMessage = "Failed to download or verify Phone APK from GitHub.")
                    }
                }
            } finally {
                _uiState.update { it.copy(isDownloadingUpdate = false) }
            }
        }
    }

    fun downloadAndRelayWatchUpdate(context: Context) {
        if (_uiState.value.isDownloadingUpdate) return
        val appCtx = context.applicationContext
        _uiState.update { it.copy(isDownloadingUpdate = true) }
        viewModelScope.launch {
            try {
                var watchUrl = _uiState.value.latestWatchApkUrl
                var expectedSha = _uiState.value.latestWatchApkSha256
                if (watchUrl.isNullOrEmpty()) {
                    val info = GithubUpdater.fetchLatestRelease()
                    watchUrl = info?.watchApkUrl
                    expectedSha = info?.watchApkSha256
                    if (info != null) {
                        _uiState.update {
                            it.copy(
                                latestReleaseTag = info.tagName,
                                latestPhoneApkUrl = info.phoneApkUrl,
                                latestWatchApkUrl = info.watchApkUrl,
                                latestPhoneApkSha256 = info.phoneApkSha256,
                                latestWatchApkSha256 = info.watchApkSha256
                            )
                        }
                    }
                }
                if (watchUrl.isNullOrEmpty()) {
                    _uiState.update {
                        it.copy(updateStatusMessage = "No LazyFitBike-watch.apk asset found in latest GitHub release.")
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        updateDownloadProgress = 0,
                        updateStatusMessage = "Downloading LazyFitBike-watch.apk from GitHub..."
                    )
                }
                val file = GithubUpdater.downloadApkToFile(
                    context = appCtx,
                    apkUrl = watchUrl,
                    targetFileName = "LazyFitBike-watch.apk",
                    expectedSha256 = expectedSha,
                    onProgress = { pct ->
                        _uiState.update { it.copy(updateDownloadProgress = pct) }
                    }
                )
                if (file != null) {
                    _uiState.update {
                        it.copy(updateStatusMessage = "Streaming Watch APK over Bluetooth ChannelClient...")
                    }
                    val relayMsg = GithubUpdater.pushWatchApkOverBluetooth(appCtx, file)
                    _uiState.update {
                        it.copy(
                            updateDownloadProgress = 100,
                            updateStatusMessage = relayMsg
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(updateStatusMessage = "Failed to download or verify Watch APK from GitHub.")
                    }
                }
            } finally {
                _uiState.update { it.copy(isDownloadingUpdate = false) }
            }
        }
    }

    fun shareWatchUpdateApk(context: Context) {
        if (_uiState.value.isDownloadingUpdate) return
        val appCtx = context.applicationContext
        _uiState.update { it.copy(isDownloadingUpdate = true) }
        viewModelScope.launch {
            try {
                val cached = File(File(appCtx.cacheDir, "updates"), "LazyFitBike-watch.apk")
                if (cached.exists() && cached.length() > 0L) {
                    val msg = GithubUpdater.shareWatchApkFile(appCtx, cached)
                    _uiState.update { it.copy(updateStatusMessage = msg) }
                    return@launch
                }
                var watchUrl = _uiState.value.latestWatchApkUrl
                var expectedSha = _uiState.value.latestWatchApkSha256
                if (watchUrl.isNullOrEmpty()) {
                    val info = GithubUpdater.fetchLatestRelease()
                    watchUrl = info?.watchApkUrl
                    expectedSha = info?.watchApkSha256
                }
                if (watchUrl.isNullOrEmpty()) {
                    _uiState.update {
                        it.copy(updateStatusMessage = "Tap Check GitHub first to locate LazyFitBike-watch.apk.")
                    }
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        updateDownloadProgress = 0,
                        updateStatusMessage = "Downloading LazyFitBike-watch.apk for Share Sheet..."
                    )
                }
                val file = GithubUpdater.downloadApkToFile(
                    context = appCtx,
                    apkUrl = watchUrl,
                    targetFileName = "LazyFitBike-watch.apk",
                    expectedSha256 = expectedSha,
                    onProgress = { pct ->
                        _uiState.update { it.copy(updateDownloadProgress = pct) }
                    }
                )
                if (file != null) {
                    val msg = GithubUpdater.shareWatchApkFile(appCtx, file)
                    _uiState.update {
                        it.copy(
                            updateDownloadProgress = 100,
                            updateStatusMessage = msg
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(updateStatusMessage = "Failed to download or verify Watch APK from GitHub.")
                    }
                }
            } finally {
                _uiState.update { it.copy(isDownloadingUpdate = false) }
            }
        }
    }

    private fun snapshotRecordedTrackPoints(): List<RecordedTrackPoint> {
        return synchronized(recordedPoints) {
            ArrayList(recordedPoints)
        }
    }

    fun exportAndShareStravaGpx(context: Context) {
        val snapshot = snapshotRecordedTrackPoints()
        if (snapshot.isEmpty()) {
            reportStatusError("No ride telemetry recorded yet. Pedal for a few seconds before exporting.")
            return
        }
        val effectiveTitle = _workoutSummary.value?.workoutName?.let { "$it - ${activeRoute.name}" }
            ?: _workoutProgress.value?.workout?.name?.let { "$it - ${activeRoute.name}" }
            ?: activeRoute.name
        val appCtx = context.applicationContext
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    StravaSyncManager.writeStravaGpxToCache(appCtx, effectiveTitle, snapshot)
                }.getOrNull()
            }
            if (file == null) {
                reportStatusError("Failed to generate .GPX file.")
                return@launch
            }
            val launched = StravaSyncManager.launchShareGpxChooser(context, effectiveTitle, file)
            if (launched) {
                _uiState.update {
                    it.copy(
                        statusBannerMessage = "Exported ${snapshot.size} GPS+HR+Watts points to ${file.name}",
                        isStatusError = false
                    )
                }
            } else {
                reportStatusError("No app available to share .GPX ride file.")
            }
        }
    }

    fun uploadDirectToStrava(accessToken: String, onSuccess: () -> Unit = {}) {
        if (_uiState.value.isUploadingStrava) return
        val cleanToken = accessToken.trim()
        if (cleanToken.isEmpty()) {
            reportStatusError("Enter a valid Strava OAuth2 Access Token (scope: activity:write).")
            return
        }
        val snapshot = snapshotRecordedTrackPoints()
        if (snapshot.isEmpty()) {
            reportStatusError("No trackpoints recorded yet. Pedal for a few seconds before uploading.")
            return
        }
        val effectiveTitle = _workoutSummary.value?.workoutName?.let { "$it - ${activeRoute.name}" }
            ?: _workoutProgress.value?.workout?.name?.let { "$it - ${activeRoute.name}" }
            ?: activeRoute.name
        _uiState.update {
            it.copy(
                isUploadingStrava = true,
                statusBannerMessage = "Uploading ${snapshot.size} GPS trackpoints to Strava API...",
                isStatusError = false
            )
        }
        viewModelScope.launch {
            try {
                val resultMsg = StravaSyncManager.uploadToStravaApi(
                    accessToken = cleanToken,
                    routeName = effectiveTitle,
                    trackPoints = snapshot
                )
                val isSuccess = resultMsg.startsWith("Uploaded to Strava")
                _uiState.update {
                    it.copy(
                        statusBannerMessage = resultMsg,
                        isStatusError = !isSuccess
                    )
                }
                if (isSuccess) {
                    onSuccess()
                }
            } finally {
                _uiState.update { it.copy(isUploadingStrava = false) }
            }
        }
    }

    fun toggleSensorMode() {
        val next = if (_uiState.value.sensorMode == "ANKLE") "WRIST" else "ANKLE"
        _uiState.update { it.copy(sensorMode = next) }
        sendControlMessageToWatch("SET_MODE:$next")
    }

    fun changeGear(delta: Int) {
        _uiState.update { it.copy(gear = (it.gear + delta).coerceIn(1, 12)) }
    }

    fun cycleCameraMode() {
        _uiState.update { current ->
            val nextCam = when (current.cameraMode) {
                "CHASE" -> "POV"
                "POV" -> "DRONE"
                "DRONE" -> "MAP"
                else -> "CHASE"
            }
            current.copy(cameraMode = nextCam)
        }
    }

    fun toggleDemoMode() {
        _uiState.update { current ->
            val nextState = if (current.connectionState == ConnectionState.DEMO_MODE) {
                if (lastWatchPacketElapsedMs > 0L && SystemClock.elapsedRealtime() - lastWatchPacketElapsedMs <= 3000L) {
                    ConnectionState.LIVE_WATCH
                } else {
                    ConnectionState.WAITING_FOR_WATCH
                }
            } else {
                ConnectionState.DEMO_MODE
            }
            current.copy(connectionState = nextState)
        }
    }

    fun setDemoEffort(effort: Float) {
        _uiState.update {
            it.copy(
                connectionState = ConnectionState.DEMO_MODE,
                demoSliderEffort = effort.coerceIn(0f, 130f)
            )
        }
    }

    private fun tickWorkoutSecond(wInt: Int, rInt: Int, bpm: Int) {
        val wp = _workoutProgress.value ?: return
        if (wp.isPaused || wp.isCompleted) return

        val workout = wp.workout
        val currentStep = wp.currentStep ?: return

        synchronized(workoutWattsHistory) {
            workoutWattsHistory.add(wInt)
        }
        synchronized(currentStepWattsSamples) {
            currentStepWattsSamples.add(wInt)
        }

        // Calculate step target watts with ramp interpolation and intensity bias
        val baseFrac = if (currentStep.targetPowerFractionHigh != null && currentStep.durationSeconds > 0) {
            val progressRatio = wp.stepElapsedSeconds.toFloat() / currentStep.durationSeconds.toFloat()
            currentStep.targetPowerFraction + (currentStep.targetPowerFractionHigh - currentStep.targetPowerFraction) * progressRatio
        } else {
            currentStep.targetPowerFraction
        }
        val biasedFrac = baseFrac * (1f + wp.intensityBiasPercent / 100f)
        val stepTargetWatts = (biasedFrac * physics.ftpWatts).roundToInt()
        val stepTargetRpm = currentStep.targetCadenceRpm ?: 90

        val currentComp = WorkoutEngine.evaluateStepCompliance(wInt, stepTargetWatts)
        val prompt = WorkoutCoachEngine.generateLiveCoachingCue(
            AthleteCoachTelemetry(
                currentWatts = wInt,
                targetWatts = stepTargetWatts,
                currentRpm = rInt,
                targetRpm = stepTargetRpm,
                currentBpm = bpm,
                ftpWatts = physics.ftpWatts.toInt(),
                stepRemainingSec = maxOf(0, currentStep.durationSeconds - (wp.stepElapsedSeconds + 1)),
                stepName = currentStep.name,
                slopeGradePercent = _uiState.value.slopeGradePercent,
                isDrafting = _uiState.value.isDrafting,
                maxHr = physics.maxHr.toInt()
            )
        )

        val nextStepElapsed = wp.stepElapsedSeconds + 1
        val nextTotalElapsed = wp.totalElapsedSeconds + 1
        val remainingStepSec = maxOf(0, currentStep.durationSeconds - nextStepElapsed)

        // Audio countdown pips on 3, 2, 1 seconds
        if (remainingStepSec in 1..3) {
            tonePlayer.playCountdownPip()
        }

        // Ramp Test exhaustion failure detection only during active ramp steps (never Warmup or Cooldown)
        var rampExhaustionTriggered = false
        val isRampWorkStep = workout.category == WorkoutType.RAMP_TEST &&
            wp.currentStepIndex in 1 until workout.steps.lastIndex
        if (isRampWorkStep) {
            if (rInt < 50 || (stepTargetWatts > 0 && wInt < (stepTargetWatts * 0.5f).roundToInt())) {
                rampFailureSecondsCount++
            } else {
                rampFailureSecondsCount = maxOf(0, rampFailureSecondsCount - 1)
            }
            if (rampFailureSecondsCount >= 5) {
                rampExhaustionTriggered = true
            }
        }

        // Step completion or Ramp exhaustion
        if (nextStepElapsed >= currentStep.durationSeconds || rampExhaustionTriggered) {
            val stepAvgWatts = synchronized(currentStepWattsSamples) {
                if (currentStepWattsSamples.isNotEmpty()) currentStepWattsSamples.average().toInt() else wInt
            }
            val meanStepBaseFrac = if (currentStep.targetPowerFractionHigh != null) {
                (currentStep.targetPowerFraction + currentStep.targetPowerFractionHigh) * 0.5f
            } else {
                currentStep.targetPowerFraction
            }
            val meanStepTargetWatts = (meanStepBaseFrac * (1f + wp.intensityBiasPercent / 100f) * physics.ftpWatts).roundToInt()
            val stepFinalComp = WorkoutEngine.evaluateStepCompliance(stepAvgWatts, meanStepTargetWatts)
            val starsEarned = WorkoutEngine.starsForCompliance(stepFinalComp)
            val updatedStars = wp.earnedStars + starsEarned
            synchronized(currentStepWattsSamples) {
                currentStepWattsSamples.clear()
            }
            rampFailureSecondsCount = 0

            val nextStepIndex = wp.currentStepIndex + 1
            if (!rampExhaustionTriggered && nextStepIndex < workout.steps.size) {
                // Transition to next interval step
                tonePlayer.playStepTransitionChime()
                val nextStep = workout.steps[nextStepIndex]
                val nextBaseFrac = nextStep.targetPowerFraction
                val nextBiasedFrac = nextBaseFrac * (1f + wp.intensityBiasPercent / 100f)
                val nextTargetWatts = (nextBiasedFrac * physics.ftpWatts).roundToInt()
                val nextTargetRpm = nextStep.targetCadenceRpm ?: 90

                _workoutProgress.value = wp.copy(
                    currentStepIndex = nextStepIndex,
                    stepElapsedSeconds = 0,
                    totalElapsedSeconds = nextTotalElapsed,
                    targetWatts = nextTargetWatts,
                    targetCadenceRpm = nextTargetRpm,
                    currentStepCompliancePercent = 100f,
                    earnedStars = updatedStars,
                    pacingPrompt = "ON TARGET"
                )

                sendWorkoutStepToWatch(
                    watts = nextTargetWatts,
                    rpm = nextTargetRpm,
                    remainingSec = nextStep.durationSeconds,
                    zone = nextStep.zone,
                    title = nextStep.name
                )
            } else {
                // Workout Finished!
                val attemptedMaxStars = ((wp.currentStepIndex + 1) * 3).coerceAtLeast(3)
                finishWorkout(
                    wp.copy(
                        earnedStars = updatedStars,
                        maxStarsPossible = attemptedMaxStars,
                        totalElapsedSeconds = nextTotalElapsed
                    )
                )
            }
        } else {
            // Normal 1-second progression
            _workoutProgress.value = wp.copy(
                stepElapsedSeconds = nextStepElapsed,
                totalElapsedSeconds = nextTotalElapsed,
                targetWatts = stepTargetWatts,
                targetCadenceRpm = stepTargetRpm,
                currentStepCompliancePercent = currentComp,
                pacingPrompt = prompt
            )

            // Update watch step periodically and during countdown
            if (remainingStepSec <= 5 || remainingStepSec % 2 == 0) {
                sendWorkoutStepToWatch(
                    watts = stepTargetWatts,
                    rpm = stepTargetRpm,
                    remainingSec = remainingStepSec,
                    zone = currentStep.zone,
                    title = currentStep.name
                )
            }
        }
    }

    private fun finishWorkout(finalProgress: WorkoutProgress) {
        val workout = finalProgress.workout
        val wattsList = synchronized(workoutWattsHistory) {
            val copy = ArrayList(workoutWattsHistory)
            workoutWattsHistory.clear()
            copy
        }
        synchronized(currentStepWattsSamples) {
            currentStepWattsSamples.clear()
        }
        val np = WorkoutEngine.computeNormalizedPower(wattsList)
        val ifVal = WorkoutEngine.computeIntensityFactor(np, physics.ftpWatts.toInt())
        val tss = WorkoutEngine.computeTss(finalProgress.totalElapsedSeconds, np, ifVal, physics.ftpWatts.toInt())

        val detectedFtp = if (workout.category == WorkoutType.RAMP_TEST &&
            finalProgress.currentStepIndex >= 1 &&
            wattsList.size >= 60
        ) {
            WorkoutEngine.calculateRampTestFtp(wattsList)
        } else {
            null
        }

        // Calculate time spent in each power zone
        val zoneTimes = mutableMapOf<Int, Int>()
        for (w in wattsList) {
            val z = CyclingPhysics.computePowerZone(w, physics.ftpWatts)
            zoneTimes[z] = (zoneTimes[z] ?: 0) + 1
        }

        val avgWatts = if (wattsList.isNotEmpty()) wattsList.average().toInt() else 0
        val maxWatts = wattsList.maxOrNull() ?: 0
        val maxStars = finalProgress.maxStarsPossible.coerceAtLeast(3)
        val complianceAvg = if (maxStars > 0) {
            (finalProgress.earnedStars.toFloat() / maxStars.toFloat()) * 100f
        } else {
            100f
        }

        val summary = WorkoutSummary(
            workoutName = workout.name,
            category = workout.category,
            totalTimeSeconds = finalProgress.totalElapsedSeconds,
            avgWatts = avgWatts,
            maxWatts = maxWatts,
            normalizedPowerWatts = np,
            intensityFactor = ifVal,
            tss = tss,
            timeInZones = zoneTimes,
            overallCompliancePercent = complianceAvg,
            totalStarsEarned = finalProgress.earnedStars,
            maxStarsPossible = maxStars,
            detectedFtpWatts = detectedFtp,
            previousFtpWatts = physics.ftpWatts.toInt()
        )

        _workoutSummary.value = summary
        _workoutProgress.value = finalProgress.copy(isCompleted = true)

        tonePlayer.playWorkoutCompletedFanfare(viewModelScope)

        sendControlMessageToWatch("END_WORKOUT")

        val debrief = WorkoutCoachEngine.generatePostRideDebrief(summary, _uiState.value.riderWeightKg)

        _uiState.update {
            it.copy(
                isWorkoutActive = false,
                isWorkoutPaused = false,
                isWorkoutSummaryModalOpen = true,
                isMapModalOpen = false,
                isStravaModalOpen = false,
                isUpdateModalOpen = false,
                isProfileModalOpen = false,
                isWorkoutModalOpen = false,
                isExitConfirmModalOpen = false,
                statusBannerMessage = "Workout Complete: ${summary.workoutName} (TSS $tss, NP ${np}W)",
                isStatusError = false,
                aiCoachDebrief = debrief
            )
        }
    }

    private fun sendWorkoutStepToWatch(watts: Int, rpm: Int, remainingSec: Int, zone: Int, title: String) {
        val safeTitle = title.replace("|", " ").replace(Regex("""[\r\n]+"""), " ").trim().take(40)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val appCtx = getApplication<Application>()
                val nodes = withTimeoutOrNull(3000L) {
                    Wearable.getNodeClient(appCtx).connectedNodes.await()
                }.orEmpty()
                val messageClient = Wearable.getMessageClient(appCtx)
                val payload = "WORKOUT_STEP:$watts|$rpm|$remainingSec|$zone|$safeTitle".toByteArray(Charsets.UTF_8)
                for (node in nodes) {
                    withTimeoutOrNull(3000L) {
                        messageClient.sendMessage(node.id, "/lazyfitbike/control", payload).await()
                    }
                }
            }
        }
    }

    private fun sendControlMessageToWatch(cmd: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val appCtx = getApplication<Application>()
                val nodes = withTimeoutOrNull(3000L) {
                    Wearable.getNodeClient(appCtx).connectedNodes.await()
                }.orEmpty()
                val messageClient = Wearable.getMessageClient(appCtx)
                val payload = cmd.toByteArray(Charsets.UTF_8)
                for (node in nodes) {
                    withTimeoutOrNull(3000L) {
                        messageClient.sendMessage(node.id, "/lazyfitbike/control", payload).await()
                    }
                }
            }
        }
    }

    fun startWorkout(workout: Workout) {
        if (workout.steps.isEmpty()) {
            reportStatusError("Cannot start empty workout.")
            return
        }
        synchronized(workoutWattsHistory) {
            workoutWattsHistory.clear()
        }
        synchronized(currentStepWattsSamples) {
            currentStepWattsSamples.clear()
        }
        rampFailureSecondsCount = 0
        workoutAccumulatorSec = 0f
        lastWorkoutTickSec = 0

        val firstStep = workout.steps.first()
        val targetW = (firstStep.targetPowerFraction * physics.ftpWatts).roundToInt()
        val targetR = firstStep.targetCadenceRpm ?: 90

        val progress = WorkoutProgress(
            workout = workout,
            currentStepIndex = 0,
            stepElapsedSeconds = 0,
            totalElapsedSeconds = 0,
            targetWatts = targetW,
            targetCadenceRpm = targetR,
            currentStepCompliancePercent = 100f,
            earnedStars = 0,
            maxStarsPossible = workout.steps.size * 3,
            intensityBiasPercent = 0,
            isPaused = false,
            isCompleted = false,
            pacingPrompt = "ON TARGET"
        )
        _workoutProgress.value = progress
        _workoutSummary.value = null

        _uiState.update {
            it.copy(
                isWorkoutModalOpen = false,
                isWorkoutSummaryModalOpen = false,
                isWorkoutActive = true,
                workoutName = workout.name,
                workoutTargetWatts = targetW,
                workoutTargetRpm = targetR,
                workoutStepRemainingSec = firstStep.durationSeconds,
                workoutStepIndex = 0,
                workoutTotalSteps = workout.steps.size,
                workoutStepName = firstStep.name,
                workoutCompliancePercent = 100f,
                workoutEarnedStars = 0,
                workoutPacingPrompt = "ON TARGET",
                workoutIntensityBiasPercent = 0,
                isWorkoutPaused = false,
                statusBannerMessage = "Started workout: ${workout.name}",
                isStatusError = false
            )
        }

        tonePlayer.playStepTransitionChime()

        sendWorkoutStepToWatch(
            watts = targetW,
            rpm = targetR,
            remainingSec = firstStep.durationSeconds,
            zone = firstStep.zone,
            title = firstStep.name
        )
    }

    fun pauseWorkout() {
        val wp = _workoutProgress.value ?: return
        _workoutProgress.value = wp.copy(isPaused = true)
        _uiState.update { it.copy(isWorkoutPaused = true) }
    }

    fun resumeWorkout() {
        val wp = _workoutProgress.value ?: return
        _workoutProgress.value = wp.copy(isPaused = false)
        _uiState.update { it.copy(isWorkoutPaused = false) }
    }

    fun skipWorkoutStep() {
        val wp = _workoutProgress.value ?: return
        if (wp.isCompleted) return
        val nextIndex = wp.currentStepIndex + 1
        val skippedRemaining = maxOf(0, (wp.currentStep?.durationSeconds ?: 0) - wp.stepElapsedSeconds)
        val adjustedTotalElapsed = wp.totalElapsedSeconds + skippedRemaining

        if (nextIndex < wp.workout.steps.size) {
            val nextStep = wp.workout.steps[nextIndex]
            val biasedFrac = nextStep.targetPowerFraction * (1f + wp.intensityBiasPercent / 100f)
            val targetW = (biasedFrac * physics.ftpWatts).roundToInt()
            val targetR = nextStep.targetCadenceRpm ?: 90

            synchronized(currentStepWattsSamples) {
                currentStepWattsSamples.clear()
            }
            rampFailureSecondsCount = 0

            _workoutProgress.value = wp.copy(
                currentStepIndex = nextIndex,
                stepElapsedSeconds = 0,
                totalElapsedSeconds = adjustedTotalElapsed,
                targetWatts = targetW,
                targetCadenceRpm = targetR,
                currentStepCompliancePercent = 100f,
                pacingPrompt = "ON TARGET"
            )
            tonePlayer.playStepTransitionChime()
            sendWorkoutStepToWatch(targetW, targetR, nextStep.durationSeconds, nextStep.zone, nextStep.name)
        } else {
            finishWorkout(wp.copy(totalElapsedSeconds = adjustedTotalElapsed))
        }
    }

    fun adjustWorkoutIntensity(deltaPercent: Int) {
        val wp = _workoutProgress.value ?: return
        val nextBias = (wp.intensityBiasPercent + deltaPercent).coerceIn(-50, 50)
        val currentStep = wp.currentStep
        val targetW = if (currentStep != null) {
            val baseFrac = if (currentStep.targetPowerFractionHigh != null && currentStep.durationSeconds > 0) {
                val progressRatio = wp.stepElapsedSeconds.toFloat() / currentStep.durationSeconds.toFloat()
                currentStep.targetPowerFraction + (currentStep.targetPowerFractionHigh - currentStep.targetPowerFraction) * progressRatio
            } else {
                currentStep.targetPowerFraction
            }
            val biasedFrac = baseFrac * (1f + nextBias / 100f)
            (biasedFrac * physics.ftpWatts).roundToInt()
        } else {
            wp.targetWatts
        }
        _workoutProgress.value = wp.copy(
            intensityBiasPercent = nextBias,
            targetWatts = targetW
        )
        _uiState.update {
            it.copy(
                workoutIntensityBiasPercent = nextBias,
                workoutTargetWatts = targetW
            )
        }
        if (currentStep != null) {
            sendWorkoutStepToWatch(
                watts = targetW,
                rpm = currentStep.targetCadenceRpm ?: 90,
                remainingSec = wp.stepRemainingSeconds,
                zone = currentStep.zone,
                title = currentStep.name
            )
        }
    }

    fun stopWorkout() {
        val wp = _workoutProgress.value
        val hasRecordedWatts = synchronized(workoutWattsHistory) { workoutWattsHistory.isNotEmpty() }
        if (wp != null && !wp.isCompleted && hasRecordedWatts) {
            val completedStepsStars = (wp.currentStepIndex * 3).coerceAtLeast(3)
            finishWorkout(wp.copy(maxStarsPossible = completedStepsStars))
            return
        }

        _workoutProgress.value = null
        synchronized(currentStepWattsSamples) {
            currentStepWattsSamples.clear()
        }
        synchronized(workoutWattsHistory) {
            workoutWattsHistory.clear()
        }
        rampFailureSecondsCount = 0

        _uiState.update {
            it.copy(
                isWorkoutActive = false,
                isWorkoutPaused = false,
                workoutName = "",
                workoutTargetWatts = 0,
                workoutTargetRpm = 0,
                workoutStepRemainingSec = 0,
                workoutStepIndex = 0,
                workoutTotalSteps = 0,
                workoutStepName = "",
                workoutCompliancePercent = 100f,
                workoutEarnedStars = 0,
                workoutPacingPrompt = "",
                workoutIntensityBiasPercent = 0
            )
        }
        sendControlMessageToWatch("END_WORKOUT")
    }

    fun loadZwoFromXml(xml: String): Boolean {
        val parsed = WorkoutEngine.parseZwoWorkout(xml)
        return if (parsed != null) {
            startWorkout(parsed)
            true
        } else {
            reportStatusError("Could not parse .ZWO file: check file format.")
            false
        }
    }

    fun applyNewFtpAndSync(newFtp: Int) {
        val safeFtp = newFtp.coerceIn(60, 550)
        saveRiderProfile(
            riderWeightKg = _uiState.value.riderWeightKg,
            bikeWeightKg = _uiState.value.bikeWeightKg,
            ftpWatts = safeFtp,
            restingHr = _uiState.value.restingHr,
            maxHr = _uiState.value.maxHr,
            riderAge = _uiState.value.riderAge
        )
        _uiState.update {
            it.copy(
                isWorkoutSummaryModalOpen = false,
                statusBannerMessage = "Updated FTP to $safeFtp W and synced to watch.",
                isStatusError = false
            )
        }
    }

    private fun resolveRealSummary(): WorkoutSummary? {
        _workoutSummary.value?.let { return it }
        val points = snapshotRecordedTrackPoints()
        if (points.isEmpty()) return null

        val wattsList = points.map { it.watts }
        val ftp = physics.ftpWatts.toInt()
        val np = WorkoutEngine.computeNormalizedPower(wattsList)
        val ifVal = WorkoutEngine.computeIntensityFactor(np, ftp)
        val totalSec = _uiState.value.elapsedSeconds.coerceAtLeast(points.size)
        val tss = WorkoutEngine.computeTss(totalSec, np, ifVal, ftp)
        val zoneTimes = mutableMapOf<Int, Int>()
        for (w in wattsList) {
            val z = CyclingPhysics.computePowerZone(w, physics.ftpWatts)
            zoneTimes[z] = (zoneTimes[z] ?: 0) + 1
        }
        return WorkoutSummary(
            workoutName = "Free Ride - ${activeRoute.name}",
            category = WorkoutType.CUSTOM,
            totalTimeSeconds = totalSec,
            avgWatts = if (wattsList.isNotEmpty()) wattsList.average().toInt() else 0,
            maxWatts = wattsList.maxOrNull() ?: 0,
            normalizedPowerWatts = np,
            intensityFactor = ifVal,
            tss = tss,
            timeInZones = zoneTimes,
            overallCompliancePercent = 100f,
            totalStarsEarned = 0,
            maxStarsPossible = 0,
            detectedFtpWatts = null,
            previousFtpWatts = ftp
        )
    }

    fun exportAndShareGoogleSheets(context: Context) {
        val summary = resolveRealSummary()
        if (summary == null) {
            reportStatusError("No ride telemetry recorded yet. Pedal for a few seconds before exporting.")
            return
        }
        val appCtx = context.applicationContext
        val routeName = activeRoute.name
        val weightKg = _uiState.value.riderWeightKg
        val distKm = _uiState.value.distanceKm
        val kcal = _uiState.value.caloriesKcal
        val avgR = _uiState.value.avgRpm
        val avgB = _uiState.value.avgBpm

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    GoogleSheetsSyncManager.writeCsvAndTsv(
                        context = appCtx,
                        summary = summary,
                        routeName = routeName,
                        riderWeightKg = weightKg,
                        distanceKm = distKm,
                        caloriesKcal = kcal,
                        avgRpm = avgR,
                        avgBpm = avgB
                    )
                }.getOrNull()
            }
            if (result == null) {
                reportStatusError("Failed to write telemetry CSV.")
                return@launch
            }
            val launched = GoogleSheetsSyncManager.launchShareSheetsCsv(context, result.first, routeName, result.second)
            if (launched) {
                _uiState.update {
                    it.copy(
                        statusBannerMessage = "Exported telemetry CSV and copied TSV row to clipboard.",
                        isStatusError = false
                    )
                }
            } else {
                reportStatusError("No app available to open telemetry CSV.")
            }
        }
    }

    fun exportAndShareCanvaStory(context: Context) {
        val summary = resolveRealSummary()
        if (summary == null) {
            reportStatusError("No ride telemetry recorded yet. Pedal for a few seconds before creating a Story Card.")
            return
        }
        val appCtx = context.applicationContext
        val routeName = activeRoute.name
        val routeRegion = activeRoute.region
        val waypoints = activeRoute.waypoints
        val weightKg = _uiState.value.riderWeightKg
        val distKm = _uiState.value.distanceKm
        val kcal = _uiState.value.caloriesKcal
        val avgR = _uiState.value.avgRpm
        val avgB = _uiState.value.avgBpm
        val isVerifiedWatch = _uiState.value.connectionState == ConnectionState.LIVE_WATCH

        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                CanvaShareCardGenerator.generateStoryCardFile(
                    context = appCtx,
                    summary = summary,
                    routeName = routeName,
                    routeRegion = routeRegion,
                    riderWeightKg = weightKg,
                    distanceKm = distKm,
                    caloriesKcal = kcal,
                    avgRpm = avgR,
                    avgBpm = avgB,
                    elevationWaypoints = waypoints,
                    isLiveWatchVerified = isVerifiedWatch
                )
            }
            if (file == null) {
                reportStatusError("Failed to generate Story Card image.")
                return@launch
            }
            val launched = CanvaShareCardGenerator.shareStoryCardFile(context, file, routeName)
            if (launched) {
                _uiState.update {
                    it.copy(
                        statusBannerMessage = "Created 1080x1920 Story Card and opened share sheet.",
                        isStatusError = false
                    )
                }
            } else {
                reportStatusError("No app available to share Story Card.")
            }
        }
    }

    fun backupRideToGoogleDrive(context: Context) {
        val snapshot = snapshotRecordedTrackPoints()
        if (snapshot.isEmpty()) {
            reportStatusError("No ride telemetry recorded yet. Pedal for a few seconds before backing up.")
            return
        }
        val effectiveTitle = _workoutSummary.value?.workoutName?.let { "$it - ${activeRoute.name}" }
            ?: _workoutProgress.value?.workout?.name?.let { "$it - ${activeRoute.name}" }
            ?: activeRoute.name
        val appCtx = context.applicationContext

        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val gpxXml = StravaSyncManager.buildStravaGpxXml(effectiveTitle, snapshot)
                    val ridesDir = File(appCtx.cacheDir, "rides").apply { mkdirs() }
                    val fileName = GoogleDriveSyncManager.buildBackupFileName("GPX", effectiveTitle, "gpx")
                    File(ridesDir, fileName).apply {
                        writeText(gpxXml, Charsets.UTF_8)
                    }
                }.getOrNull()
            }
            if (file == null) {
                reportStatusError("Failed to prepare Google Drive backup file.")
                return@launch
            }
            val success = GoogleDriveSyncManager.launchGoogleDriveBackup(
                context = context,
                file = file,
                mimeType = "application/gpx+xml"
            )
            if (success) {
                _uiState.update {
                    it.copy(
                        statusBannerMessage = "Backing up ${file.name} to Google Drive Vault.",
                        isStatusError = false
                    )
                }
            } else {
                reportStatusError("No app available to receive Drive backup.")
            }
        }
    }

    private fun buildSpectatorPacket(
        nowMs: Long,
        powerWatts: Int,
        heartRateBpm: Int,
        cadenceRpm: Int,
        speedKmh: Float,
        distanceKm: Float,
        slopeGradePercent: Float,
        normalizedPowerWatts: Int,
        powerZone: Int,
        hrZone: Int,
        caloriesKcal: Int,
        routeName: String,
        lat: Double,
        lon: Double,
        elevationMeters: Double,
        workoutActive: Boolean,
        workoutName: String,
        workoutStepName: String,
        workoutTargetWatts: Int,
        workoutRemainingSec: Int
    ) = SpectatorPacket(
        riderName = "LazyFit Cyclist",
        timestampMs = nowMs,
        powerWatts = powerWatts,
        heartRateBpm = heartRateBpm,
        cadenceRpm = cadenceRpm,
        speedKmh = speedKmh,
        distanceKm = distanceKm,
        slopeGradePercent = slopeGradePercent,
        normalizedPowerWatts = normalizedPowerWatts,
        powerZone = powerZone,
        hrZone = hrZone,
        caloriesKcal = caloriesKcal,
        routeName = routeName,
        lat = lat,
        lon = lon,
        elevationMeters = elevationMeters,
        workoutActive = workoutActive,
        workoutName = workoutName,
        workoutStepName = workoutStepName,
        workoutTargetWatts = workoutTargetWatts,
        workoutRemainingSec = workoutRemainingSec
    )

    private fun dispatchSpectatorPacket(
        endpoint: String,
        authToken: String,
        packet: SpectatorPacket,
        bypassThrottle: Boolean
    ) {
        TelemetryBroadcaster.broadcastAsync(
            scope = viewModelScope,
            spectatorEndpoint = endpoint,
            packet = packet,
            bypassThrottle = bypassThrottle,
            authToken = authToken,
            onCheerReceived = { cheerMsg ->
                tonePlayer.playStepTransitionChime()
                _uiState.update {
                    it.copy(statusBannerMessage = "Cheer: $cheerMsg", isStatusError = false)
                }
            },
            onDiagnostics = { result ->
                if (result.errorMessage == "Throttled") return@broadcastAsync
                _uiState.update { latest ->
                    if (latest.spectatorEndpointUrl != endpoint) {
                        latest
                    } else if (result.success) {
                        latest.copy(
                            isSpectatorConnected = true,
                            spectatorConnectionStatus = "Connected (HTTP ${result.httpCode})"
                        )
                    } else {
                        latest.copy(
                            isSpectatorConnected = false,
                            spectatorConnectionStatus = "Connection failed: ${result.errorMessage ?: "HTTP ${result.httpCode}"}"
                        )
                    }
                }
            }
        )
    }

    fun setSpectatorEndpointUrl(url: String, authToken: String = _uiState.value.spectatorAuthToken) {
        val raw = url.trim()
        val cleanToken = authToken.trim()
        val normalized = TelemetryBroadcaster.normalizeEndpointUrl(raw)
        if (raw.isNotEmpty() && normalized.isEmpty()) {
            _uiState.update {
                it.copy(
                    isSpectatorConnected = false,
                    spectatorConnectionStatus = "Invalid URL. Enter e.g. your-app.vercel.app",
                    statusBannerMessage = "Invalid Live Spectator URL",
                    isStatusError = true
                )
            }
            return
        }

        val appCtx = getApplication<Application>()
        appCtx.getSharedPreferences("lazyfitbike_rider_profile", Context.MODE_PRIVATE)
            .edit()
            .putString("spectatorEndpointUrl", normalized)
            .apply()
        appCtx.getSharedPreferences("lazyfitbike_secrets", Context.MODE_PRIVATE)
            .edit()
            .putString("spectatorAuthToken", cleanToken)
            .apply()

        val nowElapsedMs = SystemClock.elapsedRealtime()
        lastIdleSpectatorHeartbeatMs = nowElapsedMs
        _uiState.update {
            it.copy(
                spectatorEndpointUrl = normalized,
                spectatorAuthToken = cleanToken,
                isSpectatorConnected = null,
                spectatorConnectionStatus = if (normalized.isNotEmpty()) "Connecting to $normalized..." else "",
                statusBannerMessage = if (normalized.isNotEmpty()) "Live Spectator URL: $normalized" else "Spectator broadcast disabled",
                isStatusError = false
            )
        }

        if (normalized.isNotEmpty()) {
            val current = _uiState.value
            val packet = buildSpectatorPacket(
                nowMs = System.currentTimeMillis(),
                powerWatts = current.watts,
                heartRateBpm = current.bpm,
                cadenceRpm = current.rpm,
                speedKmh = current.speedKmh,
                distanceKm = current.distanceKm,
                slopeGradePercent = current.slopeGradePercent,
                normalizedPowerWatts = current.watts,
                powerZone = current.powerZone,
                hrZone = current.hrZone,
                caloriesKcal = current.caloriesKcal,
                routeName = current.activeRouteName,
                lat = current.currentLat,
                lon = current.currentLon,
                elevationMeters = current.currentEleMeters,
                workoutActive = current.isWorkoutActive,
                workoutName = current.workoutName,
                workoutStepName = current.workoutStepName,
                workoutTargetWatts = current.workoutTargetWatts,
                workoutRemainingSec = current.workoutStepRemainingSec
            )
            dispatchSpectatorPacket(normalized, cleanToken, packet, bypassThrottle = true)
        }
    }

    fun setGoogleMapsApiKey(apiKey: String) {
        val cleanKey = apiKey.trim()
        getApplication<Application>()
            .getSharedPreferences("lazyfitbike_secrets", Context.MODE_PRIVATE)
            .edit()
            .putString("googleMapsApiKey", cleanKey)
            .apply()
        GpsRouteEngine.googleMapsApiKey = cleanKey.ifBlank { null }
        _uiState.update {
            it.copy(
                googleMapsApiKey = cleanKey,
                statusBannerMessage = if (cleanKey.isNotEmpty()) {
                    "Google Maps Platform Routes v2 (Bicycle) + Real Elevation enabled."
                } else {
                    "Reverted to OSRM road routing."
                },
                isStatusError = false
            )
        }
    }

    private fun clearActiveLocationListener() {
        locationTimeoutJob?.cancel()
        locationTimeoutJob = null
        val listener = activeLocationListener
        val mgr = activeLocationManager
        if (listener != null && mgr != null) {
            runCatching { mgr.removeUpdates(listener) }
        }
        activeLocationListener = null
        activeLocationManager = null
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun centerMapOnMyLocation(context: Context) {
        val appCtx = context.applicationContext
        val hasFine = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            reportStatusError("Location permission required. Grant permission or tap any 2 points on the map.")
            return
        }

        clearActiveLocationListener()

        val locationManager = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val providers = listOf(
            "fused",
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )

        var bestLocation: Location? = null
        if (locationManager != null) {
            for (provider in providers) {
                val loc = runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
                if (loc != null && (bestLocation == null || loc.time > bestLocation.time)) {
                    bestLocation = loc
                }
            }
        }

        val gotHardwareFix = AtomicBoolean(false)
        if (bestLocation != null) {
            gotHardwareFix.set(true)
            applyDetectedUserLocation(bestLocation.latitude, bestLocation.longitude)
            return
        }

        _uiState.update {
            it.copy(statusBannerMessage = "Acquiring live GPS / Network location...", isStatusError = false)
        }

        if (locationManager != null) {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (gotHardwareFix.compareAndSet(false, true)) {
                        clearActiveLocationListener()
                        applyDetectedUserLocation(location.latitude, location.longitude)
                    }
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            activeLocationManager = locationManager
            activeLocationListener = listener

            for (prov in listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
                val enabled = runCatching { locationManager.isProviderEnabled(prov) }.getOrDefault(false)
                if (enabled) {
                    runCatching {
                        locationManager.requestLocationUpdates(
                            prov,
                            0L,
                            0f,
                            listener,
                            Looper.getMainLooper()
                        )
                    }
                }
            }

            locationTimeoutJob = viewModelScope.launch {
                delay(15_000L)
                if (!gotHardwareFix.get()) {
                    clearActiveLocationListener()
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            val ipLatLon = fetchIpFallbackLocation()
            if (ipLatLon != null && !gotHardwareFix.get()) {
                withContext(Dispatchers.Main) {
                    if (!gotHardwareFix.get()) {
                        applyDetectedUserLocation(ipLatLon.first, ipLatLon.second)
                    }
                }
            } else if (!gotHardwareFix.get()) {
                withContext(Dispatchers.Main) {
                    if (!gotHardwareFix.get()) {
                        reportStatusError("Enable Device Location (GPS) or tap any 2 points on the map.")
                    }
                }
            }
        }
    }

    private fun fetchIpFallbackLocation(): Pair<Double, Double>? {
        val urls = listOf("https://ipwho.is/", "https://get.geojs.io/v1/ip/geo.json")
        for (urlStr in urls) {
            val res = runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", "LazyFitBike-Android/${BuildConfig.VERSION_NAME}")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val json = org.json.JSONObject(body)
                        val lat = json.optString("latitude").toDoubleOrNull()
                        val lon = json.optString("longitude").toDoubleOrNull()
                        if (lat != null && lon != null &&
                            lat.isFinite() && lon.isFinite() &&
                            lat in -85.0511..85.0511 && lon in -180.0..180.0 &&
                            (lat != 0.0 || lon != 0.0)
                        ) {
                            Pair(lat, lon)
                        } else null
                    } else {
                        runCatching { conn.errorStream?.close() }
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun applyDetectedUserLocation(lat: Double, lon: Double) {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -85.0511..85.0511 || lon !in -180.0..180.0) {
            return
        }
        val hasRideInProgress = synchronized(recordedPoints) { recordedPoints.isNotEmpty() } ||
            _workoutProgress.value != null
        val statusMsg = String.format(
            Locale.US,
            "Located (%.4f, %.4f) as Start Pin. Tap any Destination on the map.",
            lat,
            lon
        )

        if (hasRideInProgress) {
            _uiState.update {
                it.copy(
                    mapCenterTriggerId = System.currentTimeMillis(),
                    mapCenterLat = lat,
                    mapCenterLon = lon,
                    statusBannerMessage = "Centered map at (%.4f, %.4f). Active ride preserved.".format(Locale.US, lat, lon),
                    isStatusError = false
                )
            }
            return
        }

        val starterRoute = GpsRouteEngine.buildRouteFromRawPoints(
            id = "custom_gps_${System.currentTimeMillis()}",
            name = "My GPS Location",
            region = String.format(Locale.US, "GPS (%.4f, %.4f)", lat, lon),
            rawPoints = listOf(
                Triple(lat, lon, 50.0),
                Triple((lat + 0.0022).coerceIn(-85.0, 85.0), ((lon + 0.0022 + 180.0) % 360.0) - 180.0, 54.0),
                Triple((lat + 0.0045).coerceIn(-85.0, 85.0), ((lon + 0.0045 + 180.0) % 360.0) - 180.0, 58.0)
            )
        )
        applyNewRoute(starterRoute, statusMsg)
        _uiState.update {
            it.copy(
                mapCenterTriggerId = System.currentTimeMillis(),
                mapCenterLat = lat,
                mapCenterLon = lon,
                statusBannerMessage = statusMsg,
                isStatusError = false
            )
        }
        customRouteJob?.cancel()
        customRouteJob = viewModelScope.launch {
            val roadStarter = GpsRouteEngine.fetchBestRoute(lat, lon, (lat + 0.005).coerceIn(-85.0, 85.0), lon)
            val stillIdle = synchronized(recordedPoints) { recordedPoints.isEmpty() } && _workoutProgress.value == null
            if (roadStarter != null && stillIdle && _uiState.value.activeRouteId == starterRoute.id) {
                val snapped = roadStarter.copy(
                    id = starterRoute.id,
                    name = "My GPS Location",
                    region = starterRoute.region
                )
                applyNewRoute(snapped, statusMsg)
            }
        }
    }

    fun startAiGeneratedWorkout(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) {
            reportStatusError("Enter a workout goal (e.g. '45 min sweet spot') first.")
            return
        }
        val workout = WorkoutCoachEngine.synthesizeWorkoutFromPrompt(trimmed, _uiState.value.ftpWatts)
        startWorkout(workout)
    }

    fun scheduleWorkoutInCalendar(context: Context, workout: Workout) {
        val success = GoogleCalendarSyncManager.launchCalendarScheduler(
            context = context,
            workout = workout,
            ftpWatts = _uiState.value.ftpWatts
        )
        if (success) {
            _uiState.update {
                it.copy(
                    statusBannerMessage = "Opened Google Calendar to schedule ${workout.name}.",
                    isStatusError = false
                )
            }
        } else {
            reportStatusError("No calendar app found to schedule workout.")
        }
    }

    override fun onCleared() {
        clearActiveLocationListener()
        customRouteJob?.cancel()
        tonePlayer.release()
        receiver.stop()
        super.onCleared()
    }
}
