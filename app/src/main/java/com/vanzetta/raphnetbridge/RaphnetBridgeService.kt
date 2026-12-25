package com.vanzetta.raphnetbridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread
import rikka.shizuku.Shizuku

private const val TAG = "RaphnetBridge"
private const val ACTION_USB_PERMISSION = "com.vanzetta.raphnetbridge.USB_PERMISSION"
private const val ACTION_TEST_RUMBLE = "com.vanzetta.raphnetbridge.TEST_RUMBLE"
private const val SHIZUKU_PERMISSION_REQUEST_CODE = 4243
private const val NOTIF_CHANNEL_ID = "raphnet_bridge_service"
private const val NOTIF_ID = 1

// Real raphnet GC/N64-to-USB v3.6, confirmed via live `dumpsys usb` earlier this session.
private const val RAPHNET_VID = 10395
private const val RAPHNET_PID = 96

// Real HID report layout, sourced directly from raphnet's own firmware
// (github.com/raphnet/gc_n64_usb-v3: reportdesc.c + usbpad.c's buildReportFromGC /
// buildReportFromN64), not guessed. Report ID 1, 15 bytes total including the ID byte:
//   byte0      = Report ID (0x01)
//   bytes1-2   = X       (main stick, LE uint16, firmware-centered on 16000, ±16000 range)
//   bytes3-4   = Y       (same, Y is firmware-inverted)
//   bytes5-6   = Rx/cx   (C-stick X, same centering)
//   bytes7-8   = Ry/cy   (C-stick Y, firmware-inverted)
//   bytes9-10  = L trigger (centered 16000, deflects positive only in default mode)
//   bytes11-12 = R trigger (same)
//   bytes13-14 = 16 button bits, LSB-first (byte13=bits0-7, byte14=bits8-15)
// Button bit order matches Linux's standard hid-generic gamepad table exactly (cross-checked
// against this session's own live evdev capture — every entry lines up). Real GameCube-mode
// bit mapping confirmed from mappings.c: bit12 (D-Pad Left) is BTN_MODE for BOTH N64 and GC
// modes — same adapter-wide bug, not console-specific.
private const val REPORT_ID_GAMEPAD = 1
private const val REPORT_SIZE = 15
private const val AXIS_CENTER = 16000
private const val PREF_MODE = "controller_mode"

// SUPERSEDED 2026-08-17: the vendor command RQ_RNT_SET_VIBRATION (0x07, sent as a Feature
// Report on report ID 0) is a real dead end -- confirmed live that this adapter's whole
// generic rntlib command channel (report ID 0, Feature type) is unresponsive to ANY command
// on this device in normal mode, even a trivial GET_VERSION probe. controlTransfer ACKing
// (`result=3`) only proved the transport-level write was accepted, not that firmware ever
// read cmdbuf off that dead channel.
//
// Real fix: read raphnet's own firmware source directly (github.com/raphnet/gc_n64_usb-v3,
// usbpad.c's usbpad_hid_set_report()) instead of guessing. It implements a genuine USB HID
// PID (Physical Interface Device) force-feedback Output-Report state machine on the SAME
// interface as the gamepad reports -- a completely different, simpler channel than the dead
// rntlib one: plain SET_REPORT (Output type=2) control transfers, no response needed at all
// (sidesteps the exact GET_REPORT-never-answers bug that killed the vendor-command path).
// usbpad_mustVibrate() reads this state machine and drives pads[channel]->setVibration() --
// real confirmed wiring to the actual SI-bus rumble bit. This is genuinely the same mechanism
// Windows/Project64 and native Dolphin use (firmware comment: "With dolphin, an infinite
// duration is set"). Never tried before this fix -- worth a real live test.
private const val REPORT_SET_EFFECT = 0x01          // usbpad.c: sets effect duration
private const val PAD_IDLE_MS = 60_000L
private const val MAX_RUMBLE_MS = 5_000L
private const val REPORT_SET_CONSTANT_FORCE = 0x05  // usbpad.c: sets rumble magnitude
private const val REPORT_EFFECT_OPERATION = 0x0A    // usbpad.c: start/stop, len must be 4
private const val EFFECT_OP_START = 1
private const val EFFECT_OP_STOP = 3
private const val HID_REPORT_TYPE_OUTPUT = 2
private const val USB_HID_SET_REPORT = 0x09
private const val USB_REQTYPE_HOST_TO_DEVICE_CLASS_INTERFACE = 0x21

