package com.fitness.zwiftbike.wear

import android.content.Intent
import android.net.Uri
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Background WearableListenerService that handles control/ping messages and
 * serves as the single owner for incoming Bluetooth APK streams ("/lazyfitbike/watch_apk_update").
 */
class WearOtaListenerService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onMessageReceived(event: MessageEvent) {
        super.onMessageReceived(event)
        when (event.path) {
            "/lazyfitbike/ping", "/velopulse/ping" -> {
                val ver = WatchGithubUpdater.resolveInstalledVersion(this)
                val replyPayload = ver.toByteArray(Charsets.UTF_8)
                val client = Wearable.getMessageClient(this)
                client.sendMessage(event.sourceNodeId, "/lazyfitbike/pong", replyPayload)
            }
            "/lazyfitbike/control", "/velopulse/control" -> {
                val cmd = String(event.data, Charsets.UTF_8).trim()
                val intent = Intent(this, SensorWorkoutService::class.java).apply {
                    when {
                        cmd.equals("TOGGLE_MODE", ignoreCase = true) -> {
                            val next = if (SensorWorkoutService.state.value.mode == "ANKLE") "WRIST" else "ANKLE"
                            SensorWorkoutService.updateConfigFromListener(this@WearOtaListenerService, mode = next)
                            action = SensorWorkoutService.ACTION_SET_MODE
                            putExtra(SensorWorkoutService.EXTRA_MODE, next)
                        }
                        cmd.startsWith("SET_MODE:", ignoreCase = true) -> {
                            val next = cmd.substringAfter(":").trim().uppercase()
                            if (next != "ANKLE" && next != "WRIST") return
                            SensorWorkoutService.updateConfigFromListener(this@WearOtaListenerService, mode = next)
                            action = SensorWorkoutService.ACTION_SET_MODE
                            putExtra(SensorWorkoutService.EXTRA_MODE, next)
                        }
                        cmd.startsWith("SET_MAX_HR:", ignoreCase = true) -> {
                            val maxHr = (cmd.substringAfter(":").trim().toIntOrNull() ?: 190).coerceIn(130, 230)
                            SensorWorkoutService.updateConfigFromListener(this@WearOtaListenerService, maxHr = maxHr)
                            action = SensorWorkoutService.ACTION_SET_MAX_HR
                            putExtra(SensorWorkoutService.EXTRA_MAX_HR, maxHr)
                        }
                        cmd.startsWith("WORKOUT_STEP:", ignoreCase = true) -> {
                            val payload = cmd.substringAfter(":")
                            SensorWorkoutService.updateConfigFromListener(
                                this@WearOtaListenerService,
                                workoutPayload = payload
                            )
                            action = SensorWorkoutService.ACTION_SET_WORKOUT_STEP
                            putExtra(SensorWorkoutService.EXTRA_WORKOUT_PAYLOAD, payload)
                        }
                        cmd.equals("END_WORKOUT", ignoreCase = true) -> {
                            SensorWorkoutService.updateConfigFromListener(
                                this@WearOtaListenerService,
                                clearWorkout = true
                            )
                            action = SensorWorkoutService.ACTION_CLEAR_WORKOUT
                        }
                        else -> return
                    }
                }
                if (SensorWorkoutService.state.value.isActive) {
                    runCatching { startService(intent) }
                }
            }
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        super.onChannelOpened(channel)
        if (channel.path == WatchGithubUpdater.WATCH_APK_CHANNEL_PATH ||
            channel.path == WatchGithubUpdater.LEGACY_WATCH_APK_CHANNEL_PATH
        ) {
            val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
            val tmpFile = File(updatesDir, "LazyFitBike-watch-bt.apk.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            WatchGithubUpdater.pendingBtApkFile = null
            WatchGithubUpdater.statusFlow.value = "Receiving BT APK..."
            runCatching {
                val wakeIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(wakeIntent)
            }
            Wearable.getChannelClient(this)
                .receiveFile(channel, Uri.fromFile(tmpFile), false)
        }
    }

    override fun onInputClosed(
        channel: ChannelClient.Channel,
        closeReason: Int,
        appSpecificErrorCode: Int
    ) {
        super.onInputClosed(channel, closeReason, appSpecificErrorCode)
        if (channel.path == WatchGithubUpdater.WATCH_APK_CHANNEL_PATH ||
            channel.path == WatchGithubUpdater.LEGACY_WATCH_APK_CHANNEL_PATH
        ) {
            val client = Wearable.getChannelClient(this)
            runCatching { client.close(channel) }

            val updatesDir = File(cacheDir, "updates")
            val tmpFile = File(updatesDir, "LazyFitBike-watch-bt.apk.tmp")
            val readyFile = File(updatesDir, "LazyFitBike-watch-bt.apk")

            if (closeReason != ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL) {
                tmpFile.delete()
                WatchGithubUpdater.statusFlow.value = "BT transfer incomplete"
                return
            }

            serviceScope.launch {
                if (!WatchGithubUpdater.hasValidApkZipHeader(tmpFile)) {
                    tmpFile.delete()
                    WatchGithubUpdater.statusFlow.value = "BT APK corrupted"
                    return@launch
                }
                if (readyFile.exists()) readyFile.delete()
                if (!tmpFile.renameTo(readyFile)) {
                    tmpFile.copyTo(readyFile, overwrite = true)
                    tmpFile.delete()
                }
                WatchGithubUpdater.pendingBtApkFile = readyFile
                WatchGithubUpdater.statusFlow.value = "BT APK Ready: Install"
                val status = WatchGithubUpdater.promptInstallWatchApk(this@WearOtaListenerService, readyFile)
                WatchGithubUpdater.statusFlow.value = status
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
