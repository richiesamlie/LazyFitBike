package com.fitness.zwiftbike.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class WatchWorkoutState(
    val isActive: Boolean = false,
    val mode: String = "ANKLE", // "ANKLE" or "WRIST"
    val isSimulated: Boolean = false,
    val rpm: Float = 0f,
    val bpm: Int = 0,
    val maxHr: Int = 190,
    val hrStatus: String = "IDLE", // "IDLE", "NO PERM", "MEASURING", "OFF WRIST", or "LOCKED"
    val connectedNodes: Int = 0,
    val isWorkoutActive: Boolean = false,
    val targetWatts: Int = 0,
    val targetRpm: Int = 0,
    val stepRemainingSec: Int = 0,
    val workoutZone: Int = 1,
    val stepTitle: String = ""
)

/**
 * Foreground workout service keeping Galaxy Watch 4 sensors active at 10 Hz
 * even when the watch screen dims during an indoor cycling session.
 */
class SensorWorkoutService : Service(), SensorEventListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var transmitJob: Job? = null
    private var stopJob: Job? = null

    private lateinit var sensorManager: SensorManager
    private lateinit var telemetrySender: TelemetrySender
    private lateinit var hrTrackerManager: HeartRateTrackerManager
    private val cadenceEstimator = CadenceEstimator()
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockRenewMs: Long = 0L

    private val accelGravity = FloatArray(3)
    private var hasAccelGravity = false

    @Volatile
    private var latestHeartRateBpm: Int = 0
    @Volatile
    private var lastHrSource: String = ""
    @Volatile
    private var lastHrTimestampMs: Long = 0L
    private var simTick: Double = 0.0

    companion object {
        private const val CHANNEL_ID = "lazyfitbike_watch_workout"
        private const val NOTIFICATION_ID = 1001
        private const val WAKELOCK_DURATION_MS = 60 * 60 * 1000L
        private const val WAKELOCK_RENEW_MS = 45 * 60 * 1000L
        private const val HR_SOURCE_STALE_MS = 4_000L

        const val ACTION_START = "com.fitness.zwiftbike.wear.ACTION_START"
        const val ACTION_STOP = "com.fitness.zwiftbike.wear.ACTION_STOP"
        const val ACTION_TOGGLE_MODE = "com.fitness.zwiftbike.wear.ACTION_TOGGLE_MODE"
        const val ACTION_SET_MODE = "com.fitness.zwiftbike.wear.ACTION_SET_MODE"
        const val ACTION_SET_MAX_HR = "com.fitness.zwiftbike.wear.ACTION_SET_MAX_HR"
        const val ACTION_TOGGLE_SIM = "com.fitness.zwiftbike.wear.ACTION_TOGGLE_SIM"
        const val ACTION_REFRESH_SENSORS = "com.fitness.zwiftbike.wear.ACTION_REFRESH_SENSORS"
        const val ACTION_SET_WORKOUT_STEP = "com.fitness.zwiftbike.wear.ACTION_SET_WORKOUT_STEP"
        const val ACTION_CLEAR_WORKOUT = "com.fitness.zwiftbike.wear.ACTION_CLEAR_WORKOUT"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_MAX_HR = "extra_max_hr"
        const val EXTRA_WORKOUT_PAYLOAD = "extra_workout_payload"

        private val _state = MutableStateFlow(WatchWorkoutState())
        val state: StateFlow<WatchWorkoutState> = _state.asStateFlow()

        private fun hrPriority(source: String): Int = when (source) {
            "SDK" -> 3
            "HS" -> 2
            "SEN" -> 1
            else -> 0
        }

        fun updateConfigFromListener(
            context: Context,
            mode: String? = null,
            maxHr: Int? = null,
            workoutPayload: String? = null,
            clearWorkout: Boolean = false
        ) {
            if (maxHr != null) {
                val safeMaxHr = maxHr.coerceIn(130, 230)
                context.getSharedPreferences("lazyfitbike_watch_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putInt("maxHr", safeMaxHr)
                    .apply()
                _state.update { it.copy(maxHr = safeMaxHr) }
            }
            if (mode == "ANKLE" || mode == "WRIST") {
                _state.update { cur ->
                    cur.copy(
                        mode = mode,
                        rpm = if (mode == "WRIST" && !cur.isSimulated) 0f else cur.rpm
                    )
                }
            }
            if (workoutPayload != null) {
                val parts = workoutPayload.split("|")
                if (parts.size >= 4) {
                    val watts = (parts[0].toIntOrNull() ?: 0).coerceIn(0, 2500)
                    val rpm = (parts[1].toIntOrNull() ?: 0).coerceIn(0, 240)
                    val remainingSec = (parts[2].toIntOrNull() ?: 0).coerceAtLeast(0)
                    val zone = (parts[3].toIntOrNull() ?: 1).coerceIn(1, 5)
                    val title = if (parts.size >= 5) parts[4] else ""
                    _state.update { cur ->
                        cur.copy(
                            isWorkoutActive = true,
                            targetWatts = watts,
                            targetRpm = rpm,
                            stepRemainingSec = remainingSec,
                            workoutZone = zone,
                            stepTitle = title
                        )
                    }
                }
            }
            if (clearWorkout) {
                _state.update { cur ->
                    cur.copy(
                        isWorkoutActive = false,
                        targetWatts = 0,
                        targetRpm = 0,
                        stepRemainingSec = 0,
                        workoutZone = 1,
                        stepTitle = ""
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("lazyfitbike_watch_prefs", Context.MODE_PRIVATE).let {
            if (!it.contains("maxHr")) getSharedPreferences("velopulse_watch_prefs", Context.MODE_PRIVATE) else it
        }
        val savedMaxHr = prefs.getInt("maxHr", 190).coerceIn(130, 230)
        _state.update { it.copy(maxHr = savedMaxHr) }

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        telemetrySender = TelemetrySender(this)
        hrTrackerManager = HeartRateTrackerManager(
            context = this,
            onBpmDetected = { bpm, source ->
                val nowMs = SystemClock.elapsedRealtime()
                val currentPrio = hrPriority(lastHrSource)
                val incomingPrio = hrPriority(source)
                if (latestHeartRateBpm == 0 ||
                    incomingPrio >= currentPrio ||
                    (nowMs - lastHrTimestampMs) >= HR_SOURCE_STALE_MS
                ) {
                    latestHeartRateBpm = bpm
                    lastHrSource = source
                    lastHrTimestampMs = nowMs
                    _state.update { it.copy(bpm = bpm, hrStatus = "LOCKED") }
                }
            },
            onStatusUpdate = { status ->
                if (latestHeartRateBpm == 0 || status == "NO PERM" || status == "OFF WRIST") {
                    _state.update { it.copy(hrStatus = status) }
                }
            }
        )

        serviceScope.launch {
            telemetrySender.connectedNodeCount.collect { count ->
                _state.update { it.copy(connectedNodes = count) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startWorkout()
            ACTION_STOP -> stopWorkout()
            ACTION_REFRESH_SENSORS -> {
                if (_state.value.isActive) {
                    registerSensors()
                } else {
                    stopSelf()
                }
            }
            ACTION_TOGGLE_MODE -> {
                val nextMode = if (_state.value.mode == "ANKLE") "WRIST" else "ANKLE"
                applyModeChange(nextMode)
                if (!_state.value.isActive) stopSelf()
            }
            ACTION_SET_MODE -> {
                val targetMode = intent.getStringExtra(EXTRA_MODE)?.uppercase() ?: "ANKLE"
                if (targetMode == "ANKLE" || targetMode == "WRIST") {
                    applyModeChange(targetMode)
                }
                if (!_state.value.isActive) stopSelf()
            }
            ACTION_SET_MAX_HR -> {
                val nextMaxHr = (intent.getIntExtra(EXTRA_MAX_HR, 190)).coerceIn(130, 230)
                getSharedPreferences("lazyfitbike_watch_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putInt("maxHr", nextMaxHr)
                    .apply()
                _state.update { it.copy(maxHr = nextMaxHr) }
                if (!_state.value.isActive) stopSelf()
            }
            ACTION_TOGGLE_SIM -> {
                _state.update { cur -> cur.copy(isSimulated = !cur.isSimulated) }
                if (!_state.value.isActive) stopSelf()
            }
            ACTION_SET_WORKOUT_STEP -> {
                val payload = intent.getStringExtra(EXTRA_WORKOUT_PAYLOAD) ?: ""
                handleWorkoutStep(payload)
                if (!_state.value.isActive) stopSelf()
            }
            ACTION_CLEAR_WORKOUT -> {
                _state.update { cur ->
                    cur.copy(
                        isWorkoutActive = false,
                        targetWatts = 0,
                        targetRpm = 0,
                        stepRemainingSec = 0,
                        workoutZone = 1,
                        stepTitle = ""
                    )
                }
                if (!_state.value.isActive) stopSelf()
            }
            null -> {
                if (!_state.value.isActive) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleWorkoutStep(payload: String) {
        val parts = payload.split("|")
        if (parts.size < 4) return
        val watts = (parts[0].toIntOrNull() ?: 0).coerceIn(0, 2500)
        val rpm = (parts[1].toIntOrNull() ?: 0).coerceIn(0, 240)
        val remainingSec = (parts[2].toIntOrNull() ?: 0).coerceAtLeast(0)
        val zone = (parts[3].toIntOrNull() ?: 1).coerceIn(1, 5)
        val title = if (parts.size >= 5) parts[4] else ""

        _state.update { cur ->
            cur.copy(
                isWorkoutActive = true,
                targetWatts = watts,
                targetRpm = rpm,
                stepRemainingSec = remainingSec,
                workoutZone = zone,
                stepTitle = title
            )
        }

        // Haptic transition cue on 3 seconds remaining
        if (remainingSec == 3) {
            triggerTransitionHaptic()
        }
    }

    private fun triggerTransitionHaptic() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }

            if (vibrator != null && vibrator.hasVibrator()) {
                val pattern = longArrayOf(0, 150, 100, 150)
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            }
        }
    }

    private fun applyModeChange(nextMode: String) {
        cadenceEstimator.reset()
        hasAccelGravity = false
        _state.update { cur ->
            cur.copy(
                mode = nextMode,
                rpm = if (nextMode == "WRIST" && !cur.isSimulated) 0f else cur.rpm
            )
        }
        if (_state.value.isActive) {
            registerSensors()
        }
        serviceScope.launch {
            val snapshot = _state.value
            if (snapshot.isActive) {
                telemetrySender.sendTelemetry(
                    mode = nextMode,
                    rpm = snapshot.rpm,
                    bpm = snapshot.bpm,
                    timestampMs = System.currentTimeMillis()
                )
            } else {
                telemetrySender.sendControlMessage("MODE_SYNC:$nextMode")
            }
        }
    }

    private fun startWorkout() {
        stopJob?.cancel()
        stopJob = null
        if (_state.value.isActive) {
            registerSensors()
            return
        }
        createNotificationChannel()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("LazyFitBike Sensor Active")
            .setContentText("Streaming cadence and heart rate to phone")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .build()

        val foregroundStarted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrElse {
            runCatching {
                startForeground(NOTIFICATION_ID, notification)
                true
            }.getOrDefault(false)
        }

        if (!foregroundStarted) {
            releaseWakeLock()
            unregisterSensors()
            _state.update { it.copy(isActive = false, rpm = 0f, bpm = 0, hrStatus = "IDLE") }
            stopSelf()
            return
        }

        acquireWakeLock()
        registerSensors()
        _state.update { it.copy(isActive = true) }

        transmitJob?.cancel()
        transmitJob = serviceScope.launch {
            while (isActive && _state.value.isActive) {
                val nowElapsedMs = SystemClock.elapsedRealtime()
                if (nowElapsedMs - lastWakeLockRenewMs >= WAKELOCK_RENEW_MS) {
                    renewWakeLock()
                }
                val current = _state.value
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val nowMs = System.currentTimeMillis()

                val liveRpm: Float
                val liveBpm: Int

                if (current.isSimulated) {
                    simTick += 0.1
                    liveRpm = (86.0 + 6.0 * sin(simTick * 0.5)).toFloat()
                    liveBpm = (144.0 + 5.0 * sin(simTick * 0.25)).roundToInt()
                } else {
                    // Only compute gyroscope RPM in ANKLE mode; in WRIST mode keep RPM at 0f
                    liveRpm = if (current.mode == "ANKLE") {
                        cadenceEstimator.getCurrentRpm(nowNs)
                    } else {
                        0f
                    }
                    liveBpm = latestHeartRateBpm
                }

                val nextHrStatus = when {
                    current.isSimulated -> "SIM"
                    !HeartRateTrackerManager.hasHeartRatePermission(this@SensorWorkoutService) -> "NO PERM"
                    liveBpm > 0 -> "LOCKED"
                    else -> if (current.hrStatus == "OFF WRIST") "OFF WRIST" else "MEASURING"
                }

                _state.update { latest ->
                    latest.copy(rpm = liveRpm, bpm = liveBpm, hrStatus = nextHrStatus)
                }
                telemetrySender.sendTelemetry(
                    mode = current.mode,
                    rpm = liveRpm,
                    bpm = liveBpm,
                    timestampMs = nowMs
                )
                delay(100L) // 10 Hz stream
            }
        }
    }

    private fun stopWorkout() {
        val wasActive = _state.value.isActive
        transmitJob?.cancel()
        transmitJob = null
        unregisterSensors()
        releaseWakeLock()
        cadenceEstimator.reset()
        hasAccelGravity = false
        latestHeartRateBpm = 0
        lastHrSource = ""
        lastHrTimestampMs = 0L
        _state.update { it.copy(isActive = false, rpm = 0f, bpm = 0, hrStatus = "IDLE") }
        stopJob?.cancel()
        if (wasActive) {
            stopJob = serviceScope.launch {
                telemetrySender.sendControlMessage("WATCH_STOPPED")
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
        } else {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun registerSensors() {
        sensorManager.unregisterListener(this)
        hasAccelGravity = false
        if (_state.value.mode == "ANKLE") {
            val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro != null) {
                sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
            } else {
                val accel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
                    ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                if (accel != null) {
                    sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
                }
            }
        }
        hrTrackerManager.start()
    }

    private fun unregisterSensors() {
        sensorManager.unregisterListener(this)
        hrTrackerManager.stop()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        val nowRealtimeNs = SystemClock.elapsedRealtimeNanos()
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                if (_state.value.mode == "ANKLE") {
                    val wx = event.values.getOrElse(0) { 0f }
                    val wy = event.values.getOrElse(1) { 0f }
                    val wz = event.values.getOrElse(2) { 0f }
                    cadenceEstimator.onGyroSample(wx, wy, wz, nowRealtimeNs)
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (_state.value.mode == "ANKLE") {
                    val ax = event.values.getOrElse(0) { 0f }
                    val ay = event.values.getOrElse(1) { 0f }
                    val az = event.values.getOrElse(2) { 0f }
                    if (ax.isFinite() && ay.isFinite() && az.isFinite()) {
                        val dynMag = sqrt(ax * ax + ay * ay + az * az)
                        cadenceEstimator.onGyroSample(dynMag * 0.45f, 0f, 0f, nowRealtimeNs)
                    }
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (_state.value.mode == "ANKLE") {
                    val ax = event.values.getOrElse(0) { 0f }
                    val ay = event.values.getOrElse(1) { 0f }
                    val az = event.values.getOrElse(2) { 0f }
                    if (ax.isFinite() && ay.isFinite() && az.isFinite()) {
                        if (!hasAccelGravity) {
                            accelGravity[0] = ax
                            accelGravity[1] = ay
                            accelGravity[2] = az
                            hasAccelGravity = true
                        } else {
                            val alpha = 0.8f
                            accelGravity[0] = alpha * accelGravity[0] + (1f - alpha) * ax
                            accelGravity[1] = alpha * accelGravity[1] + (1f - alpha) * ay
                            accelGravity[2] = alpha * accelGravity[2] + (1f - alpha) * az
                        }
                        val lx = ax - accelGravity[0]
                        val ly = ay - accelGravity[1]
                        val lz = az - accelGravity[2]
                        val dynMag = sqrt(lx * lx + ly * ly + lz * lz)
                        cadenceEstimator.onGyroSample(dynMag * 0.45f, 0f, 0f, nowRealtimeNs)
                    }
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LazyFitBike::WatchSensorWakeLock"
        ).apply {
            acquire(WAKELOCK_DURATION_MS)
        }
        lastWakeLockRenewMs = SystemClock.elapsedRealtime()
    }

    private fun renewWakeLock() {
        runCatching {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.acquire(WAKELOCK_DURATION_MS)
                lastWakeLockRenewMs = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
        lastWakeLockRenewMs = 0L
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "LazyFitBike Watch Sensor",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        stopWorkout()
        telemetrySender.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
