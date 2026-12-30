package gr.example.walkietalkie

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    companion object { private const val PERMISSION_REQUEST = 410 }

    private lateinit var engine: TalkEngine
    private lateinit var meshManager: MeshManager
    private lateinit var statusText: TextView
    private lateinit var meshStateText: TextView
    private lateinit var meshDetailText: TextView
    private lateinit var peerCountText: TextView
    private lateinit var peerList: LinearLayout
    private lateinit var pttButton: PttButtonView
    private lateinit var lockSwitch: Switch
    private lateinit var routeSummary: TextView
    private lateinit var meshModeCard: TextView
    private lateinit var bluetoothModeCard: TextView
    private lateinit var wifiModeCard: TextView

    private var pendingPermissionAction: (() -> Unit)? = null
    private var pttActive = false
    private var lockedTalkActive = false
    private var selectedMode = "MESH"
    private val handler = Handler(Looper.getMainLooper())
    private val peerRefresh = object : Runnable {
        override fun run() {
            if (::meshManager.isInitialized) refreshPeerList()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.rgb(5, 14, 23)
        window.navigationBarColor = Color.rgb(5, 14, 23)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.decorView.systemUiVisibility = 0
        }
        volumeControlStream = AudioManager.STREAM_VOICE_CALL

        engine = TalkEngine(this) { message ->
            runOnUiThread {
                if (::statusText.isInitialized) statusText.text = message
                updateMeshSummary()
            }
        }
        meshManager = MeshManager(
            context = this,
            audio = engine,
            onStatus = { message ->
                runOnUiThread {
                    if (::statusText.isInitialized) statusText.text = message
                    updateMeshSummary()
                    refreshPeerList()
                }
            },
            onApprovalRequired = { deviceName, digits, decide ->
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("Επαλήθευση συσκευής")
                        .setMessage("Συσκευή: $deviceName\n\nΚωδικός: $digits\n\nΈλεγξε ότι εμφανίζεται ο ίδιος κωδικός και στο άλλο κινητό.")
                        .setPositiveButton("Ταιριάζει — αποδοχή") { _, _ -> decide(true) }
                        .setNegativeButton("Απόρριψη") { _, _ -> decide(false) }
                        .setOnCancelListener { decide(false) }
                        .show()
                }
            }
        )
        buildScreen()
        handler.post(peerRefresh)
        requestAudioPermissionAtStart()
    }

    private fun buildScreen() {
        val screenWidthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val screenHeightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        val compactWidth = screenWidthDp < 380f
        val compactHeight = screenHeightDp < 720f
        val horizontalPadding = if (compactWidth) 14 else 18
        val availableWidthDp = (screenWidthDp - horizontalPadding * 2).toInt().coerceAtLeast(280)
        val contentWidthDp = availableWidthDp.coerceAtMost(620)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setBackgroundColor(C_BG)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            // Keep the content inside Android's status/navigation bar safe areas.
            // With targetSdk 35 Android enforces edge-to-edge on Android 15+.
            clipToPadding = true
            setBackgroundColor(C_BG)
            addView(root)
        }
        setContentView(scroll)

        // Apply system-bar insets to the scrolling viewport, not to the content
        // itself. This prevents the header being drawn under the status bar and
        // the last controls being hidden behind the gesture/navigation bar.
        val initialLeft = scroll.paddingLeft
        val initialTop = scroll.paddingTop
        val initialRight = scroll.paddingRight
        val initialBottom = scroll.paddingBottom
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val topInset = insets.systemWindowInsetTop
            val bottomInset = insets.systemWindowInsetBottom
            view.setPadding(
                initialLeft,
                maxOf(initialTop, topInset),
                initialRight,
                maxOf(initialBottom, bottomInset)
            )
            insets
        }
        scroll.requestApplyInsets()

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(horizontalPadding), dp(if (compactHeight) 8 else 12), dp(horizontalPadding), dp(24))
        }
        root.addView(page, LinearLayout.LayoutParams(dp(contentWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT))

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val radioIcon = TextView(this).apply {
            text = "◉"
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(radioIcon, LinearLayout.LayoutParams(dp(54), dp(58)))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("Walkie Talkie 0.5.0", if (compactWidth) 20f else 22f, Color.WHITE, true))
        titles.addView(label("OFF-GRID MESH", 12f, C_MUTED, true))
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        val settings = TextView(this).apply {
            text = "⚙"
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setOnClickListener { showSettingsDialog() }
        }
        header.addView(settings, LinearLayout.LayoutParams(dp(48), dp(48)))
        page.addView(header)

        // Adaptive PTT hero: scales with available width and short screens.
        val pttSizeDp = minOf(
            if (compactHeight) 204 else 218,
            (contentWidthDp * 0.64f).toInt()
        ).coerceAtLeast(176)
        val heroHeightDp = pttSizeDp + if (compactHeight) 20 else 30
        val hero = android.widget.FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        hero.addView(MountainBackdropView(this), android.widget.FrameLayout.LayoutParams(-1, dp(heroHeightDp)))
        pttButton = PttButtonView(this).apply {
            onPressStart = { beginPtt() }
            onPressEnd = { endPtt() }
            onLockedTap = { toggleLockedTalk() }
            lockMode = false
            // Keep a generous hit target even though the visible red circle is smaller.
            minimumWidth = dp(pttSizeDp + 18)
            minimumHeight = dp(pttSizeDp + 18)
        }
        val pttTouchSize = pttSizeDp + 18
        val pttParams = android.widget.FrameLayout.LayoutParams(dp(pttTouchSize), dp(pttTouchSize), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(0)
        }
        hero.addView(pttButton, pttParams)
        page.addView(hero, LinearLayout.LayoutParams(-1, dp(heroHeightDp)))

        val pttHint = label("Κράτησε πατημένο για ομιλία", if (compactWidth) 14f else 15f, C_LIGHT, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(8))
        }
        page.addView(pttHint)

        lockSwitch = Switch(this).apply {
            text = "Κλείδωμα ομιλίας"
            textSize = 14f
            setTextColor(C_LIGHT)
            buttonTintList = android.content.res.ColorStateList.valueOf(C_GREEN)
            setOnCheckedChangeListener { _, checked ->
                pttButton.lockMode = checked
                if (!checked && lockedTalkActive) {
                    lockedTalkActive = false
                    endPtt()
                }
                pttButton.invalidate()
            }
        }
        val lockRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(lockSwitch)
        }
        page.addView(lockRow, matchWrap().apply { bottomMargin = dp(10) })

        // Mesh connection status card
        val meshStatusCard = card(C_PANEL, C_BORDER, 18).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(11), dp(16), dp(11))
        }
        val greenDot = TextView(this).apply {
            text = "●"
            textSize = 19f
            setTextColor(C_GREEN)
        }
        meshStatusCard.addView(greenDot, LinearLayout.LayoutParams(dp(28), -2))
        val statusColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        meshStateText = label("Mesh ανενεργό", 17f, C_GREEN, true)
        meshDetailText = label("Αναζήτηση συσκευών εκτός δικτύου", 12f, C_MUTED, false)
        statusColumn.addView(meshStateText)
        statusColumn.addView(meshDetailText)
        meshStatusCard.addView(statusColumn, LinearLayout.LayoutParams(0, -2, 1f))
        peerCountText = label("0", 23f, C_GREEN, true).apply { gravity = Gravity.CENTER }
        meshStatusCard.addView(peerCountText, LinearLayout.LayoutParams(dp(42), -2))
        page.addView(meshStatusCard, matchWrap().apply { bottomMargin = dp(12) })

        // Connection modes
        sectionTitle(page, "Σύνδεση")
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        meshModeCard = modeCard("⌘", "Mesh", "OFF-GRID", true) {
            selectMode("MESH")
            if (meshManager.isRunning) stopMesh() else withNearbyPermissions { meshManager.start(); updateMeshSummary() }
        }
        bluetoothModeCard = modeCard("ᛒ", "Bluetooth", "1 προς 1", false) {
            selectMode("BT")
            showBluetoothActions()
        }
        wifiModeCard = modeCard("⌁", "Wi-Fi", "TCP / LAN", false) {
            selectMode("WIFI")
            showWifiActions()
        }
        val modeCardHeight = if (compactWidth) 86 else 92
        modes.addView(meshModeCard, LinearLayout.LayoutParams(0, dp(modeCardHeight), 1f).apply { marginEnd = dp(4) })
        modes.addView(bluetoothModeCard, LinearLayout.LayoutParams(0, dp(modeCardHeight), 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        modes.addView(wifiModeCard, LinearLayout.LayoutParams(0, dp(modeCardHeight), 1f).apply { marginStart = dp(4) })
        page.addView(modes, matchWrap().apply { topMargin = dp(3); bottomMargin = dp(12) })

        // Devices list
        val devicesHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        devicesHeader.addView(label("Συσκευές", 17f, C_LIGHT, true), LinearLayout.LayoutParams(0, -2, 1f))
        devicesHeader.addView(label("Ανανέωση", 13f, C_GREEN, true).apply {
            setPadding(dp(8), dp(5), dp(4), dp(5))
            setOnClickListener { refreshPeerList() }
        })
        page.addView(devicesHeader, matchWrap())
        peerList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(C_PANEL, C_BORDER, 16)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        page.addView(peerList, matchWrap().apply { topMargin = dp(5); bottomMargin = dp(12) })
        refreshPeerList()

        // Bottom controls
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val beepPrefs = getSharedPreferences("walkietalkie_mesh", Context.MODE_PRIVATE)
        val beepCard = smallControlCard("♫", "Roger Beep", beepPrefs.getBoolean("roger_beep_enabled", true)) { enabled ->
            engine.setRogerBeepEnabled(enabled)
            meshManager.setRogerBeepEnabled(enabled)
        }
        val audioCard = actionControlCard("◖))", "Συσκευή ήχου") { showAudioRoutePicker() }
        controls.addView(beepCard, LinearLayout.LayoutParams(0, dp(88), 1f).apply { marginEnd = dp(5) })
        controls.addView(audioCard, LinearLayout.LayoutParams(0, dp(88), 1f).apply { marginStart = dp(5) })
        page.addView(controls, matchWrap().apply { topMargin = dp(3) })

        routeSummary = label("Έξοδος ήχου: αυτόματη επιλογή", 11f, C_MUTED, false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
            setOnClickListener { showAudioRoutePicker() }
        }
        page.addView(routeSummary)

        statusText = label("Κατάσταση: μη συνδεδεμένο", 12f, C_MUTED, false).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = rounded(0xFF0A1723.toInt(), C_BORDER, 12)
        }
        page.addView(statusText, matchWrap().apply { topMargin = dp(8) })

        updateMeshSummary()
        refreshPeerList()
    }

    private fun beginPtt(): Boolean {
        if (!meshManager.isRunning && !engine.isConnected()) {
            statusText.text = "Ενεργοποίησε πρώτα Mesh, Bluetooth ή Wi-Fi."
            return false
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            statusText.text = "Χρειάζεται άδεια μικροφώνου."
            requestAudioPermissionAtStart()
            return false
        }
        val started = if (meshManager.isRunning) meshManager.startTalking() else {
            engine.startTalking()
            true
        }
        if (started) {
            pttActive = true
            pttButton.isTransmitting = true
            statusText.text = "ΕΚΠΟΜΠΗ — μιλάς τώρα"
        }
        return started
    }

    private fun endPtt() {
        if (!pttActive) return
        pttActive = false
        if (meshManager.isRunning) meshManager.stopTalking()
        engine.stopTalking()
        pttButton.isTransmitting = false
        statusText.text = if (meshManager.isRunning) "Mesh ενεργό — έτοιμο για ομιλία." else "Συνδεδεμένο — έτοιμο για ομιλία."
    }

    private fun toggleLockedTalk() {
        if (lockedTalkActive) {
            lockedTalkActive = false
            endPtt()
        } else {
            lockedTalkActive = beginPtt()
        }
    }

    private fun stopMesh() {
        endPtt()
        meshManager.stop()
        updateMeshSummary()
        refreshPeerList()
    }

    private fun selectMode(mode: String) {
        selectedMode = mode
        styleModeCard(meshModeCard, mode == "MESH")
        styleModeCard(bluetoothModeCard, mode == "BT")
        styleModeCard(wifiModeCard, mode == "WIFI")
    }

    private fun styleModeCard(card: TextView, selected: Boolean) {
        card.background = rounded(if (selected) 0xFF103629.toInt() else C_PANEL, if (selected) C_GREEN else C_BORDER, 16, if (selected) dp(2) else dp(1))
    }

    private fun updateMeshSummary() {
        if (!::meshStateText.isInitialized) return
        val running = meshManager.isRunning
        val count = meshManager.connectedPeerCount()
        meshStateText.text = when {
            !running -> "Mesh ανενεργό"
            count > 0 -> "Mesh ενεργό · συνδεδεμένο"
            else -> "Mesh ενεργό · αναζήτηση"
        }
        meshDetailText.text = if (running) "$count άμεσες συνδέσεις · P2P Cluster" else "Εκτός Internet / router — έτοιμο για ενεργοποίηση"
        peerCountText.text = count.toString()
        if (::routeSummary.isInitialized) routeSummary.text = "Έξοδος ήχου: ${engine.audioRouteLabel()}"
    }

    private fun refreshPeerList() {
        if (!::peerList.isInitialized) return
        peerList.removeAllViews()
        val peers = meshManager.peerDisplayRows()
        val localRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(8), dp(3), dp(8))
        }
        val localName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
        localRow.addView(label("▣", 18f, C_LIGHT, true), LinearLayout.LayoutParams(dp(34), -2))
        localRow.addView(label("$localName (αυτή η συσκευή)", 13f, C_LIGHT, true), LinearLayout.LayoutParams(0, -2, 1f))
        localRow.addView(label("Εσύ", 11f, C_GREEN, true))
        peerList.addView(localRow)
        peerList.addView(View(this).apply { setBackgroundColor(C_BORDER) }, LinearLayout.LayoutParams(-1, dp(1)))
        if (peers.isEmpty()) {
            peerList.addView(label("Δεν εντοπίστηκαν ακόμη άλλες συσκευές", 13f, C_MUTED, false).apply {
                setPadding(dp(4), dp(10), dp(4), dp(10))
            })
        } else {
            peers.forEachIndexed { index, peer ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(3), dp(8), dp(3), dp(8))
                }
                row.addView(label("▣", 18f, C_LIGHT, true), LinearLayout.LayoutParams(dp(34), -2))
                row.addView(label(peer.name, 13f, C_LIGHT, true).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(label(if (peer.connected) "Συνδεδεμένο" else "Εντοπίστηκε", 10f, if (peer.connected) C_GREEN else C_MUTED, true))
                peerList.addView(row)
                if (index != peers.lastIndex) peerList.addView(View(this).apply { setBackgroundColor(C_BORDER) }, LinearLayout.LayoutParams(-1, dp(1)))
            }
        }
    }

    private fun showBluetoothActions() {
        AlertDialog.Builder(this)
            .setTitle("Bluetooth Classic")
            .setItems(arrayOf("Επιλογή συζευγμένης συσκευής", "Αναμονή σύνδεσης", "Σύνδεση με MAC address")) { _, which ->
                when (which) {
                    0 -> withBluetoothPermission { showPairedDevices() }
                    1 -> withBluetoothPermission { meshManager.stop(); engine.startBluetoothServer() }
                    2 -> showMacInputDialog()
                }
            }.setNegativeButton("Άκυρο", null).show()
    }

    private fun showWifiActions() {
        AlertDialog.Builder(this)
            .setTitle("Wi-Fi TCP — ίδιο τοπικό δίκτυο")
            .setItems(arrayOf("Άνοιγμα server Wi-Fi", "Σύνδεση σε IP server")) { _, which ->
                if (which == 0) {
                    meshManager.stop()
                    engine.startWifiServer()
                } else showIpInputDialog()
            }.setNegativeButton("Άκυρο", null).show()
    }

    private fun showMacInputDialog() {
        val input = EditText(this).apply { hint = "AA:BB:CC:DD:EE:FF"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("Σύνδεση Bluetooth").setView(input)
            .setPositiveButton("Σύνδεση") { _, _ ->
                val mac = input.text.toString().trim().uppercase(Locale.US)
                if (!MAC_REGEX.matches(mac)) statusText.text = "Η διεύθυνση MAC δεν έχει σωστή μορφή."
                else withBluetoothPermission { meshManager.stop(); engine.connectBluetooth(mac) }
            }.setNegativeButton("Άκυρο", null).show()
    }

    private fun showIpInputDialog() {
        val input = EditText(this).apply { hint = "192.168.1.25"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("Σύνδεση σε Wi-Fi server").setView(input)
            .setPositiveButton("Σύνδεση") { _, _ ->
                val host = input.text.toString().trim()
                if (host.isBlank()) statusText.text = "Γράψε πρώτα την IP του server."
                else { meshManager.stop(); engine.connectWifi(host) }
            }.setNegativeButton("Άκυρο", null).show()
    }

    private fun showSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle("Ρυθμίσεις Walkie Talkie")
            .setItems(arrayOf("Επιλογή συσκευής ήχου", "Αυτόματη επιλογή ήχου", "Αποσύνδεση όλων", "Πληροφορίες έκδοσης")) { _, which ->
                when (which) {
                    0 -> showAudioRoutePicker()
                    1 -> { engine.selectAutomaticAudioRoute(); updateMeshSummary() }
                    2 -> { stopMesh(); engine.disconnect(); statusText.text = "Όλες οι συνδέσεις σταμάτησαν." }
                    3 -> AlertDialog.Builder(this).setMessage("Walkie Talkie 0.5.0\nOFF-GRID MESH · Push-to-talk").setPositiveButton("OK", null).show()
                }
            }.setNegativeButton("Κλείσιμο", null).show()
    }

    private fun showAudioRoutePicker() {
        val routes = engine.getAudioRouteChoices()
        val labels = mutableListOf("Αυτόματη επιλογή")
        labels.addAll(routes.map { it.label })
        AlertDialog.Builder(this).setTitle("Επιλογή συσκευής ήχου")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) engine.selectAutomaticAudioRoute() else engine.selectAudioRoute(routes[which - 1].id)
                updateMeshSummary()
            }.setNegativeButton("Άκυρο", null).show()
    }

    private fun showPairedDevices() {
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter
            if (adapter == null || !adapter.isEnabled) { statusText.text = "Ενεργοποίησε πρώτα το Bluetooth."; return }
            val devices: List<BluetoothDevice> = adapter.bondedDevices.sortedBy { runCatching { it.name ?: "" }.getOrDefault("") }
            if (devices.isEmpty()) { statusText.text = "Δεν βρέθηκαν συζευγμένες συσκευές."; return }
            val labels = devices.map { "${runCatching { it.name }.getOrNull() ?: "Άγνωστη συσκευή"}\n${it.address}" }
            AlertDialog.Builder(this).setTitle("Συζευγμένες συσκευές").setItems(labels.toTypedArray()) { _, which ->
                meshManager.stop(); engine.connectBluetooth(devices[which].address)
            }.setNegativeButton("Άκυρο", null).show()
        } catch (_: SecurityException) { statusText.text = "Δεν δόθηκε άδεια Bluetooth." }
    }

    private fun requestAudioPermissionAtStart() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST)
    }

    private fun withNearbyPermissions(action: () -> Unit) {
        val required = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) required += Manifest.permission.RECORD_AUDIO
        when {
            Build.VERSION.SDK_INT >= 33 -> required += Manifest.permission.NEARBY_WIFI_DEVICES
            Build.VERSION.SDK_INT >= 29 -> required += Manifest.permission.ACCESS_FINE_LOCATION
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> required += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required += Manifest.permission.BLUETOOTH_ADVERTISE
            required += Manifest.permission.BLUETOOTH_CONNECT
            required += Manifest.permission.BLUETOOTH_SCAN
        }
        val missing = required.distinct().filterNot { hasPermission(it) }
        if (missing.isEmpty()) action() else { pendingPermissionAction = action; requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST) }
    }

    private fun withBluetoothPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            pendingPermissionAction = action
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), PERMISSION_REQUEST)
        } else action()
    }

    private fun hasPermission(permission: String): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @Deprecated("Deprecated by Android; retained for compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_REQUEST) return
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            val action = pendingPermissionAction
            pendingPermissionAction = null
            action?.invoke()
            if (action == null) statusText.text = "Η άδεια μικροφώνου δόθηκε."
        } else {
            pendingPermissionAction = null
            statusText.text = "Δεν δόθηκε η απαραίτητη άδεια."
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rebuild only the adaptive layout; keep active mesh/audio managers alive.
        if (pttActive) endPtt()
        lockedTalkActive = false
        if (::meshManager.isInitialized) {
            buildScreen()
            updateMeshSummary()
            refreshPeerList()
        }
    }

    override fun onPause() {
        super.onPause()
        lockedTalkActive = false
        if (::lockSwitch.isInitialized) lockSwitch.isChecked = false
        endPtt()
    }

    override fun onDestroy() {
        handler.removeCallbacks(peerRefresh)
        meshManager.close()
        engine.close()
        super.onDestroy()
    }

    private fun sectionTitle(parent: LinearLayout, value: String) {
        parent.addView(label(value, 16f, C_LIGHT, true).apply { setPadding(dp(4), dp(9), 0, dp(7)) })
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun modeCard(icon: String, title: String, sub: String, selected: Boolean, action: () -> Unit): TextView = TextView(this).apply {
        text = "$icon\n$title\n$sub"
        textSize = if ((resources.displayMetrics.widthPixels / resources.displayMetrics.density) < 380f) 11.5f else 12.5f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(3), dp(5), dp(3), dp(5))
        background = rounded(if (selected) 0xFF103629.toInt() else C_PANEL, if (selected) C_GREEN else C_BORDER, 16, if (selected) dp(2) else dp(1))
        setOnClickListener { action() }
    }

    private fun smallControlCard(icon: String, title: String, initiallyOn: Boolean, onChanged: (Boolean) -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(C_PANEL, C_BORDER, 15)
            setPadding(dp(7), dp(7), dp(7), dp(5))
        }
        box.addView(label("$icon  $title", 12f, C_LIGHT, true))
        val toggle = CheckBox(this).apply {
            isChecked = initiallyOn
            buttonTintList = android.content.res.ColorStateList.valueOf(C_GREEN)
            setOnCheckedChangeListener { _, checked -> onChanged(checked) }
        }
        box.addView(toggle)
        return box
    }

    private fun actionControlCard(icon: String, title: String, action: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = rounded(C_PANEL, C_BORDER, 15)
        setPadding(dp(5), dp(7), dp(5), dp(5))
        addView(label(icon, 22f, C_LIGHT, true))
        addView(label(title, 12f, C_LIGHT, true))
        setOnClickListener { action() }
    }

    private fun card(backgroundColor: Int, stroke: Int, radius: Int): LinearLayout = LinearLayout(this).apply {
        background = rounded(backgroundColor, stroke, radius)
    }

    private fun rounded(color: Int, stroke: Int, radiusDp: Int, strokeWidth: Int = dp(1)): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(strokeWidth, stroke)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private val MAC_REGEX = Regex("(?i)^([0-9a-f]{2}:){5}[0-9a-f]{2}$")

    private val C_BG = Color.rgb(5, 14, 23)
    private val C_PANEL = Color.rgb(13, 27, 40)
    private val C_BORDER = Color.rgb(43, 61, 78)
    private val C_LIGHT = Color.rgb(235, 243, 250)
    private val C_MUTED = Color.rgb(157, 175, 192)
    private val C_GREEN = Color.rgb(79, 242, 89)
}
