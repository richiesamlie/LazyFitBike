package com.fitness.zwiftbike.wear

import android.content.Context
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale

/**
 * Transmits live Galaxy Watch 4 telemetry over:
 * 1. Google Play Services Wearable MessageClient ("/lazyfitbike/telemetry")
 * 2. Local Wi-Fi UDP broadcast fallback on port 45454 (when no Wearable node or at 1 Hz fallback)
 */
class TelemetrySender(context: Context) {
    private val appContext = context.applicationContext
    private val nodeClient = Wearable.getNodeClient(appContext)
    private val messageClient = Wearable.getMessageClient(appContext)

    private val _connectedNodeCount = MutableStateFlow(0)
    val connectedNodeCount: StateFlow<Int> = _connectedNodeCount.asStateFlow()

    private val socketLock = Any()
    private var udpSocket: DatagramSocket? = null
    @Volatile
    private var lastUdpFallbackMs: Long = 0L

    companion object {
        const val TELEMETRY_PATH = "/lazyfitbike/telemetry"
        const val CONTROL_PATH = "/lazyfitbike/control"
        const val UDP_PORT = 45454
        private const val IPC_TIMEOUT_MS = 800L
        private const val UDP_FALLBACK_INTERVAL_MS = 1000L
    }

    private fun sendUdpPacket(payloadBytes: ByteArray) {
        synchronized(socketLock) {
            val socket = udpSocket?.takeIf { !it.isClosed } ?: DatagramSocket().apply {
                broadcast = true
            }.also { udpSocket = it }
            val broadcastAddress = InetAddress.getByName("255.255.255.255")
            val packet = DatagramPacket(
                payloadBytes,
                payloadBytes.size,
                broadcastAddress,
                UDP_PORT
            )
            socket.send(packet)
        }
    }

    fun close() {
        synchronized(socketLock) {
            runCatching { udpSocket?.close() }
            udpSocket = null
        }
    }

    suspend fun sendControlMessage(command: String) {
        val payloadBytes = command.toByteArray(Charsets.UTF_8)
        val udpPayloadBytes = "v1|CTRL|$command".toByteArray(Charsets.UTF_8)
        withContext(Dispatchers.IO) {
            var hasNodes = false
            runCatching {
                val nodes = withTimeoutOrNull(IPC_TIMEOUT_MS) { nodeClient.connectedNodes.await() }
                if (nodes != null) {
                    _connectedNodeCount.value = nodes.size
                    hasNodes = nodes.isNotEmpty()
                    for (node in nodes) {
                        withTimeoutOrNull(IPC_TIMEOUT_MS) {
                            messageClient.sendMessage(node.id, CONTROL_PATH, payloadBytes).await()
                        }
                    }
                }
            }
            if (!hasNodes) {
                runCatching { sendUdpPacket(udpPayloadBytes) }
            }
        }
    }

    suspend fun sendTelemetry(mode: String, rpm: Float, bpm: Int, timestampMs: Long) {
        val safeRpm = if (rpm.isFinite()) rpm.coerceIn(0f, 240f) else 0f
        val safeBpm = bpm.coerceIn(0, 240)
        val formattedRpm = String.format(Locale.US, "%.1f", safeRpm)
        val payloadString = "v1|$mode|$formattedRpm|$safeBpm|$timestampMs"
        val payloadBytes = payloadString.toByteArray(Charsets.UTF_8)

        withContext(Dispatchers.IO) {
            var hasNodes = false
            // 1. Wearable Data Layer MessageClient
            val sent = runCatching {
                val nodes = withTimeoutOrNull(IPC_TIMEOUT_MS) { nodeClient.connectedNodes.await() }
                if (nodes != null) {
                    _connectedNodeCount.value = nodes.size
                    hasNodes = nodes.isNotEmpty()
                    for (node in nodes) {
                        withTimeoutOrNull(IPC_TIMEOUT_MS) {
                            messageClient.sendMessage(node.id, TELEMETRY_PATH, payloadBytes).await()
                        }
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (!sent) {
                _connectedNodeCount.value = 0
            }

            // 2. UDP Local Broadcast Fallback: full rate if disconnected, 1 Hz keepalive if connected
            val shouldSendUdp = !hasNodes || (timestampMs - lastUdpFallbackMs >= UDP_FALLBACK_INTERVAL_MS)
            if (shouldSendUdp) {
                lastUdpFallbackMs = timestampMs
                runCatching { sendUdpPacket(payloadBytes) }
            }
        }
    }
}