enum class ControllerMode { N64, GC }

/**
 * Owns the USB session (reading the raphnet adapter's raw HID reports directly via
 * UsbManager/UsbDeviceConnection, bypassing Android's InputManager entirely — the whole
 * reason D-Pad Left is fixable at all) and the Shizuku injector binding (which owns the
 * replacement uinput virtual gamepad). Foreground service so Android TV's process
 * management doesn't kill/freeze the reader thread when backgrounded — same reasoning as
 * the sibling 8bitdo-xbox-bridge project's GipBridgeService.
 */
class RaphnetBridgeService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): RaphnetBridgeService = this@RaphnetBridgeService
    }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent?): IBinder = binder

    private val logHistory = StringBuilder()
    @Volatile private var logListener: ((String) -> Unit)? = null
    fun setLogListener(listener: ((String) -> Unit)?) { logListener = listener }
    fun getLogHistory(): String = synchronized(logHistory) { logHistory.toString() }

    private lateinit var usbManager: UsbManager
    private var readerThread: Thread? = null
    private var injectorThread: Thread? = null
    private var ffThread: Thread? = null
    @Volatile private var running = false
    private var connection: UsbDeviceConnection? = null
    // Real interface number for the vibration control transfer's wIndex -- stored at claim
    // time (startSession) since UsbInterface itself was previously only a local there.
    private var hidInterfaceId = -1
    // Single-slot mailbox between readLoop (producer) and injectLoop (consumer): decouples the
    // USB read from the Shizuku cross-process Binder call. Previously sendReport() ran inline
    // on the reader thread — if that IPC call ever stalled (GC pause, scheduler jitter), it
    // directly delayed the next bulkTransfer read, risking missed/uneven polls at the
    // adapter's ~170Hz native rate. Capacity 1 + poll-before-offer keeps only the latest
    // pending report, which is exactly what we want (no benefit to queuing stale input).
    private val reportQueue = java.util.concurrent.LinkedBlockingDeque<IntArray>(32)

    @Volatile private var injector: IGamepadInjector? = null

    private fun isController(device: UsbDevice) =
        device.vendorId == RAPHNET_VID && device.productId == RAPHNET_PID

    // Manual N64/GC mode toggle — replaces the auto-detect approach investigated and ruled
    // out 2026-08-17 (RQ_RNT_GET_CONTROLLER_TYPE: whole rntlib command channel unresponsive
    // on this adapter in normal mode, confirmed live via a working sanity check, not just one
    // failed guess). Mode picks the uinput device NAME, which is all RetroArch's autoconfig
    // keys off — giving N64 and GC distinct names means each gets its own independently
    // bound/saved RetroArch profile instead of silently sharing (and overwriting) one.
    private val prefs by lazy { getSharedPreferences("raphnet_bridge_prefs", Context.MODE_PRIVATE) }
    @Volatile private var mode: ControllerMode = ControllerMode.N64

    private fun loadMode(): ControllerMode =
        if (prefs.getString(PREF_MODE, "N64") == "GC") ControllerMode.GC else ControllerMode.N64

    // True while a Moonlight stream is on screen: the pretend controller then uses the Xbox-style layout.
    @Volatile private var moonlightStreaming = false

    private fun deviceNameFor(m: ControllerMode) = when {
        moonlightStreaming -> "Raphnet Moonlight $m Gamepad"
        m == ControllerMode.N64 -> "Raphnet N64 Bridge Gamepad"
        else -> "Raphnet GC Bridge Gamepad"
    }

    @Volatile private var streamWatcher: Thread? = null

    private fun streamWatchLoop() {
        // Only the newest session's watcher keeps going, even if the adapter was replugged while it slept.
        while (running && streamWatcher === Thread.currentThread()) {
            val streaming = runCatching { injector?.isMoonlightStreaming() }.getOrNull()
            if (streaming != null && streaming != moonlightStreaming) {
                permissionHandler.post {
                    moonlightStreaming = streaming
                    log(if (streaming) "Moonlight stream open: streaming layout on." else "Stream closed: emulator layout on.")
                    syncUinputDevice()
                }
            }
            Thread.sleep(3_000)
        }
    }

    fun getControllerMode(): ControllerMode = mode

    // Called from MainActivity's toggle. Persists, then recreates the uinput device under the
    // new name if the injector is already connected (uinput can't rename a live fd — see
    // GamepadInjectorService.openDevice's comment).
    fun setControllerMode(m: ControllerMode) {
        mode = m
        prefs.edit().putString(PREF_MODE, m.name).apply()
        log("Controller mode set to $m — uinput device: ${deviceNameFor(m)}")
        syncUinputDevice()
    }

    // The pretend controller exists only while an adapter session is running. Called on every change to the session,
    // the mode or the injector, so no controller shows up on the Shield with no adapter plugged in.
    @Synchronized
    private fun syncUinputDevice() {
        val inj = injector ?: return
        if (running) {
            runCatching { inj.openDevice(deviceNameFor(mode)) }
                .onFailure { log("openDevice failed: ${it.message}") }
            lastSentButtons = -1 // the new device starts blank: resend the current state
        } else {
            // Don't remove the pretend controller when the adapter goes away (sleep powers the USB hub off):
            // removing it at that moment froze the Shield's input system. Release every button instead.
            runCatching { inj.sendReport(0, 0, 0, 0, 0, 0, 0) }
                .onFailure { log("closeDevice failed: ${it.message}") }
        }
    }

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, GamepadInjectorService::class.java.name)
    ).daemon(false).processNameSuffix("injector").debuggable(false).version(7)

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            injector = IGamepadInjector.Stub.asInterface(binder)
            log("Shizuku injector service connected.")
            syncUinputDevice()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            injector = null
            log("Shizuku injector service disconnected.")
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            log("Shizuku permission granted, binding injector service...")
            bindInjector()
        } else {
            log("Shizuku permission DENIED — cannot create the replacement uinput gamepad.")
        }
    }

    private fun bindInjector() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true) }
        Shizuku.bindUserService(userServiceArgs, userServiceConnection)
    }

    private fun setupShizuku() {
        if (Shizuku.isPreV11()) { log("Shizuku pre-v11, unsupported."); return }
        when {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> bindInjector()
            Shizuku.shouldShowRequestPermissionRationale() ->
                log("Shizuku permission previously denied by user.")
            else -> Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            synchronized(this) {
                val device: UsbDevice? = intent.getParcelableExtraCompat(UsbManager.EXTRA_DEVICE)
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    log("USB permission granted for ${device.deviceName}")
                    startSession(device)
                } else {
                    log("USB permission DENIED")
                }
            }
        }
    }

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: UsbDevice? = intent.getParcelableExtraCompat(UsbManager.EXTRA_DEVICE)
            if (device != null && isController(device)) {
                log("Attach event: ${device.deviceName} (vid=${device.vendorId} pid=${device.productId})")
                requestPermissionAndConnect(device)
            }
        }
    }

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: UsbDevice? = intent.getParcelableExtraCompat(UsbManager.EXTRA_DEVICE)
            if (device != null && isController(device)) {
                log("Controller detached.")
                stopSession()
            }
        }
    }

    // Debug-only hook for live-testing sendVibration() without needing RetroArch/Dolphin --
    // `adb shell am broadcast -a com.vanzetta.raphnetbridge.TEST_RUMBLE`. Exported (unlike the
    // USB receivers above) since it's meant to be reachable from adb shell's own UID.
    private val testRumbleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            log("TEST_RUMBLE received -- sending real PID rumble START, then STOP after 600ms")
            thread(name = "test-rumble") {
                sendVibration(true)
                Thread.sleep(600)
                sendVibration(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        mode = loadMode()
        startInForeground()

        val permFilter = IntentFilter(ACTION_USB_PERMISSION)
        val attachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        val detachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        val testRumbleFilter = IntentFilter(ACTION_TEST_RUMBLE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbAttachReceiver, attachFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbDetachReceiver, detachFilter, Context.RECEIVER_NOT_EXPORTED)
            // DUMP: adb shell holds it, ordinary apps do not.
            registerReceiver(testRumbleReceiver, testRumbleFilter, android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbPermissionReceiver, permFilter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbAttachReceiver, attachFilter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbDetachReceiver, detachFilter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(testRumbleReceiver, testRumbleFilter, android.Manifest.permission.DUMP, null)
        }

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky { setupShizuku() }

        log("Raphnet Bridge service started. Looking for adapter (vid=$RAPHNET_VID pid=$RAPHNET_PID)...")
        findAndConnectExisting()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A plug-in while the service is already running arrives here (from UsbAttachActivity).
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) usbAttachReceiver.onReceive(this, intent)
        return START_STICKY
    }

    private fun startInForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID, "Raphnet Bridge", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setContentTitle("Raphnet GC/N64 Bridge active")
            .setContentText("D-Pad Left + C-stick fix running")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun findAndConnectExisting() {
        val target = usbManager.deviceList.values.firstOrNull { isController(it) }
        if (target == null) {
            log("No adapter currently attached. Plug it in (attach receiver will catch it).")
            return
        }
        log("Found already-attached adapter: ${target.deviceName}")
        requestPermissionAndConnect(target)
    }

    private fun requestPermissionAndConnect(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            startSession(device)
            return
        }
        // The attach broadcast can arrive a few ms before Android applies the saved "Always open"
        // grant, so asking right away shows the dialog again on every replug. Wait and look again.
        // Remove only the earlier permission check: this handler also carries mode switches.
        pendingPermissionCheck?.let { permissionHandler.removeCallbacks(it) }
        accessRetries = 0
        val check = Runnable { requestIfStillNeeded(device) }
        pendingPermissionCheck = check
        permissionHandler.postDelayed(check, 1_500L)
    }

    private var pendingPermissionCheck: Runnable? = null
    private var accessRetries = 0

    private val permissionHandler = Handler(Looper.getMainLooper())

    private fun requestIfStillNeeded(device: UsbDevice) {
        if (usbManager.deviceList.values.none { it.deviceName == device.deviceName }) return // unplugged
        if (usbManager.hasPermission(device)) {
            startSession(device)
            return
        }
        // Approved before: restore it silently. Shizuku can take a while to appear after a reboot, so keep trying.
        if (UsbAccess.approved(this, device)) {
            if (UsbAccess.restore(this, usbManager, device)) {
                startSession(device)
                return
            }
            // While Shizuku is away, keep waiting rather than showing a box for an approved adapter.
            if (accessRetries++ < 30 || !Shizuku.pingBinder()) {
                val again = Runnable { requestIfStillNeeded(device) }
                pendingPermissionCheck = again
                permissionHandler.postDelayed(again, 2_000L)
                return
            }
        }
        // Same real gotcha as GipBridge: requesting permission with nothing in the
        // foreground (TV screensaver active) can leave the request stuck with no dialog
        // ever shown — bring the app forward first so the dialog has somewhere to attach.
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags)
        usbManager.requestPermission(device, pi)
        log("Requested USB permission, waiting for user/system response...")
    }

    @Synchronized
    private fun startSession(device: UsbDevice) {
        if (usbManager.hasPermission(device)) UsbAccess.remember(this, device)
        // Never let a late worker observe the running flag of a newer session.
        if (!running && listOf(readerThread, injectorThread, ffThread).any { it?.isAlive == true }) {
            log("Previous session still stopping. Trying again shortly.")
            permissionHandler.postDelayed({
                if (usbManager.deviceList.values.any { it.deviceName == device.deviceName }) requestPermissionAndConnect(device)
            }, 1_000L)
            return
        }
        if (running) { log("Session already running, ignoring duplicate start."); return }

        // Real raphnet adapter descriptor (Report descriptor confirmed via reportdesc.c):
        // standard single HID interface, one interrupt IN endpoint for input reports.
        val iface: UsbInterface? = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
        if (iface == null) { log("ERROR: HID interface not found"); return }

        var epIn: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
        }
        if (epIn == null) { log("ERROR: IN endpoint not found on HID interface"); return }

        val conn: UsbDeviceConnection? = usbManager.openDevice(device)
        if (conn == null) { log("ERROR: openDevice failed"); return }
        if (!conn.claimInterface(iface, true)) { log("ERROR: claimInterface failed"); conn.close(); return }

        log("Interface claimed. IN ep=0x${epIn.address.toString(16)}. Starting read + inject loops...")
        connection = conn
        hidInterfaceId = iface.id
        reportQueue.clear()
        lastSentButtons = -1 // send the first report of this session in full
        running = true
        syncUinputDevice()
        readerThread = thread(name = "raphnet-reader") { readLoop(conn, epIn) }
        injectorThread = thread(name = "raphnet-injector") { injectLoop() }
        ffThread = thread(name = "raphnet-rumble") { ffPollLoop() }
        streamWatcher = thread(start = false, name = "raphnet-stream-watch") { streamWatchLoop() }
        streamWatcher?.start()
    }

    @Synchronized
    private fun stopSession() {
        running = false
        sendVibration(false)
        runCatching { connection?.close() }
        connection = null
        hidInterfaceId = -1
        val deadline = System.nanoTime() + 500_000_000L
        for (worker in listOfNotNull(readerThread, injectorThread, ffThread)) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            if (worker !== Thread.currentThread()) worker.join(maxOf(1L, remaining / 1_000_000L))
        }
        // Keep references to any slow workers for the restart guard.
        reportQueue.clear()
        syncUinputDevice() // after the workers stop: removes the pretend controller
    }

    // Real client here is Android's own vibrator subsystem, not Dolphin/RetroArch directly --
    // it uploads one rumble effect against our uinput device then plays/stops it by id.
    // pollForceFeedback() blocks (natively, via poll()) so this loop doesn't spin; the 200ms
    // timeout just lets it notice `running` going false promptly on stop, same pattern as
    // injectLoop's queue poll.
    private fun ffPollLoop() {
        var onSinceMs = 0L
        while (running) {
            // A lost "stop" must not leave the motor running.
            if (onSinceMs != 0L && SystemClock.elapsedRealtime() - onSinceMs > MAX_RUMBLE_MS) {
                onSinceMs = 0L
                sendVibration(false)
            }
            val result = runCatching { injector?.pollForceFeedback(200) }
                .getOrElse { log("ff poll failed: ${it.message}"); null }
            // No injector, a failed call or a closed device (-1) all return at once: wait, or this loop spins a CPU core.
            if (result == null || result == -1) { Thread.sleep(200); continue }
            // Buzz only if this pad was really used lately, so it stays quiet while another controller plays.
            val inUse = SystemClock.elapsedRealtime() - lastPadUsedMs < PAD_IDLE_MS
            if (result == 1 && inUse) {
                if (onSinceMs == 0L) sendVibration(true)
                onSinceMs = SystemClock.elapsedRealtime() // each new request restarts the time limit
            } else if (result == 0 && onSinceMs != 0L) {
                onSinceMs = 0L
                sendVibration(false)
            }
        }
    }

    // Drives the firmware's real PID effect state machine directly (see the const block above
    // for why this replaces RQ_RNT_SET_VIBRATION). Each call is a plain Output-Report
    // SET_REPORT -- fire-and-forget, no GET_REPORT round-trip, so it can't hit the dead
    // rntlib-channel bug. START chains 3 reports matching usbpad_hid_set_report exactly:
    //   1) SET_EFFECT   effect#1, duration=0xFFFE (65534ms - NOT the 0xFFFF "infinite" sentinel,
    //                    which only buys ~2 loops/32ms before auto-stop; a real ~65s duration
    //                    plus our own explicit STOP on the way out is the correct combination)
    //   2) SET_CONSTANT_FORCE  effect#1, magnitude=0xFF (>0x7F required by usbpad_mustVibrate)
    //   3) EFFECT_OPERATION    effect#1, START, loop=1 -> pad->vibration_on=1
    // STOP is a single EFFECT_OPERATION report -- usbpad.c sets vibration_on=0 immediately,
    // regardless of remaining loop count.
    private val vibrationLock = Any()

    // One writer at a time, and no START once the session is stopping, so STOP always comes last.
    private fun sendVibration(on: Boolean): Unit = synchronized(vibrationLock) {
        if (on && !running) return
        val conn = connection ?: return
        if (hidInterfaceId < 0) return

        fun setReport(reportId: Int, body: ByteArray): Int {
            val payload = byteArrayOf(reportId.toByte(), *body)
            return runCatching {
                conn.controlTransfer(
                    USB_REQTYPE_HOST_TO_DEVICE_CLASS_INTERFACE,
                    USB_HID_SET_REPORT,
                    (HID_REPORT_TYPE_OUTPUT shl 8) or reportId,
                    hidInterfaceId,
                    payload, payload.size, 1000,
                )
            }.getOrElse { -1 }
        }

        val results = if (on) {
            listOf(
                setReport(REPORT_SET_EFFECT, byteArrayOf(1, 0, 0xFE.toByte(), 0xFF.toByte())),
                setReport(REPORT_SET_CONSTANT_FORCE, byteArrayOf(1, 0xFF.toByte())),
                setReport(REPORT_EFFECT_OPERATION, byteArrayOf(1, EFFECT_OP_START.toByte(), 1)),
            )
        } else {
            listOf(setReport(REPORT_EFFECT_OPERATION, byteArrayOf(1, EFFECT_OP_STOP.toByte(), 0)))
        }
        log("PID rumble(on=$on) results=$results" +
            (if (results.any { it < 0 }) " (one or more FAILED)" else ""))
    }

    private var lastLogAtMs = 0L
    @Volatile private var lastPadUsedMs = -PAD_IDLE_MS
    private var lastLogged: IntArray? = null

    // GameCube triggers never rest at zero (about 1500-2100 measured), so games saw them slightly
    // pressed. Zero them at the lowest value seen, plus a margin for jitter, and rescale to full range.
    private var restLt = Int.MAX_VALUE
    private var restRt = Int.MAX_VALUE
    private fun calibrateTrigger(v: Int, rest: Int): Int =
        ((v - rest - 350).coerceAtLeast(0) * 16_000 / 12_000).coerceAtMost(16_000)
    private var packetsSeen = 0

    // Real perf fix: the raw USB reports arrive as fast as the adapter's own firmware polls
    // (confirmed live at ~170Hz, uncapped — no sleep in this loop when data is ready), and
    // every prior version forwarded ALL of them through Shizuku's cross-process Binder call
    // plus native uinput writes (7 EV_ABS + 15 EV_KEY + 1 EV_SYN each) regardless of whether
    // anything actually changed — real, measurable CPU competing with RetroArch's own N64
    // emulation loop (Zelda OoT reported laggy). Idle analog noise (~1-bit ADC jitter,
    // observed live oscillating x between -160/-320) would defeat an exact-equality dedup,
    // so axes use a small deadzone instead; buttons dedup exactly (no reason to ever miss a
    // real digital transition).
    @Volatile private var lastSentButtons = -1
    private var lastSentX = 0; private var lastSentY = 0
    private var lastSentCx = 0; private var lastSentCy = 0
    private var lastSentLt = 0; private var lastSentRt = 0
    private val AXIS_DEADZONE = 200

    // Real crash-safety fix, same class of bug found+fixed in the sibling ds3-charger-app
    // this session: bulkTransfer() ran with no try/catch. Android's default
    // UncaughtExceptionHandler is process-wide, not per-thread — an uncaught exception on
    // ANY thread (this reader thread included) kills the WHOLE app, not just this loop. If
    // bulkTransfer ever threw instead of returning a negative result (device yanked mid-call,
    // permission revoked), the entire app would go down. Catching Throwable per-iteration
    // means one bad transfer just gets logged and retried, not fatal.
    // Automatic N64/GC switching, from the trigger values: a GameCube controller's analog triggers rest
    // well above zero (about 1600-1900 measured), an N64 controller has none and reports exactly 0.
    // It acts only when the detected type CHANGES, so the Mode button still overrides until a swap.
    private var detectedType: ControllerMode? = null
    private var candidateType: ControllerMode? = null
    private var candidateSinceMs = 0L

    private fun detectControllerType(lt: Int, rt: Int) {
        val seen = when {
            lt > 600 && rt > 600 -> ControllerMode.GC
            lt == 0 && rt == 0 -> ControllerMode.N64
            else -> null
        }
        val now = SystemClock.elapsedRealtime()
        if (seen != candidateType) { candidateType = seen; candidateSinceMs = now }
        applyDetectedType()
    }

    // Also called when no report arrives: an idle N64 controller sends nothing until something changes.
    private fun applyDetectedType() {
        val seen = candidateType
        if (seen == null || seen == detectedType || SystemClock.elapsedRealtime() - candidateSinceMs < 1_000L) return
        detectedType = seen
        if (seen != mode) {
            restLt = Int.MAX_VALUE // a different controller has its own trigger resting point
            restRt = Int.MAX_VALUE
            permissionHandler.post { setControllerMode(seen) }
        }
    }

    private fun readLoop(conn: UsbDeviceConnection, epIn: UsbEndpoint) {
        val buf = ByteArray(64)
        detectedType = null
        candidateType = null
        restLt = Int.MAX_VALUE
        restRt = Int.MAX_VALUE
        lastLogged = null
        while (running) {
            try {
                readLoopIteration(conn, epIn, buf)
            } catch (e: Throwable) {
                log("readLoop iteration failed: ${e.message}")
                Thread.sleep(20)
            }
        }
        log("Read loop stopped after $packetsSeen packets.")
    }

    private fun readLoopIteration(conn: UsbDeviceConnection, epIn: UsbEndpoint, buf: ByteArray) {
            val n = conn.bulkTransfer(epIn, buf, buf.size, 2000)
            if (n <= 0) { applyDetectedType(); Thread.sleep(20); return }
            packetsSeen++

            if (buf[0].toInt() != REPORT_ID_GAMEPAD || n < REPORT_SIZE) {
                // Real device also emits Report ID 2 (PID/force-feedback state) per its own
                // descriptor — not the gamepad input report, ignore it here.
                return
            }

            val x = le16(buf, 1) - AXIS_CENTER
            var y = -(le16(buf, 3) - AXIS_CENTER) // firmware inverts Y on the way out; un-invert
            val cx = le16(buf, 5) - AXIS_CENTER
            val cy = -(le16(buf, 7) - AXIS_CENTER) // same inversion as Y
            var lt = (le16(buf, 9) - AXIS_CENTER).coerceAtLeast(0)
            var rt = (le16(buf, 11) - AXIS_CENTER).coerceAtLeast(0)

            // Real, live-confirmed 2026-08-17: GameCube's main stick Y comes out backwards
            // relative to N64 even after the shared un-invert above (pushing GC stick up
            // measured y=+16000, which reads as down once bound in RetroArch — N64 has been
            // extensively live-tested correct with the un-inverted formula across a full real
            // play session, so only GC gets this extra flip, not the shared formula itself).
            detectControllerType(lt, rt)
            y = -y // 2026-12-24: N64 needs the same flip (user saw its stick inverted outside RetroArch)
            if (mode == ControllerMode.GC && lt > 600 && rt > 600) {
                restLt = minOf(restLt, lt)
                restRt = minOf(restRt, rt)
                lt = calibrateTrigger(lt, restLt)
                rt = calibrateTrigger(rt, restRt)
            }
            val buttons = (buf[13].toInt() and 0xFF) or ((buf[14].toInt() and 0xFF) shl 8)

            // Log only real input changes, so an untouched controller doesn't fill the screen.
            val now = SystemClock.elapsedRealtime()
            // A held button or stick counts as use, not only a change.
            if (buttons != 0 || intArrayOf(x, y, cx, cy, lt, rt).any { kotlin.math.abs(it) > 3_000 }) lastPadUsedMs = now
            val state = intArrayOf(buttons, x, y, cx, cy, lt, rt)
            val previous = lastLogged
            val worthLogging = previous == null || previous[0] != buttons ||
                (1..6).any { kotlin.math.abs(previous[it] - state[it]) > 1_000 }
            if (worthLogging && (now - lastLogAtMs >= 500 || previous == null || previous[0] != buttons)) {
                log(
                    "REPORT #$packetsSeen buttons=0x${buttons.toString(16)} " +
                        "x=$x y=$y cx=$cx cy=$cy lt=$lt rt=$rt"
                )
                lastLogged = state
                lastLogAtMs = now
            }

            fun moved(a: Int, b: Int) = kotlin.math.abs(a - b) > AXIS_DEADZONE
            val changed = buttons != lastSentButtons ||
                moved(x, lastSentX) || moved(y, lastSentY) ||
                moved(cx, lastSentCx) || moved(cy, lastSentCy) ||
                moved(lt, lastSentLt) || moved(rt, lastSentRt)

            if (changed) {
                // Replace a waiting report only if its buttons are the same, so a quick tap is never lost.
                if (reportQueue.peekLast()?.get(0) == buttons) reportQueue.pollLast()
                reportQueue.offer(intArrayOf(buttons, x, y, cx, cy, lt, rt))
                lastSentButtons = buttons
                lastSentX = x; lastSentY = y
                lastSentCx = cx; lastSentCy = cy
                lastSentLt = lt; lastSentRt = rt
            }
    }

    private fun injectLoop() {
        while (running) {
            val r = runCatching {
                reportQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.getOrNull() ?: continue
            // A report that was not delivered must not count as sent.
            runCatching { injector?.sendReport(r[0], r[1], r[2], r[3], r[4], r[5], r[6]) }
                .onSuccess { if (it == null) lastSentButtons = -1 }
                .onFailure { lastSentButtons = -1; log("inject failed: ${it.message}") }
        }
    }

    private fun le16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun log(msg: String) {
        Log.d(TAG, msg)
        val line = "$msg\n"
        synchronized(logHistory) {
            logHistory.append(line)
            if (logHistory.length > 20000) logHistory.delete(0, logHistory.length - 20000)
        }
        logListener?.invoke(line)
    }

    override fun onDestroy() {
        permissionHandler.removeCallbacksAndMessages(null)
        stopSession()
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        runCatching { unregisterReceiver(usbAttachReceiver) }
        runCatching { unregisterReceiver(usbDetachReceiver) }
        runCatching { unregisterReceiver(testRumbleReceiver) }
        runCatching { injector?.destroy() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true) }
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        super.onDestroy()
    }
}

@Suppress("DEPRECATION")
private inline fun <reified T : android.os.Parcelable> Intent.getParcelableExtraCompat(key: String): T? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(key, T::class.java)
    } else {
        getParcelableExtra(key)
    }
}
