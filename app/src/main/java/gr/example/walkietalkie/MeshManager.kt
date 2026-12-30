package gr.example.walkietalkie

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Offline peer discovery and software audio relay.
 * Nearby P2P_CLUSTER supplies direct peer links; this class forwards audio
 * packets between those links to form an application-level, multi-hop mesh.
 */
class MeshManager(
    context: Context,
    private val audio: TalkEngine,
    private val onStatus: (String) -> Unit,
    private val onApprovalRequired: (deviceName: String, authenticationDigits: String, decide: (Boolean) -> Unit) -> Unit
) {
    companion object {
        private const val SERVICE_ID = "gr.example.walkietalkie.offgrid.mesh"
        private const val MAX_HOPS = 8
        private const val MAX_SEEN_PACKETS = 2_048
        private const val TALKER_TIMEOUT_MS = 2_500L
        private const val MAGIC = 0x57544D31 // WTM1
        private const val TYPE_AUDIO: Byte = 1
        private const val TYPE_CLAIM: Byte = 2
        private const val TYPE_RELEASE: Byte = 3
        private const val MAX_PACKET_BYTES = 2_048
    }

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("walkietalkie_mesh", Context.MODE_PRIVATE)
    @Volatile private var rogerBeepEnabled = preferences.getBoolean("roger_beep_enabled", true)
    private val client: ConnectionsClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { Nearby.getConnectionsClient(appContext) }
    private val nodeId: UUID = loadOrCreateNodeId()
    private val sequence = AtomicLong(0L)
    private val localEndpointName = buildEndpointName()

    private val connectedPeers = ConcurrentHashMap<String, String>()
    private val discoveredPeers = ConcurrentHashMap<String, String>()
    private val pendingConnections = ConcurrentHashMap.newKeySet<String>()
    private val seenPackets = object : LinkedHashMap<String, Long>(256, 0.75f, true) {}
    private val seenLock = Any()
    private val speakerLock = Any()

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile private var isLocalTalking: Boolean = false
    @Volatile private var activeSpeakerId: String? = null
    @Volatile private var activeSpeakerLastActivity: Long = 0L

    data class PeerRow(val name: String, val connected: Boolean)

    fun connectedPeerCount(): Int = connectedPeers.size

    fun peerDisplayRows(): List<PeerRow> {
        val snapshot = LinkedHashMap<String, Boolean>()
        discoveredPeers.values.forEach { snapshot[it] = false }
        connectedPeers.values.forEach { snapshot[it] = true }
        return snapshot.entries
            .map { PeerRow(it.key, it.value) }
            .sortedWith(compareByDescending<PeerRow> { it.connected }.thenBy { it.name.lowercase() })
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) return
            val raw = payload.asBytes() ?: return
            val packet = decodePacket(raw) ?: return
            val packetKey = packet.key()
            if (!rememberPacket(packetKey)) return

            val shouldRelay = when (packet.type) {
                TYPE_CLAIM -> {
                    handleRemoteClaim(packet.originId)
                    true
                }
                TYPE_RELEASE -> {
                    handleRemoteRelease(packet.originId)
                    true
                }
                TYPE_AUDIO -> {
                    val accepted = acceptAudioFrom(packet.originId)
                    if (accepted) audio.playMeshAudioFrame(packet.payload)
                    accepted
                }
                else -> false
            }

            if (shouldRelay && packet.hopsRemaining > 0) {
                val forwarded = packet.copy(hopsRemaining = packet.hopsRemaining - 1)
                broadcast(forwarded.encode(), exceptEndpointId = endpointId)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Audio frames are small BYTES payloads. No progress UI is needed.
        }
    }

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            if (!isRunning) {
                client.rejectConnection(endpointId)
                return
            }
            discoveredPeers[endpointId] = connectionInfo.endpointName
            // Verify every new Nearby connection. Its authentication token is session-specific;
            // silently reusing a previous approval would skip the SDK's recommended authentication.
            onApprovalRequired(connectionInfo.endpointName, connectionInfo.authenticationDigits) { approved ->
                if (approved && isRunning) {
                    acceptPeer(endpointId, connectionInfo.endpointName)
                } else {
                    client.rejectConnection(endpointId)
                    pendingConnections.remove(endpointId)
                    postStatus("Η σύνδεση με ${connectionInfo.endpointName} απορρίφθηκε.")
                }
            }
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            pendingConnections.remove(endpointId)
            if (resolution.status.isSuccess) {
                val name = discoveredPeers[endpointId] ?: "WalkieTalkie"
                connectedPeers[endpointId] = name
                postStatus(meshStatus("Συνδέθηκε: $name"))
            } else {
                postStatus("Η σύνδεση με ${discoveredPeers[endpointId] ?: "συσκευή"} απέτυχε (κωδικός ${resolution.status.statusCode}).")
            }
        }

        override fun onDisconnected(endpointId: String) {
            val name = connectedPeers.remove(endpointId) ?: discoveredPeers[endpointId] ?: "συσκευή"
            pendingConnections.remove(endpointId)
            postStatus(meshStatus("Αποσυνδέθηκε: $name"))
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (!isRunning) return
            discoveredPeers[endpointId] = info.endpointName
            postStatus(meshStatus("Εντοπίστηκε: ${info.endpointName}"))

            // Use a deterministic initiator to prevent both peers racing to connect.
            if (localEndpointName < info.endpointName &&
                !connectedPeers.containsKey(endpointId) &&
                pendingConnections.add(endpointId)
            ) {
                client.requestConnection(localEndpointName, endpointId, connectionCallback)
                    .addOnFailureListener { error ->
                        pendingConnections.remove(endpointId)
                        postStatus("Δεν έγινε σύνδεση με ${info.endpointName}: ${friendlyError(error)}")
                    }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            discoveredPeers.remove(endpointId)
            pendingConnections.remove(endpointId)
            postStatus(meshStatus("Μία συσκευή έφυγε από την εμβέλεια."))
        }
    }

    private fun acceptPeer(endpointId: String, deviceName: String) {
        client.acceptConnection(endpointId, payloadCallback)
            .addOnFailureListener { error ->
                pendingConnections.remove(endpointId)
                postStatus("Αποτυχία αποδοχής $deviceName: ${friendlyError(error)}")
            }
    }

    private fun loadOrCreateNodeId(): UUID {
        val existing = preferences.getString("node_id", null)
        val parsed = existing?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (parsed != null) return parsed
        val created = UUID.randomUUID()
        preferences.edit().putString("node_id", created.toString()).apply()
        return created
    }

    fun start() {
        if (isRunning) {
            postStatus(meshStatus("Η αναζήτηση OFF-GRID MESH είναι ήδη ενεργή."))
            return
        }

        val bluetoothEnabled = runCatching {
            val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
            manager.adapter?.isEnabled == true
        }.getOrDefault(false)
        val wifiEnabled = runCatching {
            val manager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            manager.isWifiEnabled
        }.getOrDefault(false)

        if (!bluetoothEnabled && !wifiEnabled) {
            postStatus("Ενεργοποίησε χειροκίνητα Bluetooth ή Wi‑Fi από τις Ρυθμίσεις Android και ξαναδοκίμασε.")
            return
        }

        try {
            audio.prepareMeshAudio()
        } catch (error: Exception) {
            postStatus("Δεν ξεκίνησε το σύστημα ήχου: ${friendlyError(error)}")
            return
        }

        try {
            // Resolve the Google Play services client only when the user starts mesh mode,
            // so devices without compatible Play services can still open the legacy UI.
            client
        } catch (error: Exception) {
            audio.stopMeshAudio()
            postStatus("Το OFF-GRID MESH χρειάζεται συμβατά Google Play Services: ${friendlyError(error)}")
            return
        }

        isRunning = true
        val strategy = Strategy.P2P_CLUSTER
        val advertisingOptions = AdvertisingOptions.Builder().setStrategy(strategy).build()
        val discoveryOptions = DiscoveryOptions.Builder().setStrategy(strategy).build()

        client.startAdvertising(localEndpointName, SERVICE_ID, connectionCallback, advertisingOptions)
            .addOnSuccessListener {
                postStatus(meshStatus("Εκπέμπω παρουσία. Αναζητώ κοντινά κινητά…"))
            }
            .addOnFailureListener { error ->
                postStatus("Δεν ξεκίνησε το advertising: ${friendlyError(error)}")
                stop()
            }

        client.startDiscovery(SERVICE_ID, discoveryCallback, discoveryOptions)
            .addOnSuccessListener {
                postStatus(meshStatus("Αναζήτηση και αυτόματη σύνδεση ενεργή."))
            }
            .addOnFailureListener { error ->
                postStatus("Δεν ξεκίνησε το discovery: ${friendlyError(error)}")
                stop()
            }
    }

    fun startTalking(): Boolean {
        if (!isRunning) {
            postStatus("Ενεργοποίησε πρώτα το OFF-GRID MESH.")
            return false
        }
        if (connectedPeers.isEmpty()) {
            postStatus(meshStatus("Δεν έχει συνδεθεί άλλο κινητό ακόμη. Περίμενε να εντοπιστεί συσκευή."))
            return false
        }

        val now = SystemClock.elapsedRealtime()
        synchronized(speakerLock) {
            val current = activeSpeakerId
            if (current != null && current != nodeId.toString() && now - activeSpeakerLastActivity <= TALKER_TIMEOUT_MS) {
                postStatus("Το κανάλι χρησιμοποιείται από άλλο κινητό. Περίμενε να τελειώσει.")
                return false
            }
            activeSpeakerId = nodeId.toString()
            activeSpeakerLastActivity = now
            isLocalTalking = true
        }

        sendControl(TYPE_CLAIM)
        postStatus(meshStatus("Εκπομπή φωνής…"))
        audio.startTalking { data, length ->
            if (isRunning && isLocalTalking && length > 0) {
                val bytes = if (length == data.size) data else data.copyOf(length)
                sendAudio(bytes)
            }
        }
        return true
    }

    fun setRogerBeepEnabled(enabled: Boolean) {
        rogerBeepEnabled = enabled
        preferences.edit().putBoolean("roger_beep_enabled", enabled).apply()
    }

    fun stopTalking() {
        val wasTalking = isLocalTalking
        isLocalTalking = false
        if (wasTalking) {
            audio.stopTalking()
            // Send the tone while this node still owns the talk slot, before RELEASE.
            if (rogerBeepEnabled && isRunning) {
                RogerBeep.createFrames().forEach(::sendAudio)
            }
            sendControl(TYPE_RELEASE)
            synchronized(speakerLock) {
                if (activeSpeakerId == nodeId.toString()) activeSpeakerId = null
                activeSpeakerLastActivity = 0L
            }
            if (isRunning) postStatus(meshStatus("Έτοιμο για ομιλία."))
        }
    }

    fun stop() {
        if (!isRunning) return
        stopTalking()
        isRunning = false
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
        connectedPeers.clear()
        discoveredPeers.clear()
        pendingConnections.clear()
        synchronized(speakerLock) {
            activeSpeakerId = null
            activeSpeakerLastActivity = 0L
        }
        audio.stopMeshAudio()
        postStatus("OFF-GRID MESH απενεργοποιήθηκε.")
    }

    fun close() {
        stop()
    }

    private fun sendAudio(frame: ByteArray) {
        val packet = MeshPacket(TYPE_AUDIO, nodeId, sequence.incrementAndGet(), MAX_HOPS, frame)
        rememberPacket(packet.key())
        synchronized(speakerLock) {
            if (activeSpeakerId == nodeId.toString()) activeSpeakerLastActivity = SystemClock.elapsedRealtime()
        }
        broadcast(packet.encode())
    }

    private fun sendControl(type: Byte) {
        val packet = MeshPacket(type, nodeId, sequence.incrementAndGet(), MAX_HOPS, ByteArray(0))
        rememberPacket(packet.key())
        broadcast(packet.encode())
    }

    private fun broadcast(bytes: ByteArray, exceptEndpointId: String? = null) {
        if (!isRunning || bytes.size > MAX_PACKET_BYTES) return
        val destinations = connectedPeers.keys.filter { it != exceptEndpointId }
        if (destinations.isEmpty()) return
        runCatching { client.sendPayload(destinations, Payload.fromBytes(bytes)) }
            .onFailure { error -> postStatus("Σφάλμα αποστολής στο mesh: ${friendlyError(error)}") }
    }

    private fun handleRemoteClaim(origin: UUID) {
        val originId = origin.toString()
        val now = SystemClock.elapsedRealtime()
        var stopLocal = false
        synchronized(speakerLock) {
            val current = activeSpeakerId
            val expired = current != null && now - activeSpeakerLastActivity > TALKER_TIMEOUT_MS
            if (current == null || expired || current == originId || originId < current) {
                stopLocal = current == nodeId.toString() && originId != current
                activeSpeakerId = originId
                activeSpeakerLastActivity = now
            }
        }
        if (stopLocal) {
            isLocalTalking = false
            audio.stopTalking()
            postStatus("Προτεραιότητα σε άλλο κινητό. Η δική σου εκπομπή σταμάτησε.")
        }
    }

    private fun handleRemoteRelease(origin: UUID) {
        synchronized(speakerLock) {
            if (activeSpeakerId == origin.toString()) {
                activeSpeakerId = null
                activeSpeakerLastActivity = 0L
            }
        }
    }

    private fun acceptAudioFrom(origin: UUID): Boolean {
        val originId = origin.toString()
        val now = SystemClock.elapsedRealtime()
        synchronized(speakerLock) {
            val current = activeSpeakerId
            val expired = current != null && now - activeSpeakerLastActivity > TALKER_TIMEOUT_MS
            if (current != null && current != originId && !expired) return false
            activeSpeakerId = originId
            activeSpeakerLastActivity = now
            return true
        }
    }

    private fun rememberPacket(key: String): Boolean = synchronized(seenLock) {
        if (seenPackets.containsKey(key)) return@synchronized false
        seenPackets[key] = SystemClock.elapsedRealtime()
        while (seenPackets.size > MAX_SEEN_PACKETS) {
            val oldest = seenPackets.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
        true
    }

    private fun meshStatus(message: String): String {
        val peers = connectedPeers.values.sorted()
        val peerText = if (peers.isEmpty()) "κανένα ακόμη" else peers.joinToString(", ")
        return "MESH ${if (isRunning) "ON" else "OFF"} · ${connectedPeers.size} συνδέσεις · $peerText\n$message"
    }

    private fun buildEndpointName(): String {
        val model = Build.MODEL.orEmpty().replace(Regex("[^A-Za-z0-9._-]"), "").take(12).ifBlank { "Android" }
        return "$model-${nodeId.toString().take(6)}"
    }

    private fun postStatus(message: String) = onStatus(message)

    private fun friendlyError(error: Throwable): String =
        error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    private data class MeshPacket(
        val type: Byte,
        val originId: UUID,
        val sequence: Long,
        val hopsRemaining: Int,
        val payload: ByteArray
    ) {
        fun key(): String = "${originId}:$sequence"

        fun encode(): ByteArray {
            val bytes = ByteArrayOutputStream(30 + payload.size)
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.writeByte(type.toInt())
                output.writeLong(originId.mostSignificantBits)
                output.writeLong(originId.leastSignificantBits)
                output.writeLong(sequence)
                output.writeByte(hopsRemaining)
                output.write(payload)
            }
            return bytes.toByteArray()
        }
    }

    private fun decodePacket(bytes: ByteArray): MeshPacket? {
        if (bytes.size !in 30..MAX_PACKET_BYTES) return null
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != MAGIC) return null
                val type = input.readByte()
                if (type !in setOf(TYPE_AUDIO, TYPE_CLAIM, TYPE_RELEASE)) return null
                val origin = UUID(input.readLong(), input.readLong())
                val seq = input.readLong()
                val hops = input.readUnsignedByte()
                if (hops > MAX_HOPS) return null
                val payload = ByteArray(input.available())
                input.readFully(payload)
                if (type == TYPE_AUDIO && payload.isEmpty()) return null
                if (type != TYPE_AUDIO && payload.isNotEmpty()) return null
                MeshPacket(type, origin, seq, hops, payload)
            }
        } catch (_: Exception) {
            null
        }
    }
}
