package gr.example.walkietalkie

import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/** A currently available output route that can be used for two-way communication. */
data class AudioRouteChoice(
    val id: Int,
    val label: String,
    val type: Int
)

/**
 * Transport/audio engine for a simple one-to-one push-to-talk session.
 * Wire format: [4-byte big-endian payload length][raw PCM payload].
 */
class TalkEngine(
    private val context: Context,
    private val onStatus: (String) -> Unit
) {
    companion object {
        const val WIFI_PORT = 8988
        private const val SAMPLE_RATE = 8_000
        private const val FRAME_BYTES = 320 // 20 ms, 8 kHz, mono, 16-bit PCM
        private const val MAX_FRAME_BYTES = 4_096
        private val SERVICE_UUID: UUID = UUID.fromString("e17a1b50-8b6a-4f90-9d6f-6a5e0e9c2c01")
        private const val SERVICE_NAME = "WalkieTalkieAudio"
    }

    private val workers = Executors.newCachedThreadPool()
    private val playbackExecutor = Executors.newSingleThreadExecutor()
    private val sendLock = Any()
    private val connectionLock = Any()
    private val connectionGeneration = AtomicLong(0L)

    @Volatile private var connected = false
    @Volatile private var meshAudioActive = false
    @Volatile private var meshAudioGeneration = 0L
    @Volatile private var talking = false
    @Volatile private var activeRecord: AudioRecord? = null

    @Volatile private var activeConnection: Closeable? = null
    @Volatile private var wifiServer: ServerSocket? = null
    @Volatile private var bluetoothServer: Closeable? = null
    @Volatile private var dataInput: DataInputStream? = null
    @Volatile private var dataOutput: DataOutputStream? = null
    @Volatile private var playbackTrack: AudioTrack? = null

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val preferences = context.getSharedPreferences("walkietalkie_mesh", Context.MODE_PRIVATE)
    @Volatile private var rogerBeepEnabled = preferences.getBoolean("roger_beep_enabled", true)
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerphoneState: Boolean = false
    private var previousBluetoothScoState: Boolean = false
    private var bluetoothScoStarted: Boolean = false
    private var audioRouteInitialized: Boolean = false
    @Volatile private var audioRouteDescription: String = "μη επιλεγμένη"
    @Volatile private var sentFrames: Long = 0
    @Volatile private var receivedFrames: Long = 0

    fun isConnected(): Boolean = connected
    fun audioRouteLabel(): String = audioRouteDescription

    fun setRogerBeepEnabled(enabled: Boolean) {
        rogerBeepEnabled = enabled
        preferences.edit().putBoolean("roger_beep_enabled", enabled).apply()
    }

    fun startWifiServer() {
        disconnect()
        val generation = connectionGeneration.get()
        workers.execute {
            var server: ServerSocket? = null
            try {
                val listeningSocket = ServerSocket()
                server = listeningSocket
                listeningSocket.reuseAddress = true
                listeningSocket.bind(InetSocketAddress(WIFI_PORT))
                synchronized(connectionLock) {
                    if (generation != connectionGeneration.get()) {
                        runCatching { listeningSocket.close() }
                        return@execute
                    }
                    wifiServer = listeningSocket
                }
                val ip = localIpv4Address() ?: "άγνωστη IP"
                postStatus("Wi‑Fi: αναμονή σύνδεσης στη διεύθυνση $ip:$WIFI_PORT")
                val peer = listeningSocket.accept()
                peer.tcpNoDelay = true
                wifiServer = null
                runCatching { listeningSocket.close() }
                attachConnection(peer, peer.getInputStream(), peer.getOutputStream(), "Wi‑Fi", generation)
            } catch (e: Exception) {
                if (generation == connectionGeneration.get()) {
                    postStatus("Wi‑Fi server: ${friendlyError(e)}")
                }
            } finally {
                runCatching { server?.close() }
                if (wifiServer === server) wifiServer = null
            }
        }
    }

    fun connectWifi(host: String) {
        disconnect()
        val generation = connectionGeneration.get()
        workers.execute {
            try {
                val peer = Socket()
                peer.tcpNoDelay = true
                peer.connect(InetSocketAddress(host.trim(), WIFI_PORT), 12_000)
                attachConnection(peer, peer.getInputStream(), peer.getOutputStream(), "Wi‑Fi", generation)
            } catch (e: Exception) {
                if (generation == connectionGeneration.get()) {
                    postStatus("Αποτυχία σύνδεσης Wi‑Fi: ${friendlyError(e)}")
                }
            }
        }
    }

    fun startBluetoothServer() {
        disconnect()
        val generation = connectionGeneration.get()
        postStatus("Bluetooth: προετοιμασία server...")
        workers.execute {
            var server: android.bluetooth.BluetoothServerSocket? = null
            try {
                val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter = manager.adapter ?: throw IOException("Δεν υπάρχει Bluetooth στη συσκευή")
                if (!adapter.isEnabled) throw IOException("Ενεργοποίησε πρώτα το Bluetooth")

                val listeningSocket = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                server = listeningSocket
                synchronized(connectionLock) {
                    if (generation != connectionGeneration.get()) {
                        runCatching { listeningSocket.close() }
                        return@execute
                    }
                    bluetoothServer = listeningSocket
                }
                postStatus("Bluetooth: αναμονή σύνδεσης από συζευγμένο κινητό")
                val peer = listeningSocket.accept()
                bluetoothServer = null
                runCatching { listeningSocket.close() }
                attachConnection(peer, peer.inputStream, peer.outputStream, "Bluetooth Classic", generation)
            } catch (e: Exception) {
                // Always report failures, including errors raised before the socket is created
                // or while attaching the accepted connection.
                if (generation == connectionGeneration.get()) {
                    postStatus("Bluetooth server: ${friendlyError(e)}")
                }
            } finally {
                runCatching { server?.close() }
                if (bluetoothServer === server) bluetoothServer = null
            }
        }
    }

    fun connectBluetooth(macAddress: String) {
        disconnect()
        val generation = connectionGeneration.get()
        postStatus("Bluetooth: σύνδεση με $macAddress...")
        workers.execute {
            try {
                val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter = manager.adapter ?: throw IOException("Δεν υπάρχει Bluetooth στη συσκευή")
                if (!adapter.isEnabled) throw IOException("Ενεργοποίησε πρώτα το Bluetooth")
                val device = adapter.getRemoteDevice(macAddress.trim())
                val peer = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                peer.connect()
                attachConnection(peer, peer.inputStream, peer.outputStream, "Bluetooth Classic", generation)
            } catch (e: Exception) {
                if (generation == connectionGeneration.get()) {
                    postStatus("Αποτυχία σύνδεσης Bluetooth: ${friendlyError(e)}")
                }
            }
        }
    }

    private fun attachConnection(
        owner: Closeable,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        transportName: String,
        generation: Long
    ) {
        try {
            synchronized(connectionLock) {
                if (generation != connectionGeneration.get() || Thread.currentThread().isInterrupted) {
                    runCatching { owner.close() }
                    return
                }
                activeConnection = owner
                dataInput = DataInputStream(BufferedInputStream(input))
                dataOutput = DataOutputStream(BufferedOutputStream(output))
                sentFrames = 0
                receivedFrames = 0
                audioRouteDescription = configureAudioRoute()
                createPlaybackTrack()
                connected = true
                postStatus("Συνδέθηκε μέσω $transportName. Έξοδος ήχου: $audioRouteDescription. Κράτησε πατημένο το κουμπί για ομιλία.")
            }
            workers.execute { receiveLoop() }
        } catch (e: Exception) {
            synchronized(connectionLock) {
                if (generation == connectionGeneration.get()) {
                    connected = false
                    runCatching { dataInput?.close() }
                    runCatching { dataOutput?.close() }
                    runCatching { owner.close() }
                    dataInput = null
                    dataOutput = null
                    activeConnection = null
                    playbackTrack?.let { runCatching { it.release() } }
                    playbackTrack = null
                    restoreAudioRoute()
                } else {
                    runCatching { owner.close() }
                }
            }
            throw e
        }
    }

    /**
     * Prefer a Bluetooth headset for two-way voice communication.
     * Android 12+ exposes communication devices through setCommunicationDevice().
     * Android 8-11 use the legacy Bluetooth SCO route (HFP).
     */
    @Suppress("DEPRECATION")
    private fun configureAudioRoute(): String {
        // Save the pre-call audio state only once. Re-selecting a route must not
        // overwrite the original state that disconnect() needs to restore.
        if (!audioRouteInitialized) {
            previousAudioMode = audioManager.mode
            @Suppress("DEPRECATION")
            runCatching { previousSpeakerphoneState = audioManager.isSpeakerphoneOn }
            @Suppress("DEPRECATION")
            runCatching { previousBluetoothScoState = audioManager.isBluetoothScoOn }
            audioRouteInitialized = true
        }

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val available = audioManager.availableCommunicationDevices
            val preferredTypes = listOf(
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            )
            for (type in preferredTypes) {
                val candidate = available.firstOrNull { it.type == type } ?: continue
                val selected = runCatching { audioManager.setCommunicationDevice(candidate) }
                    .getOrDefault(false)
                if (selected) {
                    return "${candidate.productName} (${audioDeviceTypeName(candidate.type)})"
                }
            }

            val a2dpOnly = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            return if (a2dpOnly) {
                "Ενσωματωμένο ηχείο – τα ακουστικά φαίνονται μόνο ως A2DP, όχι ως Headset/Hands-Free"
            } else {
                "Ενσωματωμένο ηχείο – δεν βρέθηκε διαθέσιμο Bluetooth headset"
            }
        }

        // Legacy SCO route for Android 8.0–11. The headset must be connected
        // in Android settings and expose the Hands-Free (HFP) profile.
        if (bluetoothScoStarted) {
            runCatching { audioManager.stopBluetoothSco() }
            bluetoothScoStarted = false
        }
        @Suppress("DEPRECATION")
        runCatching { audioManager.isBluetoothScoOn = false }
        @Suppress("DEPRECATION")
        val scoOutput = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (scoOutput != null) {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = false }
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                bluetoothScoStarted = true
            }
            return "${scoOutput.productName} (Bluetooth Hands-Free / SCO)"
        }

        @Suppress("DEPRECATION")
        runCatching { audioManager.isSpeakerphoneOn = true }
        val a2dpOnly = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        return if (a2dpOnly) {
            "Ενσωματωμένο ηχείο – τα ακουστικά είναι συνδεδεμένα μόνο ως A2DP"
        } else {
            "Ενσωματωμένο ηχείο – δεν βρέθηκε διαθέσιμο Bluetooth headset"
        }
    }

    /**
     * Returns only routes that Android exposes for two-way communication.
     * A2DP-only media outputs are intentionally excluded: they are playback-only
     * and do not provide the microphone return path required by push-to-talk.
     */
    @Suppress("DEPRECATION")
    fun getAudioRouteChoices(): List<AudioRouteChoice> {
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { device ->
                device.type in setOf(
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                )
            }
        }

        return devices
            .filter { it.isSink }
            .distinctBy { it.id }
            .map { device ->
                val name = device.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: audioDeviceTypeName(device.type)
                AudioRouteChoice(device.id, "$name — ${audioDeviceTypeName(device.type)}", device.type)
            }
            .sortedWith(compareBy<AudioRouteChoice> {
                when (it.type) {
                    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 0
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> 1
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 2
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 3
                    else -> 4
                }
            }.thenBy { it.label })
    }

    /** Select one route from the current Android communication-device list. */
    @Suppress("DEPRECATION")
    fun selectAudioRoute(deviceId: Int) {
        if (!connected && !meshAudioActive) {
            postStatus("Σύνδεσε τα κινητά ή ενεργοποίησε το OFF-GRID MESH πριν επιλέξεις συσκευή ήχου.")
            return
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.availableCommunicationDevices.firstOrNull { it.id == deviceId }
            } else {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == deviceId }
            } ?: throw IOException("Η συσκευή ήχου δεν είναι πλέον διαθέσιμη. Άνοιξε ξανά την επιλογή.")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val selected = audioManager.setCommunicationDevice(device)
                if (!selected) throw IOException("Το Android δεν αποδέχθηκε αυτή την έξοδο επικοινωνίας.")
            } else {
                when (device.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                        runCatching { audioManager.isSpeakerphoneOn = false }
                        if (!bluetoothScoStarted) {
                            audioManager.startBluetoothSco()
                            bluetoothScoStarted = true
                        }
                        audioManager.isBluetoothScoOn = true
                    }
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                        if (bluetoothScoStarted) runCatching { audioManager.stopBluetoothSco() }
                        bluetoothScoStarted = false
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = true
                    }
                    else -> {
                        if (bluetoothScoStarted) runCatching { audioManager.stopBluetoothSco() }
                        bluetoothScoStarted = false
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = false
                        val trackAccepted = playbackTrack?.setPreferredDevice(device) ?: false
                        if (!trackAccepted && device.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                            throw IOException("Το Android δεν μπόρεσε να δρομολογήσει τον ήχο στη συγκεκριμένη συσκευή.")
                        }
                    }
                }
            }

            val deviceName = device.productName?.toString()?.takeIf { it.isNotBlank() }
                ?: audioDeviceTypeName(device.type)
            audioRouteDescription = "$deviceName (${audioDeviceTypeName(device.type)})"
            postStatus("Επιλέχθηκε έξοδος ήχου: $audioRouteDescription")
        } catch (e: Exception) {
            postStatus("Αποτυχία επιλογής συσκευής ήχου: ${friendlyError(e)}")
        }
    }

    /** Restore automatic routing (Bluetooth headset first, then wired/USB, then speaker). */
    fun selectAutomaticAudioRoute() {
        if (!connected && !meshAudioActive) {
            postStatus("Σύνδεσε τα κινητά ή ενεργοποίησε το OFF-GRID MESH πριν επιλέξεις συσκευή ήχου.")
            return
        }
        try {
            audioRouteDescription = configureAudioRoute()
            postStatus("Αυτόματη επιλογή εξόδου ήχου: $audioRouteDescription")
        } catch (e: Exception) {
            postStatus("Αποτυχία αυτόματης επιλογής ήχου: ${friendlyError(e)}")
        }
    }

    /** Re-select the audio output after the user connects or changes a headset. */
    fun refreshAudioRoute() {
        if (!connected && !meshAudioActive) {
            postStatus("Σύνδεσε τα κινητά ή ενεργοποίησε το OFF-GRID MESH πριν επιλέξεις έξοδο ήχου.")
            return
        }
        try {
            audioRouteDescription = configureAudioRoute()
            postStatus("Έξοδος ήχου: $audioRouteDescription")
        } catch (e: Exception) {
            postStatus("Αποτυχία επιλογής εξόδου ήχου: ${friendlyError(e)}")
        }
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE ακουστικά"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Hands-Free / SCO"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE ηχείο"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "ενσύρματα ακουστικά με μικρόφωνο"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "ενσύρματα ακουστικά"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB ακουστικά"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "ακουστικό τηλεφώνου"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "ηχείο κινητού"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP (μόνο αναπαραγωγή)"
        else -> "έξοδος ήχου"
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                if (bluetoothScoStarted) audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = previousBluetoothScoState
            }
        }
        bluetoothScoStarted = false
        @Suppress("DEPRECATION")
        runCatching { audioManager.isSpeakerphoneOn = previousSpeakerphoneState }
        runCatching { audioManager.mode = previousAudioMode }
        audioRouteDescription = "μη επιλεγμένη"
        audioRouteInitialized = false
    }

    private fun createPlaybackTrack() {
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) throw IOException("Δεν υποστηρίζεται η αναπαραγωγή ήχου 8 kHz")

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuffer * 2, FRAME_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IOException("Αποτυχία αρχικοποίησης αναπαραγωγής ήχου")
        }
        playbackTrack = track
        track.play()
    }

    private fun receiveLoop() {
        try {
            val input = dataInput ?: return
            while (connected) {
                val size = input.readInt()
                if (size !in 1..MAX_FRAME_BYTES) throw IOException("Μη έγκυρο πακέτο ήχου: $size bytes")
                val packet = ByteArray(size)
                input.readFully(packet)
                receivedFrames++
                val track = playbackTrack ?: continue
                var offset = 0
                while (offset < size && connected) {
                    val written = track.write(packet, offset, size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) throw IOException("Σφάλμα αναπαραγωγής ήχου: $written")
                    if (written == 0) {
                        Thread.yield()
                        continue
                    }
                    offset += written
                }
                if (receivedFrames == 1L) {
                    postStatus("Λαμβάνεται ήχος. Έλεγξε την ένταση πολυμέσων του κινητού.")
                } else if (receivedFrames % 100L == 0L) {
                    postStatus("Λήψη ήχου: $receivedFrames πακέτα. Η σύνδεση λειτουργεί.")
                }
            }
        } catch (e: Exception) {
            if (connected) postStatus("Η σύνδεση διακόπηκε: ${friendlyError(e)}")
        } finally {
            if (connected) disconnect()
        }
    }

    /** Prepare the shared microphone/playback path for an offline mesh session. */
    fun prepareMeshAudio() {
        if (connected) throw IOException("Κλείσε πρώτα την παλιά σύνδεση Wi‑Fi/Bluetooth 1-προς-1.")
        if (meshAudioActive) return
        meshAudioGeneration++
        meshAudioActive = true
        try {
            audioRouteDescription = configureAudioRoute()
            createPlaybackTrack()
            postStatus("Ήχος mesh έτοιμος. Έξοδος: $audioRouteDescription")
        } catch (error: Exception) {
            meshAudioActive = false
            restoreAudioRoute()
            throw error
        }
    }

    /** Queue incoming mesh PCM on a dedicated single writer to preserve audio order. */
    fun playMeshAudioFrame(frame: ByteArray) {
        if (!meshAudioActive || frame.isEmpty()) return
        val safeFrame = frame.copyOf()
        val generation = meshAudioGeneration
        runCatching {
            playbackExecutor.execute {
                if (!meshAudioActive || generation != meshAudioGeneration) return@execute
                val track = playbackTrack ?: return@execute
                var offset = 0
                while (offset < safeFrame.size && meshAudioActive && generation == meshAudioGeneration) {
                    val written = track.write(safeFrame, offset, safeFrame.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                }
            }
        }
    }

    fun stopMeshAudio() {
        if (!meshAudioActive) return
        stopTalking()
        meshAudioActive = false
        meshAudioGeneration++
        val trackToRelease = playbackTrack
        playbackTrack = null
        runCatching {
            playbackExecutor.execute {
                if (trackToRelease != null) {
                    runCatching { trackToRelease.pause() }
                    runCatching { trackToRelease.flush() }
                    runCatching { trackToRelease.stop() }
                    runCatching { trackToRelease.release() }
                }
                if (!meshAudioActive && playbackTrack == null) restoreAudioRoute()
            }
        }.onFailure { restoreAudioRoute() }
    }

    fun startTalking(onPcmFrame: ((ByteArray, Int) -> Unit)? = null) {
        if (!connected && !meshAudioActive) {
            postStatus("Δεν υπάρχει ενεργή σύνδεση.")
            return
        }
        if (onPcmFrame != null && !meshAudioActive) {
            postStatus("Το μονοπάτι ήχου mesh δεν είναι έτοιμο.")
            return
        }
        if (talking) return
        talking = true

        workers.execute {
            var recorder: AudioRecord? = null
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            try {
                val minBuffer = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) throw IOException("Δεν υποστηρίζεται εγγραφή ήχου 8 kHz")

                recorder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(max(minBuffer * 2, FRAME_BYTES * 4))
                    .build()

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IOException("Αποτυχία αρχικοποίησης μικροφώνου")
                }

                activeRecord = recorder
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull()
                    runCatching { echoCanceler?.enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching { NoiseSuppressor.create(recorder.audioSessionId) }.getOrNull()
                    runCatching { noiseSuppressor?.enabled = true }
                }

                if (!talking || (!connected && !meshAudioActive)) return@execute
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("Το μικρόφωνο δεν ξεκίνησε την εγγραφή")
                }
                postStatus("Μικρόφωνο ενεργό. Μίλησε τώρα…")
                val buffer = ByteArray(FRAME_BYTES)
                var totalBytes = 0L
                var latestPeak = 0

                while (talking && (connected || meshAudioActive)) {
                    val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count > 0) {
                        latestPeak = pcmPeak(buffer, count)
                        if (onPcmFrame != null) onPcmFrame(buffer, count) else if (connected) sendFrame(buffer, count)
                        totalBytes += count
                        if (onPcmFrame == null && (sentFrames == 1L || sentFrames % 100L == 0L)) {
                            val micState = if (latestPeak < 80) {
                                "ΧΑΜΗΛΗ ΣΤΑΘΜΗ ΜΙΚΡΟΦΩΝΟΥ (όχι σήμα Bluetooth)"
                            } else {
                                "στάθμη μικροφώνου ΟΚ"
                            }
                            postStatus("Εκπομπή: $sentFrames πακέτα / $totalBytes bytes · peak $latestPeak · $micState")
                        }
                    } else if (count < 0) {
                        throw IOException("Σφάλμα λήψης μικροφώνου: $count")
                    }
                }
            } catch (e: Exception) {
                if (talking) postStatus("Σφάλμα μικροφώνου/εκπομπής: ${friendlyError(e)}")
            } finally {
                talking = false
                activeRecord = null
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { echoCanceler?.release() }
                runCatching { noiseSuppressor?.release() }
                if (connected) postStatus("Συνδεδεμένο. Κράτησε πατημένο το κουμπί για ομιλία.")
                else if (meshAudioActive) postStatus("MESH ενεργό. Έτοιμο για ομιλία.")
            }
        }
    }

    fun stopTalking() {
        val wasTalking = talking
        talking = false
        runCatching { activeRecord?.stop() }

        // The legacy Wi-Fi/Bluetooth point-to-point mode uses length-prefixed PCM.
        // Mesh mode sends its Roger Beep through MeshManager to preserve relay behavior.
        if (wasTalking && connected && !meshAudioActive && rogerBeepEnabled) {
            sendRogerBeepDirect()
        }
    }

    private fun sendRogerBeepDirect() {
        val output = dataOutput ?: return
        try {
            synchronized(sendLock) {
                if (!connected || meshAudioActive) return
                RogerBeep.createFrames().forEach { frame ->
                    output.writeInt(frame.size)
                    output.write(frame)
                    output.flush()
                    sentFrames++
                }
            }
        } catch (error: Exception) {
            postStatus("Δεν στάλθηκε το Roger Beep: ${friendlyError(error)}")
        }
    }

    private fun pcmPeak(data: ByteArray, length: Int): Int {
        var peak = 0
        var index = 0
        while (index + 1 < length) {
            val sample = ((data[index + 1].toInt() shl 8) or (data[index].toInt() and 0xFF)).toShort().toInt()
            val magnitude = if (sample == Short.MIN_VALUE.toInt()) 32768 else abs(sample)
            if (magnitude > peak) peak = magnitude
            index += 2
        }
        return peak
    }

    private fun sendFrame(data: ByteArray, length: Int) {
        val output = dataOutput ?: throw IOException("Δεν υπάρχει έξοδος σύνδεσης")
        synchronized(sendLock) {
            if (!connected || !talking) return
            output.writeInt(length)
            output.write(data, 0, length)
            output.flush()
            sentFrames++
        }
    }

    fun disconnect() {
        stopTalking()
        synchronized(connectionLock) {
            connectionGeneration.incrementAndGet()
            connected = false
            runCatching { dataInput?.close() }
            runCatching { dataOutput?.close() }
            runCatching { activeConnection?.close() }
            runCatching { wifiServer?.close() }
            runCatching { bluetoothServer?.close() }
            dataInput = null
            dataOutput = null
            activeConnection = null
            wifiServer = null
            bluetoothServer = null

            playbackTrack?.let { track ->
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
            }
            playbackTrack = null
            restoreAudioRoute()
        }
    }

    fun close() {
        disconnect()
        stopMeshAudio()
        workers.shutdownNow()
        playbackExecutor.shutdownNow()
    }

    private fun localIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
            val ordered = interfaces.sortedBy { iface ->
                if (iface.name.startsWith("wlan", ignoreCase = true)) 0 else 1
            }
            ordered.asSequence()
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.hostAddress.orEmpty().startsWith("169.254.") }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private fun friendlyError(error: Throwable): String {
        return error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    private fun postStatus(message: String) {
        onStatus(message)
    }
}
