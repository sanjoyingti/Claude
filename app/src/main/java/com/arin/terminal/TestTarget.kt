package com.arin.terminal

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Where a built APK is tested, asked before every automated test:
 *  1. Virtual Master emulator (the on-device VM, picked automatically when it's running and reachable by adb),
 *  2. this phone over Wireless debugging,
 *  3. GitHub's emulator (only when there is source code to build there),
 *  4. no test — the APK is only saved to Downloads.
 *
 * Before asking, Arin looks for test devices by itself: `adb devices -l`, `adb mdns services` plus Android's own
 * network discovery for every `_adb-tls-connect._tcp` Wireless debugging endpoint (connected automatically, no IP to
 * type), and PackageManager for an installed Virtual Master.
 */
object TestTarget {
    enum class Choice { VIRTUAL, PHONE, GITHUB, DOWNLOADS }

    /** A device adb can see. [virtual] = an emulator / VM (not this phone itself). */
    data class Device(val serial: String, val state: String, val model: String, val virtual: Boolean) {
        val online get() = state == "device"
    }

    data class Detection(
        /** Virtual Master's package when it is installed on this phone. */
        val virtualMaster: String?,
        val devices: List<Device>,
        /** What to turn on before this phone can be tested on (null = ready). */
        val phoneNotReady: String?,
    ) {
        val virtualDevice get() = devices.firstOrNull { it.virtual && it.online }
        val phoneDevice get() = devices.firstOrNull { !it.virtual && it.online }
    }

    /** The question on screen right now (shown over every tab by [TestTargetDialog]). */
    class Ask(
        val appName: String,
        val savedName: String?,
        val hasSource: Boolean,
        val detection: Detection,
        internal val answer: CompletableDeferred<Choice>,
    ) {
        fun pick(c: Choice) { answer.complete(c) }
    }

    var ask by mutableStateOf<Ask?>(null)
        private set

    /** One question at a time; a second build waits for the first answer. */
    private val asking = Mutex()

    /** Package names Virtual Master is published under. */
    val VIRTUAL_MASTER_PACKAGES = listOf("com.clone.android.dual.space", "com.virtual.master")

    fun virtualMasterInstalled(c: Context): String? = VIRTUAL_MASTER_PACKAGES.firstOrNull { p ->
        runCatching {
            @Suppress("DEPRECATION")
            c.packageManager.getPackageInfo(p, 0)
            true
        }.getOrDefault(false)
    }

    /** Every Wireless debugging (`_adb-tls-connect._tcp`) endpoint on this network, as host:port. */
    @Suppress("DEPRECATION")
    suspend fun discoverEndpoints(c: Context, timeoutMs: Long = 5_000): List<String> {
        val nsd = c.getSystemService(NsdManager::class.java) ?: return emptyList()
        val found = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(serviceType: String) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { if (cont.isActive) cont.resume(Unit) }
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onServiceLost(service: NsdServiceInfo) {}
                    override fun onServiceFound(service: NsdServiceInfo) {
                        runCatching {
                            nsd.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    val host = info.host?.hostAddress?.substringBefore('%') ?: return
                                    found += (if (host.contains(':')) "[$host]" else host) + ":" + info.port
                                }
                            })
                        }
                    }
                }
                runCatching { nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener) }
                    .onFailure { if (cont.isActive) cont.resume(Unit) }
                cont.invokeOnCancellation { runCatching { nsd.stopServiceDiscovery(listener) } }
            }
        }
        return found.toList()
    }

    /**
     * Looks for test devices: connects to every Wireless debugging endpoint found (Android's discovery and
     * `adb mdns services`), then lists `adb devices -l`. A device whose build fingerprint differs from this phone's (or an
     * emulator-* / qemu one) is a virtual device such as Virtual Master's VM.
     */
    suspend fun detect(c: Context): Detection {
        val vm = virtualMasterInstalled(c)
        val phoneNotReady = DeviceTest.reminder(c)
        if (!Linux.installed(c)) return Detection(vm, emptyList(), phoneNotReady ?: "Linux isn't installed (Settings → Linux).")
        val endpoints = discoverEndpoints(c).filter { Regex("""^[\w.:\[\]-]+:\d+$""").matches(it) }
        val own = DeviceTest.findPort(c, "_adb-tls-connect._tcp", timeoutMs = 4_000)?.let { "127.0.0.1:$it" }
        val connects = (listOfNotNull(own) + endpoints + "127.0.0.1:5555").distinct()
            .joinToString("\n") { "timeout 6 adb connect '$it' >/dev/null 2>&1" }
        val script = DeviceTest.ADB_SETUP + """
            $connects
            adb mdns services 2>/dev/null | awk '/_adb-tls-connect\._tcp/ {print ${'$'}NF}' | while read ep; do
              case "${'$'}ep" in *:*) timeout 6 adb connect "${'$'}ep" >/dev/null 2>&1;; esac
            done
            adb devices -l 2>/dev/null | tail -n +2 | while read s st rest; do
              [ -n "${'$'}s" ] || continue
              fp=""; model=""; qemu=""
              if [ "${'$'}st" = device ]; then
                fp=${'$'}(timeout 6 adb -s "${'$'}s" shell getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
                model=${'$'}(timeout 6 adb -s "${'$'}s" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
                qemu=${'$'}(timeout 6 adb -s "${'$'}s" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r')
              fi
              echo "ARIN_DEV ${'$'}s|${'$'}st|${'$'}fp|${'$'}model|${'$'}qemu"
            done
        """.trimIndent()
        val out = runCatching { Linux.run(c, script, timeoutMs = 2 * 60_000L).combined() }.getOrDefault("")
        val hostFp = android.os.Build.FINGERPRINT
        val devices = out.lines().filter { it.startsWith("ARIN_DEV ") }.map { l ->
            val p = l.removePrefix("ARIN_DEV ").split('|')
            val serial = p.getOrElse(0) { "" }
            val fp = p.getOrElse(2) { "" }
            val virtual = serial.startsWith("emulator-") || p.getOrElse(4) { "" } == "1" ||
                (fp.isNotBlank() && fp != hostFp && serial != own)
            Device(serial, p.getOrElse(1) { "" }, p.getOrElse(3) { "" }, virtual)
        }.filter { it.serial.isNotBlank() }
        return Detection(vm, devices, phoneNotReady)
    }

    /**
     * Asks where to test [appName] (its APK is already saved as [savedName]). Waits for the answer; with no answer in
     * 15 minutes it skips the test (the APK is in Downloads either way).
     */
    suspend fun choose(c: Context, appName: String, savedName: String?, hasSource: Boolean): Pair<Choice, Detection> {
        val detection = runCatching { detect(c) }.getOrElse { Detection(virtualMasterInstalled(c), emptyList(), DeviceTest.reminder(c)) }
        return asking.withLock {
            val a = Ask(appName, savedName, hasSource, detection, CompletableDeferred())
            ask = a
            try {
                (withTimeoutOrNull(15 * 60_000L) { a.answer.await() } ?: Choice.DOWNLOADS) to detection
            } finally {
                if (ask === a) ask = null
            }
        }
    }

    /** A Virtual Master test started from an APK card: running, and what it found (per APK path). */
    data class VmTest(val running: Boolean, val text: String)

    val vmTests = androidx.compose.runtime.mutableStateMapOf<String, VmTest>()

    /**
     * The APK card's "Test in Virtual Master": finds the VM, installs [apk] there, opens it, watches logcat for 10
     * seconds and taps around. Runs in the app's scope (keeps going when the chat scrolls or closes).
     */
    fun testInVirtualMaster(c: Context, card: java.io.File, saved: android.net.Uri? = null) {
        val key = card.absolutePath
        if (vmTests[key]?.running == true) return
        vmTests[key] = VmTest(true, "Looking for the Virtual Master VM…")
        com.arin.ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // The APK only lives in Downloads now: a temporary copy for adb, removed after the test.
            val temp = if (card.isFile || saved == null) null else runCatching {
                java.io.File(java.io.File(c.cacheDir, "vm-test").apply { mkdirs() }, card.name).also { f ->
                    c.contentResolver.openInputStream(saved)?.use { i -> f.outputStream().use { i.copyTo(it) } }
                }
            }.getOrNull()
            val apk = temp ?: card
            val text = runCatching {
                if (!apk.isFile) return@runCatching "Couldn't read the APK to test it."
                val pkg = c.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName
                    ?: return@runCatching "Couldn't read the app's package name from the APK."
                val d = detect(c)
                val vm = d.virtualDevice ?: return@runCatching "ℹ️ ${vmHelp(d)}"
                vmTests[key] = VmTest(true, "Testing on ${vm.model.ifBlank { vm.serial }}…")
                val r = DeviceTest.run(c, apk, pkg, vm.serial)
                when (r.kind) {
                    DeviceTest.Kind.PASS -> "✅ Tested in Virtual Master: it installed, opened, logcat showed no crash for 10 seconds, and tapping around didn't crash it."
                    DeviceTest.Kind.CRASH -> "⚠️ In Virtual Master it opened but crashed: ${r.detail.take(200)}"
                    DeviceTest.Kind.INSTALL_FAILED, DeviceTest.Kind.NEEDS_PAIRING -> "🛑 Stopped after ${AdbGuard.MAX_TRIES} tries: ${r.detail.take(200)}"
                    DeviceTest.Kind.NOT_READY, DeviceTest.Kind.ERROR -> "ℹ️ Couldn't test it: ${r.detail.take(200)}"
                }
            }.getOrElse { "ℹ️ Couldn't test it: ${it.message}" }
            temp?.delete()
            vmTests[key] = VmTest(false, text)
        }
    }

    /** Runs the test that was chosen; null when no automated test runs here (GitHub, or Downloads only). */
    suspend fun runChosen(c: Context, choice: Choice, d: Detection, apk: java.io.File, pkg: String): DeviceTest.Result? = when (choice) {
        Choice.VIRTUAL -> d.virtualDevice?.let { DeviceTest.run(c, apk, pkg, it.serial) }
            ?: DeviceTest.Result(DeviceTest.Kind.NOT_READY, vmHelp(d))
        Choice.PHONE -> DeviceTest.run(c, apk, pkg)
        Choice.GITHUB, Choice.DOWNLOADS -> null
    }

    /** Why the Virtual Master VM can't be used yet, and what to do. */
    fun vmHelp(d: Detection): String =
        if (d.virtualMaster == null) "Virtual Master isn't installed on this phone, and no other virtual device answered adb."
        else "Virtual Master is installed, but its VM didn't answer adb: start the VM, turn on Developer options → " +
            "USB debugging / Wireless debugging (or ADB) inside it, then test again. You can also import the APK there: " +
            "Virtual Master → Import → Files → Downloads."

    /** A line for the chat about what was found. */
    fun describe(d: Detection): String {
        val vm = d.virtualDevice
        return when {
            vm != null -> "Virtual device found: ${vm.model.ifBlank { vm.serial }} (${vm.serial})."
            d.virtualMaster != null -> "Virtual Master is installed, but its VM isn't reachable by adb (turn on ADB / Wireless debugging inside the VM)."
            else -> "No Virtual Master VM found."
        } + " " + (if (d.phoneDevice != null || d.phoneNotReady == null) "This phone: ready for Wireless debugging." else "This phone: ${d.phoneNotReady}")
    }
}
