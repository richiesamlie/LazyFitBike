package com.fitness.zwiftbike

import android.content.Context
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket

data class WatchTelemetryPacket(
    val mode: String,
    val rpm: Float,
    val bpm: Int,
    val timestampMs: Long
)

/**
 * Listens for live Galaxy Watch 4 packets via both:
 * 1. Google Play Services Wearable MessageClient ("/lazyfitbike/telemetry")
 * 2. Local UDP socket on port 45454
 */
class TelemetryReceiver(
    context: Context,
    private val onPacket: (WatchTelemetryPacket) -> Unit,
    private val onControl: (String) -> Unit = {}
) : MessageClient.OnMessageReceivedListener {

    private val appContext = context.applicationContext
    private var scope: CoroutineScope? = null
    private var udpJob: Job? = null
    private var udpSocket: DatagramSocket? = null

    companion object {
        const val TELEMETRY_PATH = "/lazyfitbike/telemetry"
        const val LEGACY_TELEMETRY_PATH = "/velopulse/telemetry"
        const val CONTROL_PATH = "/lazyfitbike/control"
        const val LEGACY_CONTROL_PATH = "/velopulse/control"
        const val UDP_PORT = 45454

        fun parsePayload(raw: String): WatchTelemetryPacket? {
            val parts = raw.trim().split("|")
            if (parts.size < 5 || parts[0] != "v1" || parts[1] == "CTRL") return null
            val mode = parts[1].trim().uppercase()
            if (mode != "ANKLE" && mode != "WRIST") return null
            val rpm = parts[2].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 220f) ?: return null
            val bpm = parts[3].toIntOrNull()?.takeIf { it in 0..240 } ?: return null
            val ts = parts[4].toLongOrNull()?.takeIf { it > 0L } ?: System.currentTimeMillis()
            return WatchTelemetryPacket(mode = mode, rpm = rpm, bpm = bpm, timestampMs = ts)
        }

        fun parseControlPayload(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.startsWith("v1|CTRL|")) {
                return trimmed.removePrefix("v1|CTRL|").trim().takeIf { it.isNotEmpty() }
            }
            return null
        }
    }

    fun start() {
        runCatching {
            Wearable.getMessageClient(appContext).addListener(this)
        }

        udpJob?.cancel()
        runCatching { udpSocket?.close() }
        val activeScope = scope?.takeIf { it.isActive } ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
            scope = it
        }
        udpJob = activeScope.launch {
            runCatching {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(UDP_PORT))
                }
                udpSocket = socket
                val buffer = ByteArray(256)
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val ctrl = parseControlPayload(text)
                    if (ctrl != null) {
                        onControl(ctrl)
                    } else {
                        parsePayload(text)?.let(onPacket)
                    }
                }
            }
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == TELEMETRY_PATH || event.path == LEGACY_TELEMETRY_PATH) {
            val text = String(event.data, Charsets.UTF_8)
            parsePayload(text)?.let(onPacket)
        } else if (event.path == CONTROL_PATH || event.path == LEGACY_CONTROL_PATH) {
            val cmd = String(event.data, Charsets.UTF_8).trim()
            if (cmd.isNotEmpty()) {
                onControl(cmd)
            }
        }
    }

    fun stop() {
        runCatching {
            Wearable.getMessageClient(appContext).removeListener(this)
        }
        runCatching {
            udpSocket?.close()
        }
        udpSocket = null
        udpJob?.cancel()
        udpJob = null
        scope?.cancel()
        scope = null
    }
}
