package com.vanzetta.raphnetbridge

import android.util.Log

private const val TAG = "RaphnetInjector"

/**
 * Instantiated by Shizuku via reflection in a process it spawns under the ADB shell UID
 * (no-arg constructor required — Shizuku's contract, not ours). That UID is the only one
 * confirmed able to open /dev/uinput on this device (same constraint as the sibling
 * 8bitdo-xbox-bridge project).
 */
class GamepadInjectorService : IGamepadInjector.Stub() {

    private external fun nativeOpenUinput(name: String): Int
    private external fun nativeCloseUinput(fd: Int)
    private external fun nativeSendReport(
        fd: Int, buttonBits: Int, x: Int, y: Int, cx: Int, cy: Int, lt: Int, rt: Int,
    )
    private external fun nativePollFFEvent(fd: Int, timeoutMs: Int): Int

    companion object {
        init {
            System.loadLibrary("raphnetuinput")
        }
    }

    @Volatile private var uinputFd: Int = -1
    private var openName = ""

    // Calls arrive on separate Binder threads. Sending and rumble polling share the device; recreating or
    // closing it (layout or mode switch) must wait for them, or they would use a closed or reused fd.
    private val deviceLock = java.util.concurrent.locks.ReentrantReadWriteLock(true)
    private fun <T> using(block: () -> T): T { deviceLock.readLock().lock(); try { return block() } finally { deviceLock.readLock().unlock() } }
    private fun <T> replacing(block: () -> T): T { deviceLock.writeLock().lock(); try { return block() } finally { deviceLock.writeLock().unlock() } }

    // Same orphan-process risk as GipBridge's injector: Shizuku spawns a fresh process on
    // the next bind rather than reaping an old one left behind by an abnormal host exit
    // (force-stop, OOM kill). Kill any same-UID siblings before creating a new uinput
    // device, so a stale device never lingers alongside the fresh one.
    private fun killStaleSiblings() {
        val myPid = android.os.Process.myPid()
        runCatching {
            val proc = ProcessBuilder(
                "sh", "-c",
                "for p in \$(pidof com.vanzetta.raphnetbridge:injector); do " +
                    "[ \"\$p\" != \"$myPid\" ] && kill -9 \"\$p\"; done",
            ).redirectErrorStream(true).start()
            proc.waitFor()
        }.onFailure { Log.e(TAG, "killStaleSiblings failed: ${it.message}") }
    }

    init {
        killStaleSiblings()
        // Device is opened lazily via openDevice(), not here — the caller decides the name
        // (N64 vs GC mode, see RaphnetBridgeService), and Linux uinput needs the real name up
        // front at creation time, unlike a no-arg constructor Shizuku's contract requires here.
    }

    override fun openDevice(name: String): Unit = replacing {
        // uinput fixes a device's name for its fd's lifetime — a mode switch means close (if
        // one's already open) then recreate under the new name, not rename in place.
        if (uinputFd >= 0 && name == openName) return@replacing // same controller: reuse it, never recreate
        if (uinputFd >= 0) {
            nativeCloseUinput(uinputFd)
            uinputFd = -1
        }
        openName = name
        // Name must NOT contain the substring "Virtual" -- RetroArch's Android input driver
        // (input/drivers/android_input.c) hardcodes a special case that relabels any device
        // whose name contains "Virtual" as "SHIELD Virtual Controller" (meant for the
        // Shield remote's NVIDIA-button/CEC virtual device) — confirmed as a real bug hit
        // and fixed once already in the sibling 8bitdo-xbox-bridge project.
        uinputFd = runCatching { nativeOpenUinput(name) }.getOrElse { -1 }
        Log.d(TAG, "uinput gamepad '$name' fd=$uinputFd")
    }

    override fun sendReport(buttons: Int, x: Int, y: Int, cx: Int, cy: Int, lt: Int, rt: Int): Unit = using {
        if (uinputFd >= 0) nativeSendReport(uinputFd, buttons, x, y, cx, cy, lt, rt)
    }

    // Rumble does NOT go through force feedback on the pretend controller: removing such a device can hang or
    // crash this Shield's 4.9 kernel. Moonlight logs every rumble request, so the shell process reads that.
    private val rumbleEvents = java.util.concurrent.LinkedBlockingQueue<Int>(1) // only the newest request matters
    @Volatile private var rumbleReader: Thread? = null
    @Volatile private var rumbleProcess: Process? = null

    @Synchronized
    private fun startRumbleReader() {
        if (rumbleReader?.isAlive == true) return
        rumbleReader = kotlin.concurrent.thread(name = "moonlight-rumble", isDaemon = true) {
            val startSeconds = System.currentTimeMillis() / 1000.0
            val line = Regex("""^\s*(\d+\.\d+).*Rumble on gamepad 0: ([0-9a-f]{4}) ([0-9a-f]{4})""")
            runCatching {
                val proc = ProcessBuilder("logcat", "-v", "epoch", "-T", "1", "-s", "com.limelight.LimeLog:I")
                    .redirectErrorStream(true).start()
                rumbleProcess = proc
                proc.inputStream.bufferedReader().forEachLine { text ->
                    val m = line.find(text) ?: return@forEachLine
                    if (m.groupValues[1].toDouble() < startSeconds) return@forEachLine // old request
                    val on = m.groupValues[2] != "0000" || m.groupValues[3] != "0000"
                    keepNewest(if (on) 1 else 0)
                }
            }.onFailure { Log.e(TAG, "rumble reader failed: ${it.message}") }
            keepNewest(0) // never leave the motor running
        }
    }

    private fun keepNewest(value: Int) { while (!rumbleEvents.offer(value)) rumbleEvents.poll() }

    override fun pollForceFeedback(timeoutMs: Int): Int {
        if (uinputFd < 0) return -1
        startRumbleReader()
        return rumbleEvents.poll(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS) ?: -2
    }

    override fun closeDevice(): Unit = replacing {
        rumbleEvents.clear() // nothing stale may replay on reconnect
        if (uinputFd >= 0) {
            nativeCloseUinput(uinputFd)
            uinputFd = -1
        }
    }

    @Volatile private var lastStreaming = false

    // A failed or empty check keeps the last answer, so a hiccup doesn't drop the controller mid-stream.
    override fun isMoonlightStreaming(): Boolean = runCatching {
        val proc = ProcessBuilder("sh", "-c", "dumpsys activity activities | grep -m1 mResumedActivity")
            .redirectErrorStream(true).start()
        val line = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        if (line.isNotBlank()) lastStreaming = line.contains("com.limelight/.Game")
        lastStreaming
    }.getOrDefault(lastStreaming)

    override fun destroy() {
        rumbleProcess?.destroy()
        closeDevice()
    }
}
