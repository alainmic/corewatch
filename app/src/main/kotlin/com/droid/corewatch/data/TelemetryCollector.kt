// Copyright 2026 The Corewatch Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.corewatch.data

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.hardware.usb.UsbManager
import android.location.LocationManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.ScanResult
import android.net.wifi.WifiAvailableChannel
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.os.StatFs
import android.os.storage.StorageManager
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.InputDevice
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.Inet4Address
import java.net.Inet6Address
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Unprivileged hardware telemetry collector reading Android system services (`PowerManager`,
 * `BatteryManager`, `DisplayManager`, `ActivityManager`, `TrafficStats`) and world-readable
 * Linux sysfs/procfs nodes (`/sys/devices/system/cpu/cpufreq`, `/sys/class/thermal`,
 * `/sys/class/hwmon`, `/proc/meminfo`).
 */
class TelemetryCollector(
    private val context: Context,
    private val cpuSysfsRoot: File = File("/sys/devices/system/cpu"),
    private val thermalSysfsRoot: File = File("/sys/class/thermal"),
    private val hwmonSysfsRoot: File = File("/sys/class/hwmon"),
    private val procMemInfoFile: File = File("/proc/meminfo"),
    private val drmSysfsRoot: File = File("/sys/class/drm"),
    private val accelSysfsRoot: File = File("/sys/class/accel"),
    private val procCpuInfoFile: File = File("/proc/cpuinfo"),
    private val procPsiMemoryFile: File = File("/proc/pressure/memory"),
    private val procVmstatFile: File = File("/proc/vmstat"),
    private val usbSysfsRoot: File = File("/sys/bus/usb/devices"),
    private val netSysfsRoot: File = File("/sys/class/net"),
    val vrrAndFrameTracker: VrrAndFrameWindowTracker = VrrAndFrameWindowTracker(
        selfPackageName = context.packageName,
    ),
) : AutoCloseable {
    private enum class GpuSysfsBackend {
        XE,
        I915,
        KGSL,
        NONE,
    }

    internal interface A2dpProxyAdapter {
        fun connectedDevices(): List<BluetoothDevice>
        fun queryCodecStatus(device: BluetoothDevice): CachedA2dpCodecInfo?
    }

    internal data class CachedA2dpCodecInfo(
        val codecType: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val channelMode: Int,
        val codecSpecific1: Long,
        val selectableSummary: String?,
    )

    internal class WifiDumpsysLineFilter(private val maxChars: Int = WIFI_DUMPSYS_MAX_CHARS) {
        private var countrySummaryLines = 0
        private var chan6gLines = 0
        private var res6gLines = 0
        private var iwlwifiLines = 0
        private val recentDriverCountryLines = ArrayDeque<String>(RECENT_DRIVER_COUNTRY_LIMIT)

        fun accept(line: String, sb: StringBuilder): Boolean {
            val matchCountrySummary =
                line.contains("mDriverCountryCode:", ignoreCase = true) ||
                    line.contains("mOverrideCountryCode:", ignoreCase = true) ||
                    line.contains("mTelephonyCountryCode:", ignoreCase = true) ||
                    line.contains("DefaultCountryCode(", ignoreCase = true)
            val matchCountry =
                !matchCountrySummary && line.contains("mCountryCodeFromDriver", ignoreCase = true)
            val match6gChan = line.contains("SupportedChannelListIn6g")
            val match6gRes =
                line.contains("config_wifi6ghzSupport", ignoreCase = true) ||
                    line.contains("config_wifiSoftap6ghzSupported", ignoreCase = true)
            val matchDriver = line.contains("iwlwifi", ignoreCase = true)

            if (matchCountry) {
                val countryCap = if (match6gChan) 1_536 else 512
                val boundedCountry = if (line.length > countryCap) line.substring(0, countryCap) else line
                if (recentDriverCountryLines.size >= RECENT_DRIVER_COUNTRY_LIMIT) {
                    recentDriverCountryLines.removeFirst()
                }
                recentDriverCountryLines.addLast(boundedCountry)
            }

            val takeCountrySummary = matchCountrySummary && countrySummaryLines < 16
            val take6gChan = match6gChan && chan6gLines < 16
            val take6gRes = match6gRes && res6gLines < 16
            val takeDriver = matchDriver && iwlwifiLines < 2
            if (takeCountrySummary || take6gChan || take6gRes || takeDriver) {
                if (takeCountrySummary) countrySummaryLines++
                if (take6gChan) chan6gLines++
                if (take6gRes) res6gLines++
                if (takeDriver) iwlwifiLines++
                val lineCap = if (take6gChan) 1_536 else 512
                val bounded = if (line.length > lineCap) line.substring(0, lineCap) else line
                appendBoundedLine(sb, bounded, maxChars)
            }
            return true
        }

        fun finish(sb: StringBuilder) {
            for (line in recentDriverCountryLines) {
                if (!appendBoundedLine(sb, line, maxChars)) break
            }
            recentDriverCountryLines.clear()
        }

        private companion object {
            private const val RECENT_DRIVER_COUNTRY_LIMIT = 8
        }
    }

    private val unreadablePaths: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val gpuActualFreqRing = FloatRingBuffer(60)
    private var cachedGpuBackend: GpuSysfsBackend? = null
    private var cachedXeThrottleReasonFiles: List<String>? = null
    private var cachedAccelDevNode: String? = null
    private var drmConnectorsUnreadable: Boolean = false
    private val totalNetRateTracker = InterfaceRateTracker()
    private val wifiRateTracker = InterfaceRateTracker()
    private val ethernetRateTracker = InterfaceRateTracker()
    @Volatile
    private var latestWifiNetwork: Network? = null
    @Volatile
    private var latestWifiTransportInfo: WifiInfo? = null
    private val latestEthernetNetworks: MutableSet<Network> = ConcurrentHashMap.newKeySet()
    private val registrationLock = Any()
    private val privilegedCacheLock = Any()
    private val closed = AtomicBoolean(false)
    private var networkCallbacksRegistered: Boolean = false
    private var registeredConnectivityManager: ConnectivityManager? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var ethernetNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val isEmulatorBuild: Boolean by lazy {
        val hw = (Build.HARDWARE ?: "").lowercase(java.util.Locale.US)
        val fp = (Build.FINGERPRINT ?: "").lowercase(java.util.Locale.US)
        val prod = (Build.PRODUCT ?: "").lowercase(java.util.Locale.US)
        hw.contains("ranchu") || hw.contains("goldfish") || hw.contains("cuttlefish") ||
            fp.contains("generic") || prod.contains("sdk_gphone") || prod.contains("emulator")
    }
    private var lastLegacyWifiPollElapsedMs: Long = 0L
    private var cachedLegacyWifiInfo: WifiInfo? = null
    private var wifiScanCallbackRegistered: Boolean = false
    private var registeredWifiManager: WifiManager? = null
    private var wifiScanCallback: WifiManager.ScanResultsCallback? = null
    @Volatile
    private var wifiScanResultsDirty: Boolean = true
    @Volatile
    private var lastWifiCapSampleElapsedMs: Long = 0L
    @Volatile
    private var cachedWifiCapabilities: WifiRadioCapabilities = WifiRadioCapabilities()
    @Volatile
    private var cachedWifiCapHasLocationPerm: Boolean? = null
    @Volatile
    private var cachedWifiCapHasDumpPerm: Boolean? = null
    @Volatile
    private var lastWifiScanSampleElapsedMs: Long = 0L
    @Volatile
    private var cachedWifiScanSnapshot: WifiScanTelemetrySnapshot = WifiScanTelemetrySnapshot()
    @Volatile
    private var lastWifiDumpsysSampleElapsedMs: Long = 0L
    @Volatile
    private var wifiDumpsysRefreshInFlight: Boolean = false
    @Volatile
    private var wifiDumpDenied: Boolean = false
    @Volatile
    private var cachedDumpsysWifiMeta: WifiDumpsysRegMetadata = WifiDumpsysRegMetadata()
    @Volatile
    private var cachedWifiOverlayFlags: Pair<Boolean?, Boolean?>? = null
    @Volatile
    private var cachedWifiKernelDriver: String? = null
    @Volatile
    private var latestBeaconCountry80211d: String? = null
    @Volatile
    private var a2dpProxy: BluetoothA2dp? = null
    private var a2dpAdapter: BluetoothAdapter? = null
    private var a2dpProxyRequested: Boolean = false
    private var a2dpReceiverRegistered: Boolean = false
    private var a2dpBroadcastReceiver: BroadcastReceiver? = null
    @Volatile
    private var a2dpCodecStatusDenied: Boolean = false
    @Volatile
    private var a2dpCodecDirty: Boolean = true
    @Volatile
    private var lastProbedA2dpDevice: BluetoothDevice? = null
    @Volatile
    private var cachedA2dpCodecInfo: CachedA2dpCodecInfo? = null
    @Volatile
    private var lastBtStackSampleElapsedMs: Long = 0L
    @Volatile
    private var btStackRefreshInFlight: Boolean = false
    @Volatile
    private var btStackDumpDenied: Boolean = false
    @Volatile
    private var cachedBtDumpsysText: String = ""
    @Volatile
    private var btDumpsysGeneration: Long = 0L
    @Volatile
    private var cachedAudioDropStats: BluetoothAudioDropStats = BluetoothAudioDropStats()
    private val btStackExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "corewatch-bt-stack").apply { isDaemon = true }
    }
    @Volatile
    private var cachedLogcatCodecKey: String = ""
    @Volatile
    private var cachedLogcatCodecSnapshot: BluetoothAudioCodecSnapshot? = null
    private var lastCpuSampleElapsedMs: Long = 0L
    private val lastCoreIdleTimeUs = HashMap<Int, Long>()
    private var discoveredCoreIndices: List<Int>? = null
    private val cachedStaticCoreAttrs = HashMap<Int, Map<String, String>>()
    private val cachedCpuIdleFiles = HashMap<Int, List<File>>()
    private var lastGpuSampleElapsedMs: Long = 0L
    private var lastGpuIdleTimeMs: Long = -1L
    private var cachedGpuDrmVersion: DrmVersionInfo? = null
    private var gpuDrmVersionProbed: Boolean = false
    private var lastNpuSampleElapsedMs: Long = 0L
    private var lastNpuBusyTimeUs: Long = -1L
    private var lastNpuHeartbeat: Long = -1L
    private var cachedNpuDrmVersion: DrmVersionInfo? = null
    private var cachedIvpuStaticParams: IvpuParamInfo? = null
    private var npuDrmProbed: Boolean = false
    private var thermalSysfsReadable: Boolean? = null
    private var hwmonSysfsReadable: Boolean? = null
    private var cachedCpuModelName: String? = null
    private val usbHotplugTracker = UsbHotplugTracker()
    private var usbListenersRegistered: Boolean = false
    private var usbBroadcastReceiver: BroadcastReceiver? = null
    private var usbInputListener: InputManager.InputDeviceListener? = null
    private var usbAudioCallback: AudioDeviceCallback? = null
    @Volatile
    private var usbTopologyDirty: Boolean = true
    @Volatile
    private var usbDumpsysDirty: Boolean = true
    @Volatile
    private var lastUsbSampleElapsedMs: Long = 0L
    @Volatile
    private var cachedUsbSnapshot: UsbPeripheralTelemetrySnapshot = UsbPeripheralTelemetrySnapshot()
    @Volatile
    private var lastUsbDumpsysSampleElapsedMs: Long = 0L
    @Volatile
    private var usbDumpsysRefreshInFlight: Boolean = false
    @Volatile
    private var usbDumpDenied: Boolean = false
    @Volatile
    private var cachedUsbDumpsysText: String = ""
    private val graphicsStatsExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "corewatch-gfx-stats").apply { isDaemon = true }
    }
    private val systemDumpExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "corewatch-sys-dump").apply { isDaemon = true }
    }
    private val processWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "corewatch-proc-watchdog").apply { isDaemon = true }
    }
    private val activeProcesses: MutableSet<Process> = ConcurrentHashMap.newKeySet()
    @Volatile
    private var lastThermalDumpSampleElapsedMs: Long = 0L
    @Volatile
    private var thermalDumpRefreshInFlight: Boolean = false
    @Volatile
    private var cachedThermalServiceSensors: List<ThermalSensorReading> = emptyList()
    @Volatile
    private var thermalDumpDenied: Boolean = false
    @Volatile
    private var lastExitInfoDumpSampleElapsedMs: Long = 0L
    @Volatile
    private var exitInfoDumpRefreshInFlight: Boolean = false
    @Volatile
    private var exitInfoDumpDenied: Boolean = false
    @Volatile
    private var cachedExitInfoDumpText: String = ""
    @Volatile
    private var cachedExitInfoDumpValid: Boolean = false
    @Volatile
    private var lastGfxStatsSampleElapsedMs: Long = 0L
    @Volatile
    private var gfxStatsRefreshInFlight: Boolean = false
    @Volatile
    private var graphicsStatsDumpDenied: Boolean = false
    @Volatile
    private var gfxStatsGeneration: Long = 0L
    @Volatile
    var lastTrimLevelLabel: String = "Normal"

    internal var displayVsyncRateExtractor: ((android.view.Display.Mode) -> Float?)? = null
    internal var displayArrSupportExtractor: ((android.view.Display) -> Boolean?)? = null
    internal var testA2dpProxyAdapter: A2dpProxyAdapter? = null
    internal var fileOpenObserverForTesting: ((String) -> Unit)? = null

    internal fun isPathMarkedUnreadable(file: File): Boolean = file.path in unreadablePaths

    internal fun notifyA2dpConnectionChangedForTesting() {
        onA2dpConnectionOrProxyChanged()
    }

    private fun hasDumpPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.DUMP) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun isLocationServicesEnabled(): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { lm?.isLocationEnabled ?: true }.getOrDefault(true)
        } else {
            true
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val cm: ConnectivityManager?
        val wifiCb: ConnectivityManager.NetworkCallback?
        val ethCb: ConnectivityManager.NetworkCallback?
        val wm: WifiManager?
        val scanCb: WifiManager.ScanResultsCallback?
        val btAdapter: BluetoothAdapter?
        val proxy: BluetoothA2dp?
        val btRx: BroadcastReceiver?
        val usbRx: BroadcastReceiver?
        val inputListener: InputManager.InputDeviceListener?
        val audioCb: AudioDeviceCallback?
        val procs: List<Process>
        synchronized(registrationLock) {
            cm = registeredConnectivityManager
            wifiCb = wifiNetworkCallback
            ethCb = ethernetNetworkCallback
            registeredConnectivityManager = null
            wifiNetworkCallback = null
            ethernetNetworkCallback = null

            wm = registeredWifiManager
            scanCb = wifiScanCallback
            registeredWifiManager = null
            wifiScanCallback = null

            btAdapter = a2dpAdapter
            proxy = a2dpProxy
            a2dpAdapter = null
            a2dpProxy = null

            btRx = a2dpBroadcastReceiver
            a2dpBroadcastReceiver = null

            usbRx = usbBroadcastReceiver
            usbBroadcastReceiver = null
            inputListener = usbInputListener
            usbInputListener = null
            audioCb = usbAudioCallback
            usbAudioCallback = null

            procs = activeProcesses.toList()
            activeProcesses.clear()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wifiCb?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
            ethCb?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scanCb?.let { cb -> runCatching { wm?.unregisterScanResultsCallback(cb) } }
        }
        if (btAdapter != null && proxy != null) {
            runCatching { btAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
        }
        btRx?.let { rx -> runCatching { appCtx.unregisterReceiver(rx) } }
        usbRx?.let { rx -> runCatching { appCtx.unregisterReceiver(rx) } }
        inputListener?.let { listener ->
            runCatching {
                (appCtx.getSystemService(Context.INPUT_SERVICE) as? InputManager)
                    ?.unregisterInputDeviceListener(listener)
            }
        }
        audioCb?.let { cb ->
            runCatching {
                (appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                    ?.unregisterAudioDeviceCallback(cb)
            }
        }

        procs.forEach { proc -> runCatching { proc.destroyForcibly() } }
        AccelIoctlBridge.closeMetricStreamer()
        btStackExecutor.shutdownNow()
        graphicsStatsExecutor.shutdownNow()
        systemDumpExecutor.shutdownNow()
        processWatchdog.shutdownNow()
        synchronized(privilegedCacheLock) {
            cachedBtDumpsysText = ""
            btDumpsysGeneration++
            cachedLogcatCodecKey = ""
            cachedLogcatCodecSnapshot = null
            cachedAudioDropStats = BluetoothAudioDropStats()
            cachedUsbDumpsysText = ""
            usbTopologyDirty = true
            usbDumpsysDirty = true
            cachedDumpsysWifiMeta = WifiDumpsysRegMetadata()
            latestBeaconCountry80211d = null
            cachedWifiScanSnapshot = WifiScanTelemetrySnapshot()
            cachedWifiCapabilities = WifiRadioCapabilities()
            cachedWifiCapHasLocationPerm = null
            cachedWifiCapHasDumpPerm = null
            cachedThermalServiceSensors = emptyList()
            cachedExitInfoDumpText = ""
            cachedExitInfoDumpValid = false
            vrrAndFrameTracker.clearGraphicsStatsState()
        }
    }

    private fun runBoundedCommand(
        command: List<String>,
        maxLines: Int,
        maxChars: Int,
        timeoutMs: Long = 5_000L,
    ): String = runBoundedCommandLines(command, maxLines, maxChars, timeoutMs) { line, sb ->
        appendBoundedLine(sb, line, maxChars)
    }

    private fun runBoundedCommandLines(
        command: List<String>,
        maxLines: Int,
        maxChars: Int,
        timeoutMs: Long = 5_000L,
        onFinish: ((StringBuilder) -> Unit)? = null,
        onLine: (String, StringBuilder) -> Boolean,
    ): String {
        if (closed.get()) return ""
        val proc = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val registered = synchronized(registrationLock) {
            if (closed.get()) {
                false
            } else {
                activeProcesses.add(proc)
                true
            }
        }
        if (!registered) {
            runCatching { proc.destroyForcibly() }
            return ""
        }
        val watchdogTask = runCatching {
            processWatchdog.schedule(
                { runCatching { proc.destroyForcibly() } },
                timeoutMs,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
        if (watchdogTask == null || closed.get()) {
            watchdogTask?.cancel(false)
            activeProcesses.remove(proc)
            runCatching { proc.destroyForcibly() }
            return ""
        }
        var stoppedEarly = false
        val perLineCap = minOf(maxChars, 16_384).coerceAtLeast(1)
        return try {
            val sb = StringBuilder(minOf(maxChars, 16_384))
            proc.inputStream.bufferedReader().use { reader ->
                var linesRead = 0
                while (linesRead < maxLines && sb.length < maxChars && !closed.get()) {
                    val line = readBoundedLine(reader, perLineCap) { closed.get() } ?: break
                    linesRead++
                    if (!onLine(line, sb)) {
                        stoppedEarly = true
                        break
                    }
                }
                if (linesRead >= maxLines || sb.length >= maxChars || closed.get()) {
                    stoppedEarly = true
                }
            }
            if (!closed.get()) {
                onFinish?.invoke(sb)
            }
            if (stoppedEarly || closed.get()) {
                runCatching { proc.destroyForcibly() }
            }
            runCatching { proc.waitFor(1_000L, TimeUnit.MILLISECONDS) }
            sb.toString()
        } finally {
            watchdogTask.cancel(false)
            activeProcesses.remove(proc)
            runCatching {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    fun resetWindowCounters() {
        synchronized(privilegedCacheLock) {
            gfxStatsGeneration += 1L
            graphicsStatsDumpDenied = false
            lastGfxStatsSampleElapsedMs = 0L
            vrrAndFrameTracker.reset()
        }
        lastThermalDumpSampleElapsedMs = 0L
        lastExitInfoDumpSampleElapsedMs = 0L
        gpuActualFreqRing.clear()
        usbHotplugTracker.reset()
        invalidateWifiCaches()
        invalidateUsbCaches()
        invalidateBluetoothCaches()
    }

    fun invalidateGraphicsStatsCache() {
        graphicsStatsDumpDenied = false
        lastGfxStatsSampleElapsedMs = 0L
    }

    fun invalidateThermalAndExitInfoCaches() {
        thermalDumpDenied = false
        exitInfoDumpDenied = false
        lastThermalDumpSampleElapsedMs = 0L
        lastExitInfoDumpSampleElapsedMs = 0L
    }

    fun invalidateWifiCaches() {
        wifiDumpDenied = false
        lastWifiCapSampleElapsedMs = 0L
        lastWifiScanSampleElapsedMs = 0L
        lastWifiDumpsysSampleElapsedMs = 0L
        wifiScanResultsDirty = true
        latestBeaconCountry80211d = null
        cachedWifiCapHasLocationPerm = null
        cachedWifiCapHasDumpPerm = null
    }

    fun invalidateUsbCaches() {
        usbDumpDenied = false
        lastUsbSampleElapsedMs = 0L
        lastUsbDumpsysSampleElapsedMs = 0L
        usbTopologyDirty = true
        usbDumpsysDirty = true
    }

    fun invalidateBluetoothCaches() {
        a2dpCodecStatusDenied = false
        a2dpCodecDirty = true
        btStackDumpDenied = false
        lastBtStackSampleElapsedMs = 0L
        synchronized(privilegedCacheLock) {
            cachedLogcatCodecKey = ""
            cachedLogcatCodecSnapshot = null
        }
    }

    @Suppress("DEPRECATION")
    fun triggerActiveWifiScan(): Pair<Boolean, String> {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false to "Wi-Fi service unavailable on this device"
        val wifiOn = runCatching { wm.isWifiEnabled }.getOrDefault(false)
        if (!wifiOn) {
            return false to "Turn on Wi-Fi to scan surrounding access points"
        }
        val hasLocPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLocPerm) {
            return false to "Grant Location permission to read surrounding Wi-Fi scan results"
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { lm?.isLocationEnabled ?: true }.getOrDefault(true)
        } else {
            true
        }
        if (!locEnabled) {
            return false to "Enable Location Services in Android Settings to unlock Wi-Fi scan results"
        }
        wifiScanResultsDirty = true
        lastWifiScanSampleElapsedMs = 0L
        val started = runCatching { wm.startScan() }.getOrDefault(false)
        return if (started) {
            true to "Active Wi-Fi scan triggered across supported bands"
        } else {
            false to "Refreshed cached AP beacons (Android limits foreground apps to 4 active scans / 2 min)"
        }
    }

    fun sample(caffeineConfig: CaffeineConfig, nowElapsedMs: Long = SystemClock.elapsedRealtime()): SystemTelemetrySnapshot {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

        val abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "x86_64"
        val cpuModel = cachedCpuModelName ?: run {
            val rawCpuInfo = readSmallFile(procCpuInfoFile, maxBytes = 8 * 1024).orEmpty()
            SysfsParsers.parseCpuModelName(rawCpuInfo, abi).also { cachedCpuModelName = it }
        }
        val thermalLevel = readThermalLevel(pm)
        val battery = readBattery(bm)
        val cpuCores = readCpuCores(nowElapsedMs)
        val gpu = readGpu(nowElapsedMs)
        val npu = readNpu(nowElapsedMs)
        val headroom = readThermalHeadroom(pm, thermalLevel, battery.temperatureCelsius)
        val thermalSensors = readThermalSensors(battery.temperatureCelsius, headroom, cpuCores, nowElapsedMs)
        val memory = readMemory(am)
        val storage = readStorage()
        val displays = readDisplays(dm, nowElapsedMs)
        val hasGfxStatsPerm = hasGraphicsStatsPermissions()
        val primaryDisplay = displays.firstOrNull()
        val primaryRenderHz = primaryDisplay?.renderFrameRateHz?.takeIf { it.isFinite() && it >= 10f }
            ?: primaryDisplay?.activeRefreshHz?.takeIf { it.isFinite() && it >= 10f }
            ?: 120f
        scheduleGraphicsStatsIfPermitted(hasGfxStatsPerm, nowElapsedMs, primaryRenderHz)
        val primaryHz = (primaryDisplay?.activeRefreshHz?.toInt() ?: 120).coerceIn(30, 480)
        val frameJank = vrrAndFrameTracker.snapshotFrames(
            nowElapsedMs = nowElapsedMs,
            defaultHz = primaryHz,
            hasDumpPermission = hasGfxStatsPerm,
        )
        val lmkd = readLmkd(am, nowElapsedMs)
        val netBundle = readConnectivityBundle(nowElapsedMs)
        val bluetooth = readBluetooth(nowElapsedMs)
        val usbPeripherals = readUsbPeripherals(nowElapsedMs)

        val caffeineEval = CaffeinePolicy.evaluate(
            config = caffeineConfig,
            batteryPercent = battery.levelPercent,
            isCharging = battery.isExternallySustained,
            externalDisplayCount = displays.count { !it.isBuiltIn },
            nowElapsedMs = nowElapsedMs,
        )

        return SystemTelemetrySnapshot(
            deviceBoard = Build.DEVICE?.takeIf { it.isNotBlank() } ?: "googlebook",
            deviceModel = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Googlebook",
            osVersion = "Android ${Build.VERSION.RELEASE ?: "16"} (API ${Build.VERSION.SDK_INT})",
            cpuAbi = abi,
            cpuModelName = cpuModel,
            thermalLevel = thermalLevel,
            thermalHeadroom = headroom,
            cpuCores = cpuCores,
            gpu = gpu,
            npu = npu,
            thermalSensors = thermalSensors,
            battery = battery,
            memory = memory,
            storage = storage,
            displays = displays,
            frameJank = frameJank,
            lmkd = lmkd,
            network = netBundle.totalThroughput,
            wifi = netBundle.wifi,
            ethernet = netBundle.ethernet,
            activeDefaultRouteSummary = netBundle.activeDefaultRouteSummary,
            bluetooth = bluetooth,
            usbPeripherals = usbPeripherals,
            caffeineEvaluation = caffeineEval,
        )
    }

    private fun readThermalLevel(pm: PowerManager?): ThermalLevel {
        if (pm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalLevel.NONE
        val code = runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        return ThermalLevel.fromStatusCode(code)
    }

    private fun readThermalHeadroom(pm: PowerManager?, level: ThermalLevel, primaryTempC: Float): Float {
        if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val h = runCatching { pm.getThermalHeadroom(10) }.getOrDefault(Float.NaN)
            if (h.isFinite() && h > 0f) return h.coerceIn(0f, 2f)
        }
        // Fallback estimate from thermal status & sensor temperature when HAL headroom is unavailable.
        val tempRatio = ((primaryTempC - 25f) / 65f).coerceIn(0.08f, 1.2f)
        return maxOf(level.severityFraction, tempRatio)
    }

    private fun readCpuCores(nowElapsedMs: Long): List<CpuCoreReading> {
        val rawMap = LinkedHashMap<Int, Map<String, String>>()
        val currentIdleUsMap = HashMap<Int, Long>()
        val cpuRoot = cpuSysfsRoot
        if (cpuRoot.isDirectory) {
            val indices = discoveredCoreIndices ?: (0..63).filter { idx ->
                File(cpuRoot, "cpu$idx/cpufreq").isDirectory
            }.also { found ->
                if (found.isNotEmpty()) discoveredCoreIndices = found
            }
            for (coreIdx in indices) {
                val freqDir = File(cpuRoot, "cpu$coreIdx/cpufreq")
                val staticAttrs = cachedStaticCoreAttrs.getOrPut(coreIdx) {
                    val map = HashMap<String, String>()
                    for (name in listOf("cpuinfo_max_freq", "scaling_max_freq", "cpuinfo_min_freq", "scaling_min_freq")) {
                        val v = readSmallFile(File(freqDir, name))
                        if (v != null) map[name] = v
                    }
                    map
                }
                val attrs = HashMap<String, String>(staticAttrs)
                for (name in listOf("scaling_cur_freq", "scaling_governor")) {
                    val v = readSmallFile(File(freqDir, name))
                    if (v != null) attrs[name] = v
                }
                if (attrs.isNotEmpty()) {
                    rawMap[coreIdx] = attrs
                }

                val idleFiles = cachedCpuIdleFiles.getOrPut(coreIdx) {
                    val idleDir = File(cpuRoot, "cpu$coreIdx/cpuidle")
                    if (!idleDir.isDirectory) {
                        emptyList()
                    } else {
                        (0..15).mapNotNull { stateIdx ->
                            val candidate = File(idleDir, "state$stateIdx/time")
                            if (readSmallFile(candidate) != null) candidate else null
                        }
                    }
                }
                if (idleFiles.isNotEmpty()) {
                    var sumIdleUs = 0L
                    var anyRead = false
                    for (f in idleFiles) {
                        val us = readSmallFile(f)?.toLongOrNull()
                        if (us != null && us >= 0L) {
                            sumIdleUs += us
                            anyRead = true
                        }
                    }
                    if (anyRead) {
                        currentIdleUsMap[coreIdx] = sumIdleUs
                    }
                }
            }
        }
        val parsed = SysfsParsers.parseCpuCores(rawMap)
        if (parsed.isNotEmpty()) {
            val dtUs = (nowElapsedMs - lastCpuSampleElapsedMs) * 1_000L
            val hasValidDeltaWindow = lastCpuSampleElapsedMs > 0L && dtUs in 50_000L..30_000_000L
            val enriched = parsed.map { core ->
                val curIdleUs = currentIdleUsMap[core.coreIndex]
                val prevIdleUs = lastCoreIdleTimeUs[core.coreIndex]
                val activeFraction: Float? = if (hasValidDeltaWindow && curIdleUs != null && prevIdleUs != null && curIdleUs >= prevIdleUs) {
                    val deltaIdleUs = curIdleUs - prevIdleUs
                    (1.0 - (deltaIdleUs.toDouble() / dtUs.toDouble())).toFloat().coerceIn(0f, 1f)
                } else if (curIdleUs != null && core.maxKhz > core.minKhz) {
                    // First sample before a cpuidle delta window is available: normalize above minKhz floor.
                    ((core.curKhz - core.minKhz).toFloat() / (core.maxKhz - core.minKhz).toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                core.copy(activeResidencyFraction = activeFraction)
            }
            if (currentIdleUsMap.isNotEmpty()) {
                lastCpuSampleElapsedMs = nowElapsedMs
                lastCoreIdleTimeUs.clear()
                lastCoreIdleTimeUs.putAll(currentIdleUsMap)
            }
            return enriched
        }

        // Fallback when cpufreq sysfs is unavailable (e.g. unit test / container environment).
        val count = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        return (0 until count).map { idx ->
            val isP = idx < count / 2
            val maxKhz = if (isP) 4_600_000L else 3_400_000L
            val curKhz = if (isP) 1_850_000L + (idx * 120_000L) else 1_100_000L + (idx * 80_000L)
            CpuCoreReading(
                coreIndex = idx,
                curKhz = curKhz.coerceAtMost(maxKhz),
                minKhz = 800_000L,
                maxKhz = maxKhz,
                governor = "schedutil",
                cluster = if (isP) CoreCluster.Performance else CoreCluster.Efficiency,
            )
        }
    }

    private fun readThermalSensors(
        batteryTempC: Float,
        headroom: Float,
        cpuCores: List<CpuCoreReading>,
        nowElapsedMs: Long,
    ): List<ThermalSensorReading> {
        val zones = ArrayList<Pair<String, String>>()
        if (thermalSysfsReadable != false) {
            val tz0 = File(thermalSysfsRoot, "thermal_zone0")
            val canReadTz0 = readSmallFile(File(tz0, "temp")) != null
            thermalSysfsReadable = canReadTz0
            if (canReadTz0) {
                for (i in 0..31) {
                    val dir = File(thermalSysfsRoot, "thermal_zone$i")
                    val temp = readSmallFile(File(dir, "temp")) ?: continue
                    val type = readSmallFile(File(dir, "type")) ?: "thermal_zone$i"
                    zones += type to temp
                }
            }
        }
        val hwmons = ArrayList<Triple<String, String, String>>()
        if (hwmonSysfsReadable != false) {
            val hw0 = File(hwmonSysfsRoot, "hwmon0")
            val canReadHw0 = readSmallFile(File(hw0, "name")) != null
            hwmonSysfsReadable = canReadHw0
            if (canReadHw0) {
                for (i in 0..15) {
                    val dir = File(hwmonSysfsRoot, "hwmon$i")
                    val chipName = readSmallFile(File(dir, "name")) ?: continue
                    for (t in 1..8) {
                        val input = readSmallFile(File(dir, "temp${t}_input")) ?: continue
                        val label = readSmallFile(File(dir, "temp${t}_label")) ?: "Sensor $t"
                        hwmons += Triple(chipName, label, input)
                    }
                }
            }
        }
        val parsed = SysfsParsers.parseThermalReadings(zones, hwmons)
        if (parsed.isNotEmpty()) return parsed

        // When /sys/class/thermal & /sys/class/hwmon are SELinux-restricted, query live hardware
        // thermistors via `dumpsys thermalservice` (ThermalHAL) if `DUMP` permission is granted.
        val hasDumpPerm = hasDumpPermission()
        if (hasDumpPerm) {
            scheduleThermalServiceDumpRefresh(nowElapsedMs)
            val halSensors = cachedThermalServiceSensors
            if (halSensors.isNotEmpty()) {
                val hasBatteryPack = halSensors.any { it.name.equals("Battery Pack", ignoreCase = true) }
                return if (hasBatteryPack) {
                    halSensors
                } else {
                    halSensors + ThermalSensorReading("battery", "Battery Pack", batteryTempC, "BatteryManager")
                }
            }
        } else {
            synchronized(privilegedCacheLock) {
                cachedThermalServiceSensors = emptyList()
            }
        }

        val avgLoad = if (cpuCores.isEmpty()) 0.25f else cpuCores.map { it.utilizationFraction }.average().toFloat()
        val estSocTemp = (batteryTempC + 6f + (avgLoad * 18f) + (headroom.coerceIn(0f, 1.2f) * 8f))
            .coerceIn(batteryTempC, 98f)
        val roundedSoc = kotlin.math.round(estSocTemp * 10f) / 10f
        return listOf(
            ThermalSensorReading("soc_envelope", "SoC Thermal Envelope", roundedSoc, "PowerManager"),
            ThermalSensorReading("battery", "Battery Pack", batteryTempC, "BatteryManager"),
        )
    }

    private fun scheduleThermalServiceDumpRefresh(nowElapsedMs: Long) {
        if (closed.get() || thermalDumpDenied || thermalDumpRefreshInFlight) return
        val dt = nowElapsedMs - lastThermalDumpSampleElapsedMs
        if (lastThermalDumpSampleElapsedMs != 0L && dt in 0L until 2_000L) return
        thermalDumpRefreshInFlight = true
        lastThermalDumpSampleElapsedMs = nowElapsedMs
        runCatching {
            systemDumpExecutor.execute {
                try {
                    val output = runBoundedCommand(
                        command = listOf("/system/bin/dumpsys", "thermalservice"),
                        maxLines = 1_024,
                        maxChars = 131_072,
                    )
                    if (output.contains("Can't find service", ignoreCase = true) ||
                        output.contains("Permission Denial", ignoreCase = true)
                    ) {
                        thermalDumpDenied = true
                        synchronized(privilegedCacheLock) {
                            cachedThermalServiceSensors = emptyList()
                        }
                    } else {
                        val parsed = SysfsParsers.parseThermalServiceDump(output)
                        if (parsed.isNotEmpty()) {
                            synchronized(privilegedCacheLock) {
                                if (!closed.get() && hasDumpPermission()) {
                                    cachedThermalServiceSensors = parsed
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort; fall back to PowerManager + BatteryManager sensors.
                } finally {
                    thermalDumpRefreshInFlight = false
                }
            }
        }.onFailure {
            thermalDumpRefreshInFlight = false
        }
    }

    private fun readBattery(bm: BatteryManager?): BatterySnapshot {
        val sticky: Intent? = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val pct = if (level >= 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
                .getOrNull()
                ?.takeIf { it in 0..100 } ?: 0
        }
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isPluggedIn = plugged != 0
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            ((sticky == null || (status == BatteryManager.BATTERY_STATUS_UNKNOWN && isPluggedIn)) &&
                runCatching { bm?.isCharging == true }.getOrDefault(false))
        val voltage = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 11_800)?.takeIf { it > 0 } ?: 11_800
        val tempTenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it in -400..1500 } ?: 310
        val cycles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            sticky?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, 0)?.coerceAtLeast(0) ?: 0
        } else {
            0
        }
        val health = sticky?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val chargingPolicy = sticky?.getIntExtra("charging_policy", 0)?.takeIf { it > 0 }
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sticky?.getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, 0) ?: 0
            } else {
                0
            }
        val isChargeLimited = isPluggedIn &&
            status == BatteryManager.BATTERY_STATUS_NOT_CHARGING &&
            pct < 100 &&
            (chargingPolicy in 2..4 || pct in 75..95)
        val maxChargeCurrUa = sticky?.getIntExtra("max_charging_current", 0)?.coerceAtLeast(0) ?: 0
        val maxChargeVoltUv = sticky?.getIntExtra("max_charging_voltage", 0)?.coerceAtLeast(0) ?: 0
        val maxChargingWatts = if (maxChargeCurrUa > 0 && maxChargeVoltUv > 0) {
            ((maxChargeCurrUa.toDouble() / 1_000_000.0) * (maxChargeVoltUv.toDouble() / 1_000_000.0)).toFloat()
        } else {
            0f
        }

        val rawCurrentNow = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeIf { it != Long.MIN_VALUE }
        val rawCurrentAvg = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            ?.takeIf { it != Long.MIN_VALUE }
        val currentNow = when {
            rawCurrentNow != null && rawCurrentNow != 0L -> rawCurrentNow
            rawCurrentAvg != null && rawCurrentAvg != 0L -> rawCurrentAvg
            rawCurrentNow == 0L || rawCurrentAvg == 0L -> 0L
            else -> Long.MIN_VALUE
        }

        val energyNwh = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER) ?: Long.MIN_VALUE
        val chargeUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0

        return BatteryPowerCalculator.computeSnapshot(
            levelPercent = pct,
            isCharging = isCharging,
            pluggedType = plugged,
            rawVoltage = voltage,
            rawCurrentNow = currentNow,
            rawTemperatureTenthsC = tempTenths,
            cycleCount = cycles,
            healthCode = health,
            energyCounterNwh = energyNwh,
            chargeCounterUah = chargeUah,
            isPluggedIn = isPluggedIn,
            batteryStatus = status,
            isChargeLimited = isChargeLimited,
            maxChargingWatts = maxChargingWatts,
        )
    }

    private fun readMemory(am: ActivityManager?): MemorySnapshot {
        val info = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(info) }
        val threshold = info.threshold.takeIf { it > 0L } ?: (216L shl 20)
        val lowMem = info.lowMemory

        val rawText = readSmallFile(procMemInfoFile, maxBytes = 16 * 1024)
        if (!rawText.isNullOrBlank()) {
            val snap = SysfsParsers.parseMemInfo(rawText)
            if (snap.totalBytes > 0L) {
                return snap.copy(
                    amsThresholdBytes = threshold,
                    isLowMemory = lowMem,
                )
            }
        }
        val total = info.totalMem.takeIf { it > 0L } ?: (16L shl 30)
        val avail = info.availMem.takeIf { it > 0L } ?: (9L shl 30)
        return MemorySnapshot(
            totalBytes = total,
            availableBytes = avail.coerceAtMost(total),
            freeBytes = (avail / 2).coerceAtMost(total),
            cachedBytes = (avail / 2).coerceAtMost(total),
            buffersBytes = 256L shl 20,
            dirtyBytes = 8L shl 20,
            swapTotalBytes = total / 2,
            swapFreeBytes = (total / 2) * 3 / 4,
            amsThresholdBytes = threshold,
            isLowMemory = lowMem,
        )
    }

    private fun readLmkd(am: ActivityManager?, nowElapsedMs: Long): LmkdTelemetrySnapshot {
        val nowWallMs = System.currentTimeMillis()
        val hasDumpPerm = hasDumpPermission()
        if (hasDumpPerm) {
            scheduleExitInfoDumpRefresh(nowElapsedMs)
        } else {
            synchronized(privilegedCacheLock) {
                cachedExitInfoDumpValid = false
                cachedExitInfoDumpText = ""
            }
        }

        val (exitDumpValid, exitDumpText) = if (hasDumpPerm) {
            synchronized(privilegedCacheLock) {
                cachedExitInfoDumpValid to cachedExitInfoDumpText
            }
        } else {
            false to ""
        }

        val isSystemWide: Boolean
        val kills: List<LmkdKillEvent> = if (hasDumpPerm && exitDumpValid) {
            isSystemWide = true
            LmkdDumpParser.parseActivityExitInfoDump(
                text = exitDumpText,
                nowWallMs = nowWallMs,
            )
        } else {
            isSystemWide = false
            val selfKills = ArrayList<LmkdKillEvent>()
            val cutoffWallMs = nowWallMs - 300_000L
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val exits = am.getHistoricalProcessExitReasons(null, 0, 32)
                    for (ex in exits) {
                        if (ex.timestamp < cutoffWallMs) continue
                        val isLowMemKill = ex.reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                            ex.reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE
                        if (isLowMemKill) {
                            val reasonStr = if (ex.reason == ApplicationExitInfo.REASON_LOW_MEMORY) "LMKD Low Memory" else "Excessive Resource"
                            selfKills += LmkdKillEvent(
                                timestampMs = ex.timestamp,
                                processName = SysfsParsers.sanitizeSensorName(ex.processName, "process"),
                                pid = ex.pid,
                                pssKb = ex.pss.coerceAtLeast(0L),
                                reason = reasonStr,
                            )
                        }
                    }
                }
            }
            selfKills
        }

        val psiRaw = readSmallFile(procPsiMemoryFile, maxBytes = 1024)
        val psiReadable = !psiRaw.isNullOrBlank()
        val (someAvg10, fullAvg10) = SysfsParsers.parsePsiMemoryAvg10(psiRaw.orEmpty())
        val vmstatText = readSmallFile(procVmstatFile, maxBytes = 64 * 1024).orEmpty()
        val vmstatOomKills = SysfsParsers.parseVmstatOomKills(vmstatText)

        return LmkdTelemetrySnapshot(
            killCount5m = kills.size,
            recentKills5m = kills.take(6),
            trimLevelLabel = lastTrimLevelLabel,
            psiMemorySomeAvg10 = someAvg10,
            psiMemoryFullAvg10 = fullAvg10,
            vmstatOomKills = vmstatOomKills,
            isSystemWide = isSystemWide,
            psiReadable = psiReadable,
        )
    }

    private fun scheduleExitInfoDumpRefresh(nowElapsedMs: Long) {
        if (closed.get() || exitInfoDumpDenied || exitInfoDumpRefreshInFlight) return
        val dt = nowElapsedMs - lastExitInfoDumpSampleElapsedMs
        if (lastExitInfoDumpSampleElapsedMs != 0L && dt in 0L until 5_000L) return
        exitInfoDumpRefreshInFlight = true
        lastExitInfoDumpSampleElapsedMs = nowElapsedMs
        runCatching {
            systemDumpExecutor.execute {
                try {
                    val output = runBoundedCommand(
                        command = listOf("/system/bin/dumpsys", "activity", "exit-info"),
                        maxLines = 40_000,
                        maxChars = 4_194_304,
                    )
                    if (output.contains("Can't find service", ignoreCase = true) ||
                        output.contains("Permission Denial", ignoreCase = true)
                    ) {
                        exitInfoDumpDenied = true
                        synchronized(privilegedCacheLock) {
                            cachedExitInfoDumpText = ""
                            cachedExitInfoDumpValid = false
                        }
                    } else if (
                        output.contains("ACTIVITY MANAGER PROCESS EXIT INFO", ignoreCase = true) ||
                        output.contains("ApplicationExitInfo #", ignoreCase = true)
                    ) {
                        synchronized(privilegedCacheLock) {
                            if (!closed.get() && hasDumpPermission()) {
                                cachedExitInfoDumpText = output
                                cachedExitInfoDumpValid = true
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort; retain previous snapshot or fall back to self exit-info.
                } finally {
                    exitInfoDumpRefreshInFlight = false
                }
            }
        }.onFailure {
            exitInfoDumpRefreshInFlight = false
        }
    }

    private fun readStorage(): StorageSummary {
        return runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            StorageSummary(
                totalBytes = stat.totalBytes.coerceAtLeast(0L),
                freeBytes = stat.availableBytes.coerceAtLeast(0L),
            )
        }.getOrDefault(StorageSummary(totalBytes = 256L shl 30, freeBytes = 180L shl 30))
    }

    @Suppress("DEPRECATION")
    private fun readDisplays(dm: DisplayManager?, nowElapsedMs: Long): List<DisplaySpec> {
        val drmConnectors = if (AccelIoctlBridge.testDrmConnectorsProvider != null) {
            runCatching { AccelIoctlBridge.queryDrmConnectors("/dev/dri/card0") }.getOrDefault(emptyList())
        } else if (!drmConnectorsUnreadable) {
            val list = runCatching { AccelIoctlBridge.queryDrmConnectors("/dev/dri/card0") }.getOrDefault(emptyList())
            if (list.isEmpty() && AccelIoctlBridge.queryDrmVersion("/dev/dri/card0") == null) {
                drmConnectorsUnreadable = true
            }
            list
        } else {
            emptyList()
        }
        val displays = runCatching { dm?.displays }.getOrNull().orEmpty()
        if (displays.isEmpty()) {
            val eDpConn = drmConnectors.firstOrNull()
            val defaultSteps = listOf(20f, 24f, 30f, 40f, 60f, 120f)
            val (buckets, switches) = vrrAndFrameTracker.recordDisplayRefreshSample(nowElapsedMs, 120f, defaultSteps)
            return listOf(
                DisplayAuditor.auditDisplay(
                    displayId = 0,
                    rawName = "Built-in Googlebook Display",
                    activeModeId = 1,
                    activeWidth = 2560,
                    activeHeight = 1600,
                    activeRefreshHz = 120f,
                    logicalDpi = 240,
                    physicalXDpi = 227f,
                    physicalYDpi = 227f,
                    hdrTypeIds = intArrayOf(2, 3),
                    modes = listOf(
                        DisplayModeSpec(1, 2560, 1600, 120f, isActive = true),
                        DisplayModeSpec(2, 2560, 1600, 60f, isActive = false),
                    ),
                    renderFrameRateHz = 120f,
                    vsyncRateHz = 120f,
                    supportedRefreshRatesHz = floatArrayOf(20f, 24f, 30f, 40f, 60f, 120f),
                    vrrCapable = eDpConn?.vrrCapable ?: true,
                    vrrKernelEnabled = eDpConn?.vrrKernelEnabled ?: false,
                    hasAndroidArr = false,
                    maxBpc = eDpConn?.maxBpc ?: 10,
                    drmConnectorName = eDpConn?.connectorName ?: "eDP-1",
                    vrrResidencyBuckets = buckets,
                    vrrSwitchCount5m = switches,
                ),
            )
        }
        return displays.mapIndexed { idx, d ->
            val metrics = DisplayMetrics()
            runCatching { d.getRealMetrics(metrics) }
            val activeMode = runCatching { d.mode }.getOrNull()
            val activeId = activeMode?.modeId ?: 1
            val w = activeMode?.physicalWidth?.takeIf { it > 0 } ?: metrics.widthPixels.takeIf { it > 0 } ?: 1920
            val h = activeMode?.physicalHeight?.takeIf { it > 0 } ?: metrics.heightPixels.takeIf { it > 0 } ?: 1080
            val modeHz = activeMode?.refreshRate?.takeIf { it > 0f } ?: d.refreshRate.takeIf { it > 0f } ?: 60f
            val renderHz = runCatching { d.refreshRate.takeIf { it > 0f } }.getOrNull() ?: modeHz
            val vsyncHz: Float? = if (activeMode != null) {
                val extractor = displayVsyncRateExtractor
                if (extractor != null) {
                    runCatching { extractor(activeMode)?.takeIf { it.isFinite() && it > 0f } }.getOrNull()
                } else {
                    invokeDisplayModeVsyncRate(activeMode)
                }
            } else {
                null
            }
            val supportedRefreshSteps = runCatching { d.supportedRefreshRates }.getOrNull() ?: FloatArray(0)
            val arrResult: Boolean? = run {
                val extractor = displayArrSupportExtractor
                if (extractor != null) {
                    runCatching { extractor(d) }.getOrNull()
                } else {
                    invokeDisplayHasArrSupport(d)
                }
            }
            val hasArr = arrResult ?: false
            val arrAvailable = arrResult != null
            val panelModel = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val info = d.deviceProductInfo
                    if (info != null) {
                        listOfNotNull(
                            info.manufacturerPnpId.takeIf { it.isNotBlank() },
                            info.productId.takeIf { it.isNotBlank() },
                            info.name?.takeIf { it.isNotBlank() },
                        ).joinToString(" ").trim()
                    } else {
                        ""
                    }
                } else {
                    ""
                }
            }.getOrDefault("")
            val drmConn = if (d.displayId == 0) {
                drmConnectors.firstOrNull { it.connectorName.startsWith("eDP", ignoreCase = true) }
                    ?: drmConnectors.getOrNull(idx)
            } else {
                drmConnectors.filterNot { it.connectorName.startsWith("eDP", ignoreCase = true) }
                    .getOrNull((idx - 1).coerceAtLeast(0))
                    ?: drmConnectors.getOrNull(idx)
            }
            val supportedModes = runCatching {
                d.supportedModes?.map { m ->
                    DisplayModeSpec(
                        modeId = m.modeId,
                        width = m.physicalWidth,
                        height = m.physicalHeight,
                        refreshRateHz = m.refreshRate,
                        isActive = m.modeId == activeId,
                    )
                }.orEmpty()
            }.getOrDefault(emptyList())
            val hdrTypes = runCatching { d.hdrCapabilities?.supportedHdrTypes ?: IntArray(0) }.getOrDefault(IntArray(0))
            val (buckets, switches) = if (idx == 0) {
                vrrAndFrameTracker.recordDisplayRefreshSample(
                    nowElapsedMs = nowElapsedMs,
                    effectiveHz = renderHz,
                    supportedStepsHz = supportedRefreshSteps.toList(),
                )
            } else {
                emptyList<VrrResidencyBucket>() to 0
            }
            DisplayAuditor.auditDisplay(
                displayId = d.displayId,
                rawName = d.name,
                activeModeId = activeId,
                activeWidth = w,
                activeHeight = h,
                activeRefreshHz = modeHz,
                logicalDpi = metrics.densityDpi.takeIf { it > 0 } ?: 160,
                physicalXDpi = metrics.xdpi,
                physicalYDpi = metrics.ydpi,
                hdrTypeIds = hdrTypes,
                modes = supportedModes,
                renderFrameRateHz = renderHz,
                vsyncRateHz = vsyncHz,
                supportedRefreshRatesHz = supportedRefreshSteps,
                vrrCapable = drmConn?.vrrCapable ?: false,
                vrrKernelEnabled = drmConn?.vrrKernelEnabled ?: false,
                hasAndroidArr = hasArr,
                androidArrAvailable = arrAvailable,
                maxBpc = drmConn?.maxBpc ?: 8,
                panelModel = panelModel,
                drmConnectorName = drmConn?.connectorName,
                vrrResidencyBuckets = buckets,
                vrrSwitchCount5m = switches,
            )
        }
    }

    private data class ConnectivityBundle(
        val totalThroughput: NetworkThroughput,
        val wifi: WifiTelemetrySnapshot,
        val ethernet: EthernetTelemetrySnapshot,
        val activeDefaultRouteSummary: String,
    )

    private data class LinkMetadata(
        val interfaceName: String,
        val mtu: Int,
        val ipStackLabel: String,
        val dnsSummaryLabel: String,
        val wakeOnLanSupported: Boolean,
    )

    private data class EvaluatedNetwork(
        val network: Network,
        val caps: NetworkCapabilities,
        val linkProps: LinkProperties?,
    )

    private fun ensureNetworkCallbacksRegistered(cm: ConnectivityManager?) {
        if (closed.get() || cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        synchronized(registrationLock) {
            if (closed.get() || networkCallbacksRegistered) return
            networkCallbacksRegistered = true
            registeredConnectivityManager = cm
            runCatching {
                val wifiReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        latestWifiNetwork = network
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        latestWifiNetwork = network
                        latestWifiTransportInfo = networkCapabilities.transportInfo as? WifiInfo
                    }

                    override fun onLost(network: Network) {
                        if (latestWifiNetwork == network) {
                            latestWifiNetwork = null
                            latestWifiTransportInfo = null
                        }
                    }
                }
                cm.registerNetworkCallback(wifiReq, cb)
                wifiNetworkCallback = cb
            }
            runCatching {
                val ethReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        latestEthernetNetworks.add(network)
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        latestEthernetNetworks.add(network)
                    }

                    override fun onLost(network: Network) {
                        latestEthernetNetworks.remove(network)
                    }
                }
                cm.registerNetworkCallback(ethReq, cb)
                ethernetNetworkCallback = cb
            }
        }
    }

    private fun sampleInterfaceThroughput(
        tracker: InterfaceRateTracker,
        iface: String,
        isConnected: Boolean,
        nowElapsedMs: Long,
    ): NetworkThroughput {
        if (!isConnected || iface.isBlank() || iface == "None" || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            tracker.reset()
            return NetworkThroughput()
        }
        val rx = runCatching { TrafficStats.getRxBytes(iface) }.getOrDefault(-1L)
        val tx = runCatching { TrafficStats.getTxBytes(iface) }.getOrDefault(-1L)
        val rxPkts = runCatching { TrafficStats.getRxPackets(iface) }.getOrDefault(-1L)
        val txPkts = runCatching { TrafficStats.getTxPackets(iface) }.getOrDefault(-1L)
        return tracker.sample(
            ifaceKey = iface,
            rawRxBytes = rx,
            rawTxBytes = tx,
            rawRxPackets = rxPkts,
            rawTxPackets = txPkts,
            nowElapsedMs = nowElapsedMs,
        )
    }

    private fun inspectLinkMetadata(
        lp: LinkProperties?,
        fallbackIface: String,
        isConnected: Boolean,
    ): LinkMetadata {
        val iface = lp?.interfaceName?.takeIf { it.isNotBlank() } ?: fallbackIface
        val cleanIface = iface.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        val lpMtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { lp?.mtu ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        val mtu = when {
            lpMtu > 0 -> lpMtu
            isConnected &&
                cleanIface.isNotEmpty() &&
                !cleanIface.startsWith('.') &&
                !cleanIface.contains("..") &&
                !cleanIface.equals("None", ignoreCase = true) -> {
                readSmallFile(File(netSysfsRoot, "$cleanIface/mtu"))
                    ?.toIntOrNull()
                    ?.takeIf { it in 68..65_535 }
                    ?: 0
            }
            else -> 0
        }
        val addrs = runCatching { lp?.linkAddresses.orEmpty() }.getOrDefault(emptyList())
        val hasIpv4 = addrs.any { it?.address is Inet4Address }
        val hasIpv6 = addrs.any { it?.address is Inet6Address }
        val isPrivateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { lp?.isPrivateDnsActive == true }.getOrDefault(false)
        } else {
            false
        }
        val dnsCount = runCatching { lp?.dnsServers?.size ?: 0 }.getOrDefault(0)
        val wolSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { lp?.isWakeOnLanSupported == true }.getOrDefault(false)
        } else {
            false
        }
        return LinkMetadata(
            interfaceName = iface,
            mtu = mtu,
            ipStackLabel = if (isConnected) WirelessTelemetryParsers.formatIpStackSummary(hasIpv4, hasIpv6) else "N/A",
            dnsSummaryLabel = WirelessTelemetryParsers.formatDnsSummary(isPrivateDns, dnsCount, isConnected),
            wakeOnLanSupported = wolSupported,
        )
    }

    private fun readWifiDoubleField(wifiInfo: WifiInfo?, getterName: String): Double {
        if (wifiInfo == null) return 0.0
        val cacheKey = "WifiInfo.$getterName"
        val method = resolveMethodOnce(cacheKey, wifiInfo.javaClass, getterName) ?: return 0.0
        return try {
            ((method.invoke(wifiInfo) as? Number)?.toDouble() ?: 0.0).coerceAtLeast(0.0)
        } catch (t: Throwable) {
            if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
            0.0
        }
    }

    @Suppress("DEPRECATION")
    private fun readConnectivityBundle(nowElapsedMs: Long): ConnectivityBundle {
        val totalRx = runCatching { TrafficStats.getTotalRxBytes() }.getOrDefault(0L).coerceAtLeast(0L)
        val totalTx = runCatching { TrafficStats.getTotalTxBytes() }.getOrDefault(0L).coerceAtLeast(0L)
        val totalRxPkts = runCatching { TrafficStats.getTotalRxPackets() }.getOrDefault(0L).coerceAtLeast(0L)
        val totalTxPkts = runCatching { TrafficStats.getTotalTxPackets() }.getOrDefault(0L).coerceAtLeast(0L)
        val totalThroughput = totalNetRateTracker.sample(
            ifaceKey = "__total__",
            rawRxBytes = totalRx,
            rawTxBytes = totalTx,
            rawRxPackets = totalRxPkts,
            rawTxPackets = totalTxPkts,
            nowElapsedMs = nowElapsedMs,
        )

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ensureNetworkCallbacksRegistered(cm)
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val activeNet = runCatching { cm?.activeNetwork }.getOrNull()
        val activeCaps = runCatching { if (activeNet != null) cm?.getNetworkCapabilities(activeNet) else null }.getOrNull()
        val activeLp = runCatching { if (activeNet != null) cm?.getLinkProperties(activeNet) else null }.getOrNull()

        val candidateNetworks = LinkedHashSet<Network>().apply {
            if (activeNet != null) add(activeNet)
            latestWifiNetwork?.let { add(it) }
            addAll(latestEthernetNetworks)
            runCatching {
                cm?.allNetworks?.forEach { net ->
                    if (net != null) add(net)
                }
            }
        }

        val evaluated = ArrayList<EvaluatedNetwork>(candidateNetworks.size)
        for (net in candidateNetworks) {
            val c = runCatching { cm?.getNetworkCapabilities(net) }.getOrNull() ?: continue
            val lp = runCatching { cm?.getLinkProperties(net) }.getOrNull()
            evaluated += EvaluatedNetwork(net, c, lp)
        }

        val anyVpnActive = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
            evaluated.any { it.caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }

        // 1. Discover physical Wired Ethernet network (excluding AVF Linux VM tap / container / VPN bridges)
        val ethEval = evaluated
            .filter { item ->
                if (!item.caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@filter false
                if (item.caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@filter false
                val iface = item.linkProps?.interfaceName?.trim().orEmpty()
                if (iface.isNotEmpty() && WirelessTelemetryParsers.isVirtualBridgeInterface(iface)) return@filter false
                val hasInternet = item.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val hasAddresses = !item.linkProps?.linkAddresses.isNullOrEmpty()
                hasInternet || (iface.isNotEmpty() && hasAddresses)
            }
            .sortedWith(
                compareByDescending<EvaluatedNetwork> { it.network == activeNet }
                    .thenByDescending { it.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
                    .thenByDescending { it.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
                    .thenByDescending {
                        maxOf(it.caps.linkDownstreamBandwidthKbps, it.caps.linkUpstreamBandwidthKbps)
                    },
            )
            .firstOrNull()

        // 2. Discover Wi-Fi network (even when secondary behind docked Ethernet)
        val wifiEval = evaluated
            .filter { item ->
                item.caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !item.caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            .sortedWith(
                compareByDescending<EvaluatedNetwork> { it.network == activeNet }
                    .thenByDescending { it.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
                    .thenByDescending { it.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) },
            )
            .firstOrNull()

        // 3. Build Wired Ethernet Telemetry Snapshot
        val isEthConnected = ethEval != null
        val isEthPrimary = isEthConnected && (
            ethEval.network == activeNet ||
                (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true &&
                    !WirelessTelemetryParsers.isVirtualBridgeInterface(activeLp?.interfaceName.orEmpty()))
            )
        val ethCaps = ethEval?.caps
        val ethMeta = inspectLinkMetadata(
            lp = ethEval?.linkProps,
            fallbackIface = if (isEthConnected) "eth0" else "None",
            isConnected = isEthConnected,
        )
        val ethDownKbps = ethCaps?.linkDownstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val ethUpKbps = ethCaps?.linkUpstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val (ethSpeedMbps, ethTierLabel) = WirelessTelemetryParsers.formatEthernetSpeedTier(
            downKbps = ethDownKbps,
            upKbps = ethUpKbps,
            isConnected = isEthConnected,
        )
        val ethThroughput = sampleInterfaceThroughput(
            tracker = ethernetRateTracker,
            iface = ethMeta.interfaceName,
            isConnected = isEthConnected,
            nowElapsedMs = nowElapsedMs,
        )
        val ethernetSnapshot = EthernetTelemetrySnapshot(
            isConnected = isEthConnected,
            interfaceName = if (isEthConnected) ethMeta.interfaceName else "None",
            isPrimaryDefaultRoute = isEthPrimary,
            isValidated = ethCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            isMetered = ethCaps != null && !ethCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            mtu = ethMeta.mtu,
            negotiatedSpeedMbps = ethSpeedMbps,
            downstreamBandwidthKbps = ethDownKbps,
            upstreamBandwidthKbps = ethUpKbps,
            linkSpeedTierLabel = ethTierLabel,
            ipStackLabel = ethMeta.ipStackLabel,
            dnsSummaryLabel = ethMeta.dnsSummaryLabel,
            wakeOnLanSupported = ethMeta.wakeOnLanSupported,
            isEmulatorVirtualNic = isEmulatorBuild,
            throughput = ethThroughput,
        )

        // 4. Build Wi-Fi Radio & Link Telemetry Snapshot
        val wifiCaps = wifiEval?.caps
        val wifiInfo: WifiInfo? = runCatching {
            val fromWifiEval = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) wifiCaps?.transportInfo as? WifiInfo else null)
                ?.takeIf { it.rssi > -120 }
            val fromActive = if (fromWifiEval == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (activeCaps?.transportInfo as? WifiInfo)?.takeIf { it.rssi > -120 }
            } else {
                null
            }
            val fromTrackedNet = if (fromWifiEval == null && fromActive == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val tracked = latestWifiNetwork
                ((if (tracked != null) cm?.getNetworkCapabilities(tracked)?.transportInfo as? WifiInfo else null)
                    ?: latestWifiTransportInfo)?.takeIf { it.rssi > -120 }
            } else {
                null
            }
            fromWifiEval ?: fromActive ?: fromTrackedNet ?: run {
                val elapsed = nowElapsedMs - lastLegacyWifiPollElapsedMs
                if (cachedLegacyWifiInfo == null || lastLegacyWifiPollElapsedMs == 0L || elapsed >= 2_500L || elapsed < 0L) {
                    lastLegacyWifiPollElapsedMs = nowElapsedMs
                    cachedLegacyWifiInfo = wm?.connectionInfo
                }
                cachedLegacyWifiInfo
            }
        }.getOrNull()

        val rssi = wifiInfo?.rssi ?: -127
        val freq = wifiInfo?.frequency?.coerceAtLeast(0) ?: 0
        val linkMbps = wifiInfo?.linkSpeed?.coerceAtLeast(0) ?: 0
        val txMbps = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) wifiInfo?.txLinkSpeedMbps?.coerceAtLeast(0) ?: linkMbps else linkMbps
        }.getOrDefault(linkMbps)
        val rxMbps = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) wifiInfo?.rxLinkSpeedMbps?.coerceAtLeast(0) ?: linkMbps else linkMbps
        }.getOrDefault(linkMbps)
        val stdCode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) wifiInfo?.wifiStandard ?: 0 else 0
        }.getOrDefault(0)
        val secType = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) wifiInfo?.currentSecurityType ?: -1 else -1
        }.getOrDefault(-1)
        val mloLinks = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && wifiInfo != null) {
                wifiInfo.affiliatedMloLinks.size
            } else {
                0
            }
        }.getOrDefault(0)

        val txLost = readWifiDoubleField(wifiInfo, "getLostTxPacketsPerSecond")
        val txRetry = readWifiDoubleField(wifiInfo, "getRetriedTxPacketsPerSecond")
        val txGood = readWifiDoubleField(wifiInfo, "getSuccessfulTxPacketsPerSecond")
        val rxGood = readWifiDoubleField(wifiInfo, "getSuccessfulRxPacketsPerSecond")

        val isWifiConnected = wifiEval != null || (rssi > -120 && freq > 0) ||
            (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
        val wifiMeta = inspectLinkMetadata(
            lp = wifiEval?.linkProps ?: if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) activeLp else null,
            fallbackIface = "wlan0",
            isConnected = isWifiConnected,
        )
        val cleanWifiIface = if (wifiMeta.interfaceName.startsWith("wlan") || wifiMeta.interfaceName.startsWith("wl")) {
            wifiMeta.interfaceName
        } else {
            "wlan0"
        }
        val isWifiPrimary = isWifiConnected && !isEthPrimary && (
            (wifiEval != null && wifiEval.network == activeNet) ||
                activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            )
        val wifiRouteRole = when {
            !isWifiConnected -> "Disconnected"
            isWifiPrimary -> "Primary Default Route"
            isEthPrimary -> "Standby (Ethernet Primary)"
            else -> "Secondary Link"
        }
        val wifiValidated = (wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) ||
            (isWifiPrimary && activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) ||
            (isWifiConnected && wifiCaps == null)
        val wifiMetered = wifiCaps != null && !wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val wifiDownKbps = wifiCaps?.linkDownstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val wifiUpKbps = wifiCaps?.linkUpstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val wifiThroughput = sampleInterfaceThroughput(
            tracker = wifiRateTracker,
            iface = cleanWifiIface,
            isConnected = isWifiConnected,
            nowElapsedMs = nowElapsedMs,
        )

        ensureWifiScanCallbackRegistered(wm)
        val surroundingScan = readSurroundingWifiScan(
            wm = wm,
            wifiInfo = wifiInfo,
            isWifiConnected = isWifiConnected,
            nowElapsedMs = nowElapsedMs,
        )
        val wifiCapabilities = readWifiRadioCapabilities(
            wm = wm,
            wifiInfo = wifiInfo,
            ifaceName = if (isWifiConnected) cleanWifiIface else "wlan0",
            activeStdCode = stdCode,
            activeFreqMhz = freq,
            nowElapsedMs = nowElapsedMs,
        )

        val wifiSnapshot = WifiTelemetrySnapshot(
            isConnected = isWifiConnected,
            transportLabel = if (isWifiConnected) "Wi-Fi" else "Disconnected",
            interfaceName = if (isWifiConnected) cleanWifiIface else "wlan0",
            isPrimaryDefaultRoute = isWifiPrimary,
            routeRoleLabel = wifiRouteRole,
            mtu = wifiMeta.mtu,
            isValidated = wifiValidated,
            isMetered = wifiMetered,
            ipStackLabel = wifiMeta.ipStackLabel,
            dnsSummaryLabel = wifiMeta.dnsSummaryLabel,
            wifiStandardCode = stdCode,
            wifiStandardLabel = if (isWifiConnected) WirelessTelemetryParsers.formatWifiStandard(stdCode) else "Disconnected",
            frequencyMhz = freq,
            bandAndChannelLabel = if (isWifiConnected) WirelessTelemetryParsers.formatBandAndChannel(freq) else "N/A",
            rssiDbm = if (isWifiConnected) rssi else -127,
            signalQualityPercent = if (isWifiConnected) WirelessTelemetryParsers.computeRssiQualityPercent(rssi) else 0,
            signalQualityLabel = if (isWifiConnected) WirelessTelemetryParsers.formatRssiQualityLabel(rssi) else "No Signal",
            txLinkSpeedMbps = if (isWifiConnected) txMbps else 0,
            rxLinkSpeedMbps = if (isWifiConnected) rxMbps else 0,
            linkSpeedMbps = if (isWifiConnected) linkMbps else 0,
            downstreamBandwidthKbps = wifiDownKbps,
            upstreamBandwidthKbps = wifiUpKbps,
            securityLabel = if (isWifiConnected) WirelessTelemetryParsers.formatWifiSecurityType(secType) else "N/A",
            mloLinkCount = if (isWifiConnected) mloLinks else 0,
            mloSummary = if (isWifiConnected && mloLinks > 1) "MLO Active ($mloLinks Links)" else "Single-Link",
            txLostPktsPerSec = if (isWifiConnected) txLost else 0.0,
            txRetriesPerSec = if (isWifiConnected) txRetry else 0.0,
            txSuccessPktsPerSec = if (isWifiConnected) txGood else 0.0,
            rxSuccessPktsPerSec = if (isWifiConnected) rxGood else 0.0,
            throughput = wifiThroughput,
            capabilities = wifiCapabilities,
            surroundingScan = surroundingScan,
        )

        val vpnSuffix = if (anyVpnActive) " + VPN" else ""
        val activeDefaultRouteSummary = when {
            isEthPrimary -> "Ethernet (${ethernetSnapshot.interfaceName})$vpnSuffix"
            isWifiPrimary -> "Wi-Fi (${wifiSnapshot.interfaceName})$vpnSuffix"
            activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular$vpnSuffix"
            isEthConnected -> "Ethernet (${ethernetSnapshot.interfaceName})$vpnSuffix"
            isWifiConnected -> "Wi-Fi (${wifiSnapshot.interfaceName})$vpnSuffix"
            anyVpnActive -> "VPN"
            else -> "Disconnected"
        }

        return ConnectivityBundle(
            totalThroughput = totalThroughput,
            wifi = wifiSnapshot,
            ethernet = ethernetSnapshot,
            activeDefaultRouteSummary = activeDefaultRouteSummary,
        )
    }

    private fun ensureWifiScanCallbackRegistered(wm: WifiManager?) {
        if (closed.get() || wm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        synchronized(registrationLock) {
            if (closed.get() || wifiScanCallbackRegistered) return
            wifiScanCallbackRegistered = true
            registeredWifiManager = wm
            runCatching {
                val cb = object : WifiManager.ScanResultsCallback() {
                    override fun onScanResultsAvailable() {
                        wifiScanResultsDirty = true
                    }
                }
                wm.registerScanResultsCallback({ runnable -> runnable.run() }, cb)
                wifiScanCallback = cb
            }
        }
    }

    private fun scheduleWifiCountryDumpsysIfPermitted(nowElapsedMs: Long) {
        if (closed.get()) return
        if (!hasDumpPermission()) {
            synchronized(privilegedCacheLock) {
                cachedDumpsysWifiMeta = WifiDumpsysRegMetadata()
            }
            return
        }
        if (wifiDumpDenied || wifiDumpsysRefreshInFlight) return
        val dt = nowElapsedMs - lastWifiDumpsysSampleElapsedMs
        if (lastWifiDumpsysSampleElapsedMs != 0L && dt in 0L until 15_000L) return
        wifiDumpsysRefreshInFlight = true
        lastWifiDumpsysSampleElapsedMs = nowElapsedMs
        runCatching {
            btStackExecutor.execute {
                try {
                    val lineFilter = WifiDumpsysLineFilter(WIFI_DUMPSYS_MAX_CHARS)
                    var denied = false
                    val filtered = runBoundedCommandLines(
                        command = listOf("/system/bin/dumpsys", "wifi"),
                        maxLines = 30_000,
                        maxChars = WIFI_DUMPSYS_MAX_CHARS,
                        onFinish = { sb -> if (!denied) lineFilter.finish(sb) },
                    ) { line, sb ->
                        if (line.contains("Permission Denial", ignoreCase = true) ||
                            line.contains("Can't find service", ignoreCase = true)
                        ) {
                            denied = true
                            false
                        } else {
                            lineFilter.accept(line, sb)
                        }
                    }
                    if (denied) {
                        wifiDumpDenied = true
                        synchronized(privilegedCacheLock) {
                            cachedDumpsysWifiMeta = WifiDumpsysRegMetadata()
                            lastWifiCapSampleElapsedMs = 0L
                        }
                    } else {
                        val parsed = WirelessTelemetryParsers.parseWifiDumpsysRegMetadata(filtered)
                        if (hasUsefulWifiDumpsysMetadata(parsed)) {
                            synchronized(privilegedCacheLock) {
                                if (!closed.get() && hasDumpPermission()) {
                                    val prev = cachedDumpsysWifiMeta
                                    cachedDumpsysWifiMeta = parsed
                                    if (parsed != prev) {
                                        lastWifiCapSampleElapsedMs = 0L
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Ignore process failures on restricted sandboxes
                } finally {
                    wifiDumpsysRefreshInFlight = false
                }
            }
        }.onFailure {
            wifiDumpsysRefreshInFlight = false
        }
    }

    @android.annotation.SuppressLint("DiscouragedApi")
    private fun queryWifiResourcesOverlayFlags(): Pair<Boolean?, Boolean?> {
        cachedWifiOverlayFlags?.let { return it }
        val pkgCandidates = listOf(
            "com.google.android.wifi.resources",
            "com.android.wifi.resources",
        )
        for (pkg in pkgCandidates) {
            val res = runCatching { context.packageManager.getResourcesForApplication(pkg) }.getOrNull() ?: continue
            val staId = runCatching { res.getIdentifier("config_wifi6ghzSupport", "bool", pkg) }.getOrDefault(0)
            val sapId = runCatching { res.getIdentifier("config_wifiSoftap6ghzSupported", "bool", pkg) }.getOrDefault(0)
            if (staId != 0 || sapId != 0) {
                val staVal = if (staId != 0) runCatching { res.getBoolean(staId) }.getOrNull() else null
                val sapVal = if (sapId != 0) runCatching { res.getBoolean(sapId) }.getOrNull() else null
                return (staVal to sapVal).also { cachedWifiOverlayFlags = it }
            }
        }
        return (null to null).also { cachedWifiOverlayFlags = it }
    }

    private fun readWifiKernelDriverName(ifaceName: String): String {
        cachedWifiKernelDriver?.let { return it }
        val cleanIface = ifaceName.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "wlan0" }
        val candidates = if (cleanIface == "wlan0") listOf("wlan0") else listOf(cleanIface, "wlan0")
        for (iface in candidates) {
            val link = File(netSysfsRoot, "$iface/device/driver")
            val resolved = runCatching {
                if (link.exists()) link.canonicalFile.name else ""
            }.getOrDefault("")
                .trim()
                .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                .take(20)
            if (resolved.isNotEmpty() && resolved != "driver") {
                cachedWifiKernelDriver = resolved
                return resolved
            }
        }
        for (mod in listOf("iwlwifi", "mt7925e", "mt7921e", "ath12k_pci", "ath11k_pci", "brcmfmac")) {
            val present = runCatching { File("/sys/module/$mod").isDirectory }.getOrDefault(false)
            if (present) {
                cachedWifiKernelDriver = mod
                return mod
            }
        }
        return ""
    }

    private fun resolveRegulatoryRegion(
        wm: WifiManager?,
        hasLocationPerm: Boolean,
        isLocationEnabled: Boolean,
        nowElapsedMs: Long,
    ): Pair<String, String> {
        scheduleWifiCountryDumpsysIfPermitted(nowElapsedMs)
        cachedDumpsysWifiMeta.countryAndSource?.let { return it }

        if (wm != null && hasLocationPerm) {
            val cacheKey = "WifiManager.getCountryCode"
            val method = resolveMethodOnce(cacheKey, wm.javaClass, "getCountryCode")
            val sysCountry = if (method != null) {
                try {
                    (method.invoke(wm) as? String)?.trim()?.uppercase(java.util.Locale.US)
                } catch (t: Throwable) {
                    if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
                    null
                }
            } else {
                null
            }
            if (WirelessTelemetryParsers.isValidRegulatoryCountryCode(sysCountry)) {
                return sysCountry!! to "WifiManager RegDomain"
            }
        }

        if (hasLocationPerm && isLocationEnabled) {
            latestBeaconCountry80211d?.takeIf { WirelessTelemetryParsers.isValidRegulatoryCountryCode(it) }?.let {
                return it to "802.11d AP Beacon"
            }
        }

        val tm = runCatching { context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }.getOrNull()
        val netIso = runCatching { tm?.networkCountryIso?.trim()?.uppercase(java.util.Locale.US) }.getOrNull()
        if (WirelessTelemetryParsers.isValidRegulatoryCountryCode(netIso)) {
            return netIso!! to "Telephony Network"
        }
        val simIso = runCatching { tm?.simCountryIso?.trim()?.uppercase(java.util.Locale.US) }.getOrNull()
        if (WirelessTelemetryParsers.isValidRegulatoryCountryCode(simIso)) {
            return simIso!! to "SIM Country"
        }

        val localeIso = java.util.Locale.getDefault().country.trim().uppercase(java.util.Locale.US)
        if (WirelessTelemetryParsers.isValidRegulatoryCountryCode(localeIso)) {
            return localeIso to "System Locale (Fallback)"
        }
        return "Unknown" to "Unavailable"
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun readWifiRadioCapabilities(
        wm: WifiManager?,
        wifiInfo: WifiInfo?,
        ifaceName: String,
        activeStdCode: Int,
        activeFreqMhz: Int,
        nowElapsedMs: Long,
    ): WifiRadioCapabilities {
        if (wm == null) return WifiRadioCapabilities()

        val hasNearbyPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasLocationPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        val maxTxPhy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wifiInfo?.maxSupportedTxLinkSpeedMbps?.coerceAtLeast(0) ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        val maxRxPhy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wifiInfo?.maxSupportedRxLinkSpeedMbps?.coerceAtLeast(0) ?: 0 }.getOrDefault(0)
        } else {
            0
        }

        val hasDumpPerm = hasDumpPermission()
        val locEnabled = isLocationServicesEnabled()
        val (cc, ccSrc) = resolveRegulatoryRegion(wm, hasLocationPerm, locEnabled, nowElapsedMs)
        val dt = nowElapsedMs - lastWifiCapSampleElapsedMs
        if (cachedWifiCapabilities.isCapabilitiesQueried &&
            lastWifiCapSampleElapsedMs != 0L &&
            dt in 0L until 5_000L &&
            hasNearbyPerm == cachedWifiCapabilities.hasNearbyWifiPermission &&
            cachedWifiCapHasLocationPerm == hasLocationPerm &&
            cachedWifiCapHasDumpPerm == hasDumpPerm &&
            cc == cachedWifiCapabilities.countryCode &&
            ccSrc == cachedWifiCapabilities.countryCodeSource
        ) {
            return cachedWifiCapabilities.copy(
                maxTxLinkSpeedMbps = maxTxPhy,
                maxRxLinkSpeedMbps = maxRxPhy,
            )
        }
        lastWifiCapSampleElapsedMs = nowElapsedMs

        val sup24 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.is24GHzBandSupported }.getOrDefault(true)
        } else {
            true
        } || (activeFreqMhz in 2401..2495)
        val sup5 = runCatching { wm.is5GHzBandSupported }.getOrDefault(false) || (activeFreqMhz in 5150..5895)
        val sup6 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.is6GHzBandSupported }.getOrDefault(false)
        } else {
            false
        } || (activeFreqMhz in 5925..7125)
        val sup60 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.is60GHzBandSupported }.getOrDefault(false)
        } else {
            false
        }

        val sup11abg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_LEGACY) }.getOrDefault(true)
        } else {
            true
        } || activeStdCode >= 1
        val sup11n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11N) }.getOrDefault(true)
        } else {
            true
        } || activeStdCode >= 4
        val sup11ac = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AC) }.getOrDefault(sup5)
        } else {
            sup5
        } || activeStdCode in listOf(5, 6, 8)
        val sup11ax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AX) }.getOrDefault(false)
        } else {
            false
        } || activeStdCode in listOf(6, 8) || sup6
        val sup11ad = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11AD) }.getOrDefault(false)
        } else {
            false
        } || activeStdCode == 7
        val sup11be = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { wm.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11BE) }.getOrDefault(false)
        } else {
            false
        } || activeStdCode == 8

        val supSae = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { wm.isWpa3SaeSupported }.getOrDefault(false)
        } else {
            false
        }
        val supSaeH2e = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.isWpa3SaeH2eSupported }.getOrDefault(false)
        } else {
            false
        }
        val supSaePk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.isWpa3SaePublicKeySupported }.getOrDefault(false)
        } else {
            false
        }
        val supOwe = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { wm.isEnhancedOpenSupported }.getOrDefault(false)
        } else {
            false
        }
        val supSuiteB = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { wm.isWpa3SuiteBSupported }.getOrDefault(false)
        } else {
            false
        }
        val supTls13 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { wm.isTlsV13Supported }.getOrDefault(false)
        } else {
            false
        }
        val supTofu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { wm.isTrustOnFirstUseSupported }.getOrDefault(false)
        } else {
            false
        }
        val supDpp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { wm.isEasyConnectSupported }.getOrDefault(false)
        } else {
            false
        }
        val supWpa2 = if (Build.VERSION.SDK_INT >= 35) {
            runCatching { wm.isWpaPersonalSupported }.getOrDefault(true)
        } else {
            true
        }

        val supDbs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { wm.isDualBandSimultaneousSupported }.getOrDefault(false)
        } else {
            false
        }
        val supT2lm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { wm.isTidToLinkMappingNegotiationSupported }.getOrDefault(false)
        } else {
            false
        }
        val supMbb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { wm.isMakeBeforeBreakWifiSwitchingSupported }.getOrDefault(false)
        } else {
            false
        }
        val supStaAp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isStaApConcurrencySupported }.getOrDefault(false)
        } else {
            false
        }
        val scanThrottle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.isScanThrottleEnabled }.getOrDefault(true)
        } else {
            true
        }

        var channelQueryOk = false
        var allowed24: List<Pair<Int, Int>> = emptyList()
        var usable24: List<Int> = emptyList()
        var allowed5: List<Pair<Int, Int>> = emptyList()
        var usable5: List<Int> = emptyList()
        var allowed6: List<Pair<Int, Int>> = emptyList()
        var usable6: List<Int> = emptyList()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && (hasNearbyPerm || hasLocationPerm)) {
            val opSta = WifiAvailableChannel.OP_MODE_STA
            fun extractFreqWidths(list: List<WifiAvailableChannel>): List<Pair<Int, Int>> = list.map { ch ->
                val w = if (Build.VERSION.SDK_INT >= 36) {
                    runCatching { ch.channelWidth }.getOrDefault(0)
                } else {
                    0
                }
                ch.frequencyMhz to w
            }

            if (sup24) {
                runCatching {
                    allowed24 = extractFreqWidths(wm.getAllowedChannels(1, opSta))
                    usable24 = wm.getUsableChannels(1, opSta).map { it.frequencyMhz }
                    channelQueryOk = true
                }
            }
            if (sup5) {
                // WifiManager.getAllowedChannels requires WIFI_BAND_5_GHZ_WITH_DFS = 6 (passing 2 throws IllegalArgumentException)
                runCatching {
                    val rawAllowed = wm.getAllowedChannels(6, opSta)
                    val rawUsable = wm.getUsableChannels(6, opSta)
                    allowed5 = extractFreqWidths(rawAllowed)
                    usable5 = rawUsable.map { it.frequencyMhz }
                    channelQueryOk = true
                }.onFailure {
                    runCatching {
                        allowed5 = extractFreqWidths(wm.getAllowedChannels(2, opSta))
                        usable5 = wm.getUsableChannels(2, opSta).map { it.frequencyMhz }
                        channelQueryOk = true
                    }
                }
            }
            if (sup6) {
                runCatching {
                    allowed6 = extractFreqWidths(wm.getAllowedChannels(8, opSta))
                    usable6 = wm.getUsableChannels(8, opSta).map { it.frequencyMhz }
                    channelQueryOk = true
                }
            }
        }

        val summary24 = WirelessTelemetryParsers.summarizeAllowedBandChannels(
            bandGhz = 2,
            allowedFreqsWidths = allowed24,
            usableFreqs = usable24,
            isBandSupported = sup24,
            supports11be = sup11be,
            supports11axOrAc = sup11ax || sup11ac,
            supports11n = sup11n,
        )
        val summary5 = WirelessTelemetryParsers.summarizeAllowedBandChannels(
            bandGhz = 5,
            allowedFreqsWidths = allowed5,
            usableFreqs = usable5,
            isBandSupported = sup5,
            supports11be = sup11be,
            supports11axOrAc = sup11ax || sup11ac,
            supports11n = sup11n,
        )
        val (overlaySta6g, overlaySap6g) = queryWifiResourcesOverlayFlags()
        val dumpsysMeta = cachedDumpsysWifiMeta
        val resSta6g = overlaySta6g ?: dumpsysMeta.wifiResConfig6GhzSta
        val resSap6g = overlaySap6g ?: dumpsysMeta.wifiResConfig6GhzSoftAp
        val driver6gEmpty = if (dumpsysMeta.driver6GhzChannelListSeen) {
            dumpsysMeta.driver6GhzChannelListEmpty
        } else {
            null
        }
        val kernelDriver = readWifiKernelDriverName(ifaceName).ifBlank {
            if (dumpsysMeta.mentionsIwlwifi) "iwlwifi" else ""
        }
        val is6gHwCapable = sup6 || sup11be || resSta6g == true || resSap6g == true

        val summary6 = WirelessTelemetryParsers.evaluateSixGhzBandSummary(
            allowedFreqsWidths = allowed6,
            usableFreqs = usable6,
            osReports6GhzSupported = sup6,
            supports11be = sup11be,
            supports11axOrAc = sup11ax || sup11ac,
            supports11n = sup11n,
            countryCode = cc,
            wifiKernelDriver = kernelDriver,
            wifiResConfig6GhzSta = resSta6g,
            wifiResConfig6GhzSoftAp = resSap6g,
            driver6GhzChannelListEmpty = driver6gEmpty,
        )

        return WifiRadioCapabilities(
            isCapabilitiesQueried = true,
            hasNearbyWifiPermission = hasNearbyPerm,
            channelQuerySucceeded = channelQueryOk,
            supports11beWifi7 = sup11be,
            supports11axWifi6 = sup11ax,
            supports11acWifi5 = sup11ac,
            supports11nWifi4 = sup11n,
            supports11abgLegacy = sup11abg,
            supports11adWigig = sup11ad,
            supports24Ghz = sup24,
            supports5Ghz = sup5,
            supports6Ghz = sup6,
            supports60Ghz = sup60,
            wifiKernelDriver = kernelDriver,
            wifiResConfig6GhzSta = resSta6g,
            wifiResConfig6GhzSoftAp = resSap6g,
            driver6GhzChannelListEmpty = driver6gEmpty,
            is6GhzHardwareCapable = is6gHwCapable,
            maxTxLinkSpeedMbps = maxTxPhy,
            maxRxLinkSpeedMbps = maxRxPhy,
            supportsWpa3Sae = supSae,
            supportsSaeH2e = supSaeH2e,
            supportsSaePk = supSaePk,
            supportsOwe = supOwe,
            supportsWpa3SuiteB192 = supSuiteB,
            supportsTlsV13 = supTls13,
            supportsTrustOnFirstUse = supTofu,
            supportsEasyConnectDpp = supDpp,
            supportsWpa2Personal = supWpa2,
            supportsDualBandSimultaneous = supDbs,
            supportsMloTidToLinkMapping = supT2lm,
            supportsMakeBeforeBreak = supMbb,
            supportsStaApConcurrency = supStaAp,
            isScanThrottleEnabled = scanThrottle,
            countryCode = cc,
            countryCodeSource = ccSrc,
            band24Ghz = summary24,
            band5Ghz = summary5,
            band6Ghz = summary6,
        ).also {
            cachedWifiCapabilities = it
            cachedWifiCapHasLocationPerm = hasLocationPerm
            cachedWifiCapHasDumpPerm = hasDumpPerm
        }
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun readSurroundingWifiScan(
        wm: WifiManager?,
        wifiInfo: WifiInfo?,
        isWifiConnected: Boolean,
        nowElapsedMs: Long,
    ): WifiScanTelemetrySnapshot {
        val wifiEnabled = runCatching { wm?.isWifiEnabled ?: false }.getOrDefault(false) || isWifiConnected
        val hasScanPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val locEnabled = isLocationServicesEnabled()

        if (wm == null || !wifiEnabled || !hasScanPerm || !locEnabled) {
            latestBeaconCountry80211d = null
            return WifiScanTelemetrySnapshot(
                hasScanLocationPermission = hasScanPerm,
                isLocationEnabled = locEnabled,
                isWifiEnabled = wifiEnabled,
            ).also { cachedWifiScanSnapshot = it }
        }

        val dt = nowElapsedMs - lastWifiScanSampleElapsedMs
        if (!wifiScanResultsDirty &&
            lastWifiScanSampleElapsedMs != 0L &&
            dt in 0L until 4_000L &&
            cachedWifiScanSnapshot.hasScanLocationPermission == hasScanPerm &&
            cachedWifiScanSnapshot.isLocationEnabled == locEnabled
        ) {
            return cachedWifiScanSnapshot
        }
        wifiScanResultsDirty = false
        lastWifiScanSampleElapsedMs = nowElapsedMs

        val rawResults: List<ScanResult> = runCatching { wm.scanResults.orEmpty() }.getOrDefault(emptyList())
        val activeBssid = runCatching { wifiInfo?.bssid?.trim()?.lowercase(java.util.Locale.US) }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }

        val refElapsedUs = maxOf(nowElapsedMs * 1_000L, SystemClock.elapsedRealtime() * 1_000L)
        var c24 = 0
        var c5 = 0
        var c6 = 0
        var minAgeSec = Float.MAX_VALUE
        var bestBeaconCountry: String? = null

        val parsedAps = ArrayList<SurroundingWifiAp>(rawResults.size.coerceAtMost(80))
        val sortedRaw = rawResults.sortedWith(
            compareByDescending<ScanResult> { sr ->
                val b = sr.BSSID?.trim()?.lowercase(java.util.Locale.US)
                isWifiConnected && activeBssid != null && b == activeBssid
            }.thenByDescending { it.level },
        )

        for (sr in sortedRaw) {
            val freq = sr.frequency
            val band = WirelessTelemetryParsers.bandGhzForFrequency(freq)
            when (band) {
                2 -> c24++
                5 -> c5++
                6 -> c6++
            }
            if (parsedAps.size >= 80) continue

            val rawSsidStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { sr.wifiSsid?.toString() }.getOrNull() ?: sr.SSID
            } else {
                sr.SSID
            }
            val (ssidLabel, isHidden) = WirelessTelemetryParsers.sanitizeSsidDisplay(rawSsidStr)
            val cleanBssid = sr.BSSID?.trim()?.lowercase(java.util.Locale.US)?.ifBlank { "00:00:00:00:00:00" }
                ?: "00:00:00:00:00:00"
            val isConnectedAp = isWifiConnected && activeBssid != null && cleanBssid == activeBssid
            val (bwMhz, bwLabel) = WirelessTelemetryParsers.formatChannelBandwidth(sr.channelWidth)
            val stdCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { sr.wifiStandard }.getOrDefault(0)
            } else {
                0
            }
            val secTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { sr.securityTypes }.getOrDefault(IntArray(0))
            } else {
                IntArray(0)
            }
            val (secSummary, baseBadges) = WirelessTelemetryParsers.formatScanCapabilitiesSecurity(
                capabilitiesRaw = sr.capabilities.orEmpty(),
                securityTypes = secTypes,
            )

            val ies = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val rawIes = sr.informationElements.orEmpty()
                    val pairs = ArrayList<Pair<Int, ByteArray>>(rawIes.size)
                    for (ie in rawIes) {
                        val buf = ie.bytes.duplicate()
                        val len = buf.remaining().coerceIn(0, 255)
                        val arr = ByteArray(len)
                        buf.get(arr)
                        pairs += ie.id to arr
                    }
                    WirelessTelemetryParsers.parse80211InformationElements(pairs)
                }.getOrDefault(ParsedBeaconIes())
            } else {
                ParsedBeaconIes()
            }

            if (ies.countryCode80211d != null && (isConnectedAp || bestBeaconCountry == null)) {
                bestBeaconCountry = ies.countryCode80211d
            }

            val mloCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { sr.affiliatedMloLinks.size }.getOrDefault(0)
            } else {
                0
            }
            val hasTwt = if (Build.VERSION.SDK_INT >= 35) {
                runCatching { sr.isTwtResponder }.getOrDefault(false)
            } else {
                false
            }
            val has11az = if (Build.VERSION.SDK_INT >= 35) {
                runCatching { sr.is80211azNtbResponder }.getOrDefault(false)
            } else {
                false
            }
            val has11mc = runCatching { sr.is80211mcResponder }.getOrDefault(false)
            val isPasspoint = runCatching { sr.isPasspointNetwork }.getOrDefault(false)

            val badges = LinkedHashSet<String>(baseBadges.size + 6).apply {
                addAll(baseBadges)
                if (ies.fastTransition11r) add("11r")
                if (ies.neighborReport11k) add("11k")
                if (ies.bssTransition11v) add("11v")
                if (mloCount > 1) add("MLO (${mloCount}L)")
                if (hasTwt) add("TWT")
                if (has11az) add("11az")
                else if (has11mc) add("11mc")
                if (isPasspoint) add("Passpoint")
            }.toList()

            val ageSec = if (sr.timestamp > 0L && refElapsedUs >= sr.timestamp) {
                ((refElapsedUs - sr.timestamp) / 1_000_000f).coerceIn(0f, 3_600f)
            } else {
                0f
            }
            if (ageSec < minAgeSec) minAgeSec = ageSec

            parsedAps += SurroundingWifiAp(
                ssid = ssidLabel,
                isHiddenSsid = isHidden,
                bssid = cleanBssid,
                maskedBssid = WirelessTelemetryParsers.maskBssid(cleanBssid),
                isConnectedAp = isConnectedAp,
                bandGhz = band,
                bandLabel = WirelessTelemetryParsers.bandLabelForFrequency(freq),
                primaryFreqMhz = freq,
                centerFreq0Mhz = sr.centerFreq0.coerceAtLeast(0),
                channelNumber = WirelessTelemetryParsers.frequencyMhzToChannel(freq),
                channelWidthMhz = bwMhz,
                channelWidthLabel = bwLabel,
                isDfsChannel = WirelessTelemetryParsers.is5GhzDfsChannel(freq),
                isPscChannel = WirelessTelemetryParsers.is6GhzPscChannel(freq),
                wifiStandardCode = stdCode,
                wifiStandardLabel = WirelessTelemetryParsers.formatWifiStandardForBand(stdCode, freq),
                securitySummary = secSummary,
                capabilityBadges = badges,
                rssiDbm = sr.level,
                signalPercent = WirelessTelemetryParsers.computeRssiQualityPercent(sr.level),
                mloAffiliatedLinkCount = mloCount,
                countryCode80211d = ies.countryCode80211d,
                qbssStationCount = ies.qbssStationCount,
                qbssChannelUtilizationPct = ies.qbssChannelUtilizationPct,
                ageSeconds = ageSec,
            )
        }

        latestBeaconCountry80211d = bestBeaconCountry

        return WifiScanTelemetrySnapshot(
            hasScanLocationPermission = hasScanPerm,
            isLocationEnabled = locEnabled,
            isWifiEnabled = wifiEnabled,
            totalApCount = rawResults.size,
            count24Ghz = c24,
            count5Ghz = c5,
            count6Ghz = c6,
            lastScanAgeSeconds = if (minAgeSec < Float.MAX_VALUE) minAgeSec else -1f,
            accessPoints = parsedAps,
        ).also { cachedWifiScanSnapshot = it }
    }

    @Suppress("MissingPermission")
    private fun readBluetooth(nowElapsedMs: Long): BluetoothTelemetrySnapshot {
        val hasDumpPerm = hasDumpPermission()
        val hasPerm = hasBluetoothConnectPermission()
        if (!hasDumpPerm || !hasPerm) {
            synchronized(privilegedCacheLock) {
                cachedBtDumpsysText = ""
                btDumpsysGeneration++
                cachedLogcatCodecKey = ""
                cachedLogcatCodecSnapshot = null
                cachedAudioDropStats = BluetoothAudioDropStats()
            }
        }

        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btMgr?.adapter

        // 1. Zero-permission AudioManager output routing inspection
        val outputs = runCatching { audioMgr?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty() }.getOrDefault(emptyList())
        val isVoiceMode = audioMgr?.mode == AudioManager.MODE_IN_COMMUNICATION || audioMgr?.mode == AudioManager.MODE_IN_CALL
        val bleOutput = outputs.firstOrNull { d ->
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                d.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && d.type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
                )
        }
        val a2dpOutput = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val scoOutput = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val btOutput = if (isVoiceMode) {
            bleOutput ?: scoOutput ?: a2dpOutput
        } else {
            a2dpOutput ?: bleOutput ?: scoOutput
        }
        val activeOutput = btOutput ?: outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_HDMI
        } ?: outputs.firstOrNull()

        val cleanProdName = WirelessTelemetryParsers.sanitizePeripheralDisplayName(
            activeOutput?.productName?.toString() ?: "Internal",
        )
        val routeName = when (activeOutput?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP ($cleanProdName)"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth HFP/SCO ($cleanProdName)"
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE Audio Unicast ($cleanProdName)"
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> "BLE Auracast Broadcast ($cleanProdName)"
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "DisplayPort / HDMI ($cleanProdName)"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio ($cleanProdName)"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "3.5mm Wired Audio"
            else -> "Built-in Speakers ($cleanProdName)"
        }

        val audioModeLabel = when (audioMgr?.mode) {
            AudioManager.MODE_IN_COMMUNICATION -> "VoIP / Communication (SCO/BLE)"
            AudioManager.MODE_IN_CALL -> "Voice Call"
            AudioManager.MODE_RINGTONE -> "Ringtone"
            else -> "Normal (Media)"
        }

        val defaultRateHz = activeOutput?.sampleRates?.maxOrNull() ?: 48_000
        var codecName = when (btOutput?.type) {
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "LC3 (LE Audio)"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "mSBC / CVSD (HFP Voice)"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "A2DP Audio Stream"
            else -> "None (No Active Bluetooth Audio)"
        }
        var sampleRateStr = String.format(java.util.Locale.US, "%.1f kHz", defaultRateHz / 1_000.0)
        var bitsStr = "24-bit"
        var channelStr = "Stereo"
        var qualityStr = if (btOutput != null) "Active Stream" else "Idle"
        var selectableSummary = "Connect Bluetooth headphones to inspect"

        if (adapter == null) {
            return BluetoothTelemetrySnapshot(
                isAdapterEnabled = false,
                hasConnectPermission = hasPerm,
                connectionStateLabel = "No Adapter",
                audioCodec = BluetoothAudioCodecSnapshot(
                    activeRouteLabel = routeName,
                    activeCodecName = codecName,
                    sampleRateLabel = sampleRateStr,
                    bitsPerSampleLabel = bitsStr,
                    channelModeLabel = channelStr,
                    bitrateOrQualityLabel = qualityStr,
                    selectableCodecsSummary = selectableSummary,
                    communicationModeLabel = audioModeLabel,
                    isBluetoothAudioActive = btOutput != null,
                ),
            )
        }

        val isEnabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        val le2m = runCatching { adapter.isLe2MPhySupported }.getOrDefault(false)
        val leCoded = runCatching { adapter.isLeCodedPhySupported }.getOrDefault(false)
        val leAudio = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) adapter.isLeAudioSupported == 10 else false
        }.getOrDefault(false)
        val leBroadcast = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                adapter.isLeAudioBroadcastSourceSupported == 10 || adapter.isLeAudioBroadcastAssistantSupported == 10
            } else {
                false
            }
        }.getOrDefault(false)

        if (!hasPerm) {
            return BluetoothTelemetrySnapshot(
                isAdapterEnabled = isEnabled,
                hasConnectPermission = false,
                connectionStateLabel = if (isEnabled) "On (Grant Permission)" else "Off",
                le2MPhySupported = le2m,
                leCodedPhySupported = leCoded,
                leAudioSupported = leAudio,
                leAudioBroadcastSupported = leBroadcast,
                audioCodec = BluetoothAudioCodecSnapshot(
                    activeRouteLabel = routeName,
                    activeCodecName = codecName,
                    sampleRateLabel = sampleRateStr,
                    bitsPerSampleLabel = bitsStr,
                    channelModeLabel = channelStr,
                    bitrateOrQualityLabel = qualityStr,
                    selectableCodecsSummary = "Grant BLUETOOTH_CONNECT to inspect A2DP codecs",
                    communicationModeLabel = audioModeLabel,
                    isBluetoothAudioActive = btOutput != null,
                ),
            )
        }

        // Bind A2DP profile proxy lazily and listen for A2DP connection/codec state changes
        ensureA2dpBroadcastReceiverRegistered()
        if (!closed.get() && isEnabled) {
            val shouldRequest = synchronized(registrationLock) {
                if (closed.get() || a2dpProxyRequested) {
                    false
                } else {
                    a2dpProxyRequested = true
                    a2dpAdapter = adapter
                    true
                }
            }
            if (shouldRequest) {
                runCatching {
                    adapter.getProfileProxy(
                        context.applicationContext,
                        object : BluetoothProfile.ServiceListener {
                            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                                if (profile != BluetoothProfile.A2DP) return
                                val a2dp = proxy as? BluetoothA2dp ?: return
                                val closeImmediately = synchronized(registrationLock) {
                                    if (closed.get()) {
                                        true
                                    } else {
                                        a2dpProxy = a2dp
                                        false
                                    }
                                }
                                if (closeImmediately) {
                                    runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp) }
                                } else {
                                    onA2dpConnectionOrProxyChanged()
                                }
                            }

                            override fun onServiceDisconnected(profile: Int) {
                                if (profile == BluetoothProfile.A2DP) {
                                    synchronized(registrationLock) {
                                        a2dpProxy = null
                                    }
                                    cachedA2dpCodecInfo = null
                                    lastProbedA2dpDevice = null
                                }
                            }
                        },
                        BluetoothProfile.A2DP,
                    )
                }
            }
        }

        val maxAudio = run {
            val cacheKey = "BluetoothAdapter.getMaxConnectedAudioDevices"
            val m = resolveMethodOnce(cacheKey, adapter.javaClass, "getMaxConnectedAudioDevices")
            if (m != null) {
                try {
                    ((m.invoke(adapter) as? Number)?.toInt() ?: 1).coerceAtLeast(1)
                } catch (t: Throwable) {
                    if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
                    1
                }
            } else {
                1
            }
        }

        // Inspect A2DP codec status only when an A2DP sink is connected (never pass null device)
        val proxyAdapter: A2dpProxyAdapter? = testA2dpProxyAdapter ?: a2dpProxy?.let { realProxy ->
            object : A2dpProxyAdapter {
                override fun connectedDevices(): List<BluetoothDevice> =
                    runCatching { realProxy.connectedDevices.orEmpty() }.getOrDefault(emptyList())

                override fun queryCodecStatus(device: BluetoothDevice): CachedA2dpCodecInfo? =
                    probeA2dpCodecStatusOnce(realProxy, device)
            }
        }
        if (proxyAdapter != null) {
            val activeDevice = runCatching { proxyAdapter.connectedDevices().firstOrNull() }.getOrNull()
            if (activeDevice == null) {
                cachedA2dpCodecInfo = null
                lastProbedA2dpDevice = null
            } else {
                if (!a2dpCodecStatusDenied && (a2dpCodecDirty || activeDevice != lastProbedA2dpDevice)) {
                    a2dpCodecDirty = false
                    lastProbedA2dpDevice = activeDevice
                    cachedA2dpCodecInfo = try {
                        proxyAdapter.queryCodecStatus(activeDevice)
                    } catch (t: Throwable) {
                        val root = (t as? InvocationTargetException)?.targetException ?: t
                        if (root is SecurityException) {
                            a2dpCodecStatusDenied = true
                        }
                        null
                    }
                }
                val info = cachedA2dpCodecInfo
                if (info != null) {
                    if (info.codecType >= 0) {
                        codecName = WirelessTelemetryParsers.formatBluetoothCodecType(info.codecType)
                        sampleRateStr = WirelessTelemetryParsers.formatBluetoothSampleRate(info.sampleRate)
                        bitsStr = WirelessTelemetryParsers.formatBluetoothBitsPerSample(info.bitsPerSample)
                        channelStr = WirelessTelemetryParsers.formatBluetoothChannelMode(info.channelMode)
                        qualityStr = WirelessTelemetryParsers.formatBluetoothBitrateQuality(info.codecType, info.codecSpecific1)
                    }
                    if (!info.selectableSummary.isNullOrEmpty()) {
                        selectableSummary = info.selectableSummary
                    }
                }
            }
        }

        // Enumerate bonded + GATT connected peripherals
        val bondedSet = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val gattConnected = runCatching { btMgr.getConnectedDevices(BluetoothProfile.GATT).toSet() }.getOrDefault(emptySet())
        val allDevices = LinkedHashSet<BluetoothDevice>().apply {
            addAll(gattConnected)
            addAll(bondedSet)
        }

        val peripherals = allDevices.mapNotNull { dev ->
            val rawName = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cleanName = WirelessTelemetryParsers.sanitizePeripheralDisplayName(rawName)
            val isConn = gattConnected.contains(dev) || run {
                val cacheKey = "BluetoothDevice.isConnected"
                val m = resolveMethodOnce(cacheKey, dev.javaClass, "isConnected")
                if (m != null) {
                    try {
                        (m.invoke(dev) as? Boolean) ?: false
                    } catch (t: Throwable) {
                        if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
                        false
                    }
                } else {
                    false
                }
            }
            val batt = run {
                val cacheKey = "BluetoothDevice.getBatteryLevel"
                val m = resolveMethodOnce(cacheKey, dev.javaClass, "getBatteryLevel")
                if (m != null) {
                    try {
                        (m.invoke(dev) as? Number)?.toInt() ?: -1
                    } catch (t: Throwable) {
                        if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
                        -1
                    }
                } else {
                    -1
                }
            }
            val dType = runCatching { dev.type }.getOrDefault(0)
            val btClass = runCatching { dev.bluetoothClass }.getOrNull()
            val majorClass = btClass?.majorDeviceClass ?: 0
            val fullClass = btClass?.deviceClass ?: 0
            val cat = WirelessTelemetryParsers.formatPeripheralCategory(majorClass, fullClass, cleanName)
            val profSummary = when {
                isConn && dType == 2 -> "Connected (BLE GATT / HID)"
                isConn && cat.contains("Audio") -> "Connected (A2DP / Audio)"
                isConn -> "Connected"
                else -> "Paired (Standby)"
            }
            BluetoothPeripheralReading(
                name = cleanName,
                transportTypeLabel = WirelessTelemetryParsers.formatBluetoothDeviceType(dType),
                categoryLabel = cat,
                isConnected = isConn,
                profilesSummary = profSummary,
                batteryPercent = batt,
            )
        }.sortedWith(compareByDescending<BluetoothPeripheralReading> { it.isConnected }.thenBy { it.name })

        // Refresh stack-level A2DP / HFP / LE Audio frame drop & underflow counters asynchronously off the UI thread
        val isScoOn = isVoiceMode && scoOutput != null
        val isLeAudioActive = bleOutput != null && (btOutput == bleOutput)

        if (hasDumpPerm) {
            val elapsedSinceLast = nowElapsedMs - lastBtStackSampleElapsedMs
            if (!closed.get() && !btStackDumpDenied && !btStackRefreshInFlight &&
                (lastBtStackSampleElapsedMs == 0L || elapsedSinceLast >= 3_000L || elapsedSinceLast < 0L)
            ) {
                btStackRefreshInFlight = true
                lastBtStackSampleElapsedMs = nowElapsedMs
                runCatching {
                    btStackExecutor.execute {
                        try {
                            val dumpOut = runCatching {
                                runBoundedCommand(
                                    command = listOf("/system/bin/dumpsys", "bluetooth_manager"),
                                    maxLines = 25_000,
                                    maxChars = 2_097_152,
                                )
                            }.getOrDefault("")
                            if (dumpOut.contains("Permission Denial", ignoreCase = true) ||
                                dumpOut.contains("Can't find service", ignoreCase = true)
                            ) {
                                btStackDumpDenied = true
                                synchronized(privilegedCacheLock) {
                                    cachedBtDumpsysText = ""
                                    btDumpsysGeneration++
                                    cachedLogcatCodecKey = ""
                                    cachedLogcatCodecSnapshot = null
                                    cachedAudioDropStats = BluetoothAudioDropStats()
                                }
                            } else if (dumpOut.isNotBlank()) {
                                val parsedDrops = WirelessTelemetryParsers.parseBluetoothAudioDropStats(
                                    dumpsysText = dumpOut,
                                    logcatText = "",
                                    isScoOn = isScoOn,
                                    isLeAudioActive = isLeAudioActive,
                                )
                                synchronized(privilegedCacheLock) {
                                    if (!closed.get() && hasDumpPermission() && hasBluetoothConnectPermission()) {
                                        cachedBtDumpsysText = dumpOut
                                        btDumpsysGeneration++
                                        cachedAudioDropStats = parsedDrops
                                    }
                                }
                            }
                        } finally {
                            btStackRefreshInFlight = false
                        }
                    }
                }.onFailure {
                    btStackRefreshInFlight = false
                }
            }
        } else {
            synchronized(privilegedCacheLock) {
                cachedBtDumpsysText = ""
                btDumpsysGeneration++
                cachedLogcatCodecKey = ""
                cachedLogcatCodecSnapshot = null
                cachedAudioDropStats = BluetoothAudioDropStats()
            }
        }

        // Fallback: if A2DP is active and getCodecStatus is gated by BLUETOOTH_PRIVILEGED, inspect dumpsys output
        if (hasDumpPerm && btOutput?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && codecName == "A2DP Audio Stream") {
            val (combinedSource, generation) = synchronized(privilegedCacheLock) {
                cachedBtDumpsysText to btDumpsysGeneration
            }
            val cacheKey = "$routeName|$audioModeLabel|$generation"
            val cachedCodec = synchronized(privilegedCacheLock) {
                if (cacheKey == cachedLogcatCodecKey) cachedLogcatCodecSnapshot else null
            }
            val logCodec = if (cachedCodec != null) {
                cachedCodec
            } else if (combinedSource.isNotBlank()) {
                val parsed = WirelessTelemetryParsers.parseA2dpLogcatCodec(combinedSource, routeName, audioModeLabel)
                synchronized(privilegedCacheLock) {
                    if (!closed.get() &&
                        hasDumpPermission() &&
                        hasBluetoothConnectPermission() &&
                        btDumpsysGeneration == generation
                    ) {
                        cachedLogcatCodecKey = cacheKey
                        cachedLogcatCodecSnapshot = parsed
                    }
                }
                parsed
            } else {
                null
            }
            if (logCodec != null) {
                codecName = logCodec.activeCodecName
                sampleRateStr = logCodec.sampleRateLabel
                bitsStr = logCodec.bitsPerSampleLabel
                channelStr = logCodec.channelModeLabel
                qualityStr = logCodec.bitrateOrQualityLabel
                selectableSummary = logCodec.selectableCodecsSummary
            } else {
                val aacPrio = readSystemProperty("bluetooth.a2dp.source.aac_priority.config")
                val ldacPrio = readSystemProperty("bluetooth.a2dp.source.ldac_priority.config")
                val aptxPrio = readSystemProperty("bluetooth.a2dp.source.aptx_priority.config")
                if (aacPrio == "-1" && ldacPrio == "-1" && aptxPrio == "-1") {
                    codecName = "SBC"
                    sampleRateStr = "44.1 kHz"
                    bitsStr = "16-bit"
                    channelStr = "Joint Stereo"
                    qualityStr = "243–328 kbps (Bitpool 2–37)"
                }
            }
        }

        if (selectableSummary == "Connect Bluetooth headphones to inspect") {
            val activeAudio = peripherals.firstOrNull { it.isConnected && it.categoryLabel.contains("Audio") }
            val pairedAudio = peripherals.firstOrNull { it.categoryLabel.contains("Audio") }
            if (activeAudio != null) {
                selectableSummary = "SBC, AAC, Opus, LC3 (${activeAudio.name})"
            } else if (pairedAudio != null) {
                selectableSummary = "SBC, AAC, Opus, LC3 (Standby: ${pairedAudio.name})"
            }
        }

        val connectedCount = peripherals.count { it.isConnected }
        val stateLabel = when {
            !isEnabled -> "Off"
            connectedCount > 0 -> "Connected ($connectedCount active)"
            else -> "On (Standby)"
        }

        return BluetoothTelemetrySnapshot(
            isAdapterEnabled = isEnabled,
            hasConnectPermission = true,
            connectionStateLabel = stateLabel,
            connectedCount = connectedCount,
            bondedCount = bondedSet.size,
            le2MPhySupported = le2m,
            leCodedPhySupported = leCoded,
            leAudioSupported = leAudio,
            leAudioBroadcastSupported = leBroadcast,
            maxConnectedAudioDevices = maxAudio,
            audioCodec = BluetoothAudioCodecSnapshot(
                activeRouteLabel = routeName,
                activeCodecName = codecName,
                sampleRateLabel = sampleRateStr,
                bitsPerSampleLabel = bitsStr,
                channelModeLabel = channelStr,
                bitrateOrQualityLabel = qualityStr,
                selectableCodecsSummary = selectableSummary,
                communicationModeLabel = audioModeLabel,
                isBluetoothAudioActive = btOutput != null,
            ),
            audioDrops = if (hasDumpPerm) cachedAudioDropStats else BluetoothAudioDropStats(),
            peripherals = peripherals,
        )
    }

    private fun readGpu(nowElapsedMs: Long): GpuTelemetrySnapshot {
        if (!gpuDrmVersionProbed) {
            gpuDrmVersionProbed = true
            cachedGpuDrmVersion = AccelIoctlBridge.queryDrmVersion("/dev/dri/renderD128")
                ?: AccelIoctlBridge.queryDrmVersion("/dev/dri/card0")
        }
        val attrs = HashMap<String, String>()
        var curIdleMs: Long? = null
        var mediaEngineReadable = true

        val xeFreqDir = File(drmSysfsRoot, "card0/device/tile0/gt0/freq0")
        val xeMediaFreqDir = File(drmSysfsRoot, "card0/device/tile0/gt1/freq0")
        val xeIdleFile = File(drmSysfsRoot, "card0/device/tile0/gt0/gtidle/idle_residency_ms")
        val i915GtDir = File(drmSysfsRoot, "card0/gt/gt0")
        val kgslDir = File("/sys/class/kgsl/kgsl-3d0")
        var fallbackBusyFraction: Float? = null

        val backend = cachedGpuBackend ?: run {
            val detected = when {
                xeFreqDir.isDirectory -> GpuSysfsBackend.XE
                i915GtDir.isDirectory -> GpuSysfsBackend.I915
                kgslDir.isDirectory -> GpuSysfsBackend.KGSL
                else -> GpuSysfsBackend.NONE
            }
            cachedGpuBackend = detected
            detected
        }

        when (backend) {
            GpuSysfsBackend.XE -> {
                for (name in listOf("act_freq", "cur_freq", "min_freq", "max_freq", "rp0_freq", "rpa_freq", "rpe_freq", "rpn_freq", "power_profile")) {
                    val v = readSmallFile(File(xeFreqDir, name))
                    if (v != null) attrs[name] = v
                }
                val mediaActFile = File(xeMediaFreqDir, "act_freq")
                val mediaCurFile = File(xeMediaFreqDir, "cur_freq")
                val mediaActRaw = readSmallFile(mediaActFile)
                val mediaCurRaw = readSmallFile(mediaCurFile)
                val mediaFreq = mediaActRaw?.takeIf { it != "0" } ?: mediaCurRaw
                if (mediaFreq != null) {
                    attrs["media_freq"] = mediaFreq
                } else if (mediaActFile.path in unreadablePaths || mediaCurFile.path in unreadablePaths) {
                    mediaEngineReadable = false
                }

                val thrDir = File(xeFreqDir, "throttle")
                readSmallFile(File(thrDir, "status"))?.let { attrs["throttle_status"] = it }
                val reasonNames = cachedXeThrottleReasonFiles ?: run {
                    val listed = runCatching {
                        thrDir.listFiles()
                            ?.map { it.name }
                            ?.filter { it.startsWith("reason_") && it.length > "reason_".length }
                            ?.sorted()
                    }.getOrNull()
                    if (listed != null) {
                        val resolved = listed.ifEmpty { DEFAULT_XE_THROTTLE_REASON_FILES }
                        cachedXeThrottleReasonFiles = resolved
                        resolved
                    } else if (File(thrDir, "status").path in unreadablePaths) {
                        val empty = emptyList<String>()
                        cachedXeThrottleReasonFiles = empty
                        empty
                    } else {
                        DEFAULT_XE_THROTTLE_REASON_FILES
                    }
                }
                for (r in reasonNames) {
                    readSmallFile(File(thrDir, r))?.let { attrs[r] = it }
                }
                curIdleMs = readSmallFile(xeIdleFile)?.toLongOrNull()
            }
            GpuSysfsBackend.I915 -> {
                readSmallFile(File(i915GtDir, "rps_act_freq_mhz"))?.let { attrs["act_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_cur_freq_mhz"))?.let { attrs["cur_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_min_freq_mhz"))?.let { attrs["min_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_max_freq_mhz"))?.let { attrs["max_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_RP0_freq_mhz"))?.let { attrs["rp0_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_RP1_freq_mhz"))?.let { attrs["rpe_freq"] = it }
                readSmallFile(File(i915GtDir, "rps_RPn_freq_mhz"))?.let { attrs["rpn_freq"] = it }
                curIdleMs = readSmallFile(File(i915GtDir, "rc6_residency_ms"))?.toLongOrNull()
            }
            GpuSysfsBackend.KGSL -> {
                readSmallFile(File(kgslDir, "gpuclk"))?.let {
                    attrs["act_freq"] = it
                    attrs["cur_freq"] = it
                }
                readSmallFile(File(kgslDir, "max_gpuclk"))?.let { attrs["max_freq"] = it }
                readSmallFile(File(kgslDir, "min_clock_mhz"))?.let { attrs["min_freq"] = it }
                fallbackBusyFraction = SysfsParsers.parseQualcommKgslGpuBusy(
                    readSmallFile(File(kgslDir, "gpu_busy_percentage"))
                        ?: readSmallFile(File(kgslDir, "gpubusy")),
                )
            }
            GpuSysfsBackend.NONE -> Unit
        }

        val busyCounterReadable = curIdleMs != null || fallbackBusyFraction != null
        val dtMs = nowElapsedMs - lastGpuSampleElapsedMs
        val activeResidency: Float? = if (
            lastGpuSampleElapsedMs > 0L &&
            dtMs in 50L..30_000L &&
            curIdleMs != null &&
            lastGpuIdleTimeMs >= 0L &&
            curIdleMs >= lastGpuIdleTimeMs
        ) {
            val deltaIdleMs = curIdleMs - lastGpuIdleTimeMs
            (1.0 - (deltaIdleMs.toDouble() / dtMs.toDouble())).toFloat().coerceIn(0f, 1f)
        } else if (fallbackBusyFraction != null) {
            fallbackBusyFraction
        } else if (curIdleMs != null && attrs["act_freq"]?.trim() == "0") {
            0f
        } else {
            null
        }

        if (curIdleMs != null) {
            lastGpuSampleElapsedMs = nowElapsedMs
            lastGpuIdleTimeMs = curIdleMs
        }

        val (fallbackDriver, fallbackDesc) = when (backend) {
            GpuSysfsBackend.XE -> "xe" to "Intel Xe2 Graphics"
            GpuSysfsBackend.I915 -> "i915" to "Intel Integrated Graphics"
            GpuSysfsBackend.KGSL -> "kgsl" to "Qualcomm Adreno GPU"
            GpuSysfsBackend.NONE -> "unknown" to "GPU"
        }
        val driver = cachedGpuDrmVersion?.driverName ?: fallbackDriver
        val desc = cachedGpuDrmVersion?.description ?: fallbackDesc
        val parsed = SysfsParsers.parseGpuTelemetry(
            attrs = attrs,
            driverName = driver,
            deviceName = desc,
            activeResidencyFraction = activeResidency,
            busyCounterReadable = busyCounterReadable,
            mediaEngineFreqReadable = mediaEngineReadable,
        )
        if (!parsed.actualFreqAvailable) {
            return parsed
        }
        gpuActualFreqRing.push(parsed.operatingFreqMhz.toFloat())
        return parsed.copy(avgActualFreqMhz = gpuActualFreqRing.average().roundToInt())
    }

    private fun readNpu(nowElapsedMs: Long): NpuTelemetrySnapshot {
        val accelDevNode = cachedAccelDevNode ?: run {
            val resolved = if (File("/dev/accel/accel0").exists() && !File("/dev/accel0").exists()) {
                "/dev/accel/accel0"
            } else {
                "/dev/accel0"
            }
            cachedAccelDevNode = resolved
            resolved
        }
        if (!closed.get() && !npuDrmProbed) {
            npuDrmProbed = true
            cachedNpuDrmVersion = AccelIoctlBridge.queryDrmVersion(accelDevNode)
            cachedIvpuStaticParams = if (!closed.get() && cachedNpuDrmVersion?.driverName == "intel_vpu") {
                AccelIoctlBridge.queryIvpuParams(accelDevNode, heartbeatOnly = false).also {
                    if (closed.get()) AccelIoctlBridge.closeMetricStreamer()
                }
            } else {
                null
            }
        } else if (!closed.get() && cachedIvpuStaticParams != null && cachedNpuDrmVersion?.driverName == "intel_vpu") {
            val hbUpdate = AccelIoctlBridge.queryIvpuParams(accelDevNode, heartbeatOnly = true).also {
                if (closed.get()) AccelIoctlBridge.closeMetricStreamer()
            }
            if (hbUpdate != null) {
                cachedIvpuStaticParams = cachedIvpuStaticParams!!.copy(
                    engineHeartbeat = hbUpdate.engineHeartbeat,
                    activeContexts = hbUpdate.activeContexts,
                    liveDpuClockRaw = hbUpdate.liveDpuClockRaw,
                    liveNceClockRaw = hbUpdate.liveNceClockRaw,
                    hasLiveClockIoctl = hbUpdate.hasLiveClockIoctl,
                )
            }
        }

        val attrs = HashMap<String, String>()
        val accelDevDir = File(accelSysfsRoot, "accel0/device")
        for (name in listOf("npu_busy_time_us", "npu_current_frequency_mhz", "npu_max_frequency_mhz", "npu_memory_utilization")) {
            readSmallFile(File(accelDevDir, name))?.let { attrs[name] = it }
        }
        val freqSubDir = File(accelDevDir, "freq")
        for (name in listOf("current_freq", "hw_max_freq", "hw_min_freq", "hw_efficient_freq")) {
            readSmallFile(File(freqSubDir, name))?.let { attrs[name] = it }
        }
        readSmallFile(File(accelDevDir, "uevent"))?.let { uevent ->
            for (line in uevent.lineSequence()) {
                if (line.startsWith("DRIVER=")) {
                    val drv = line.removePrefix("DRIVER=").trim()
                    if (drv.isNotEmpty()) attrs.putIfAbsent("driver", drv)
                }
            }
        }

        val primaryCounterDenied = listOf(
            "npu_busy_time_us",
            "npu_current_frequency_mhz",
            "npu_max_frequency_mhz",
        ).any { File(accelDevDir, it).path in unreadablePaths }
        val hasAnySysfsFreqOrBusy = attrs.containsKey("npu_busy_time_us") ||
            attrs.containsKey("npu_current_frequency_mhz") ||
            attrs.containsKey("current_freq")
        val sysfsCountersReadable = hasAnySysfsFreqOrBusy || !primaryCounterDenied

        val curBusyUs = attrs["npu_busy_time_us"]?.toLongOrNull()
        val dtUs = (nowElapsedMs - lastNpuSampleElapsedMs) * 1_000L
        val busyFraction: Float? = if (
            lastNpuSampleElapsedMs > 0L &&
            dtUs in 50_000L..30_000_000L &&
            curBusyUs != null &&
            lastNpuBusyTimeUs >= 0L &&
            curBusyUs >= lastNpuBusyTimeUs
        ) {
            val deltaBusyUs = curBusyUs - lastNpuBusyTimeUs
            (deltaBusyUs.toDouble() / dtUs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            null
        }

        val curHeartbeat = cachedIvpuStaticParams?.engineHeartbeat ?: 0L
        val heartbeatActive = lastNpuHeartbeat >= 0L && curHeartbeat > lastNpuHeartbeat

        lastNpuSampleElapsedMs = nowElapsedMs
        if (curBusyUs != null) {
            lastNpuBusyTimeUs = curBusyUs
        }
        lastNpuHeartbeat = curHeartbeat

        return SysfsParsers.parseNpuTelemetry(
            attrs = attrs,
            drmVersion = cachedNpuDrmVersion,
            ivpuParams = cachedIvpuStaticParams,
            busyDeltaFraction = busyFraction,
            heartbeatActive = heartbeatActive,
            sysfsCountersReadable = sysfsCountersReadable,
        )
    }

    private fun ensureUsbListenersRegistered() {
        if (closed.get()) return
        val appCtx = context.applicationContext
        synchronized(registrationLock) {
            if (closed.get() || usbListenersRegistered) return
            usbListenersRegistered = true

            runCatching {
                val filter = IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        usbTopologyDirty = true
                        usbDumpsysDirty = true
                    }
                }
                ContextCompat.registerReceiver(appCtx, rx, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                usbBroadcastReceiver = rx
            }

            runCatching {
                val im = appCtx.getSystemService(Context.INPUT_SERVICE) as? InputManager
                if (im != null) {
                    val listener = object : InputManager.InputDeviceListener {
                        override fun onInputDeviceAdded(deviceId: Int) {
                            usbTopologyDirty = true
                            usbDumpsysDirty = true
                        }

                        override fun onInputDeviceRemoved(deviceId: Int) {
                            usbTopologyDirty = true
                            usbDumpsysDirty = true
                        }

                        override fun onInputDeviceChanged(deviceId: Int) {
                            usbTopologyDirty = true
                            usbDumpsysDirty = true
                        }
                    }
                    im.registerInputDeviceListener(listener, null)
                    usbInputListener = listener
                }
            }

            runCatching {
                val audioMgr = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (audioMgr != null) {
                    val cb = object : AudioDeviceCallback() {
                        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                            usbTopologyDirty = true
                            usbDumpsysDirty = true
                        }

                        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                            usbTopologyDirty = true
                            usbDumpsysDirty = true
                        }
                    }
                    audioMgr.registerAudioDeviceCallback(cb, null)
                    usbAudioCallback = cb
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun hasGraphicsStatsPermissions(): Boolean {
        if (!hasDumpPermission()) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager ?: return false
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(),
                    context.packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(),
                    context.packageName,
                )
            }
        }.getOrDefault(android.app.AppOpsManager.MODE_IGNORED)
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun scheduleGraphicsStatsIfPermitted(
        hasDump: Boolean,
        nowElapsedMs: Long,
        effectiveHz: Float,
    ) {
        if (!hasDump) {
            synchronized(privilegedCacheLock) {
                lastGfxStatsSampleElapsedMs = 0L
                vrrAndFrameTracker.clearGraphicsStatsState()
            }
            return
        }
        if (closed.get() || graphicsStatsDumpDenied || gfxStatsRefreshInFlight) return
        val dt = nowElapsedMs - lastGfxStatsSampleElapsedMs
        if (lastGfxStatsSampleElapsedMs != 0L && dt in 0L until 1_500L) {
            return
        }
        gfxStatsRefreshInFlight = true
        lastGfxStatsSampleElapsedMs = nowElapsedMs
        val gen = gfxStatsGeneration
        runCatching {
            graphicsStatsExecutor.execute {
                try {
                    val output = runBoundedCommand(
                        command = listOf("/system/bin/dumpsys", "graphicsstats"),
                        maxLines = 45_000,
                        maxChars = 2_097_152,
                    )
                    if (output.contains("Permission Denial", ignoreCase = true) ||
                        output.contains("Can't find service", ignoreCase = true)
                    ) {
                        graphicsStatsDumpDenied = true
                        synchronized(privilegedCacheLock) {
                            vrrAndFrameTracker.clearGraphicsStatsState()
                        }
                    } else {
                        val records = GraphicsStatsParsers.parseDumpsysGraphicsStats(output)
                        if (records.isNotEmpty()) {
                            val sampleTs = maxOf(nowElapsedMs, SystemClock.elapsedRealtime())
                            synchronized(privilegedCacheLock) {
                                if (!closed.get() && hasGraphicsStatsPermissions() && gen == gfxStatsGeneration) {
                                    vrrAndFrameTracker.recordGraphicsStatsSample(
                                        nowElapsedMs = sampleTs,
                                        records = records,
                                        effectiveHz = effectiveHz,
                                    )
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Ignore process sandbox failures when querying graphicsstats
                } finally {
                    gfxStatsRefreshInFlight = false
                }
            }
        }.onFailure {
            gfxStatsRefreshInFlight = false
        }
    }

    private fun scheduleUsbDumpsysIfPermitted(hasDump: Boolean, nowElapsedMs: Long) {
        if (!hasDump) {
            synchronized(privilegedCacheLock) {
                if (cachedUsbDumpsysText.isNotEmpty()) {
                    cachedUsbDumpsysText = ""
                    usbTopologyDirty = true
                }
            }
            usbDumpsysDirty = true
            return
        }
        if (closed.get() || usbDumpDenied || usbDumpsysRefreshInFlight) return
        val dt = nowElapsedMs - lastUsbDumpsysSampleElapsedMs
        if (!usbDumpsysDirty && lastUsbDumpsysSampleElapsedMs != 0L && dt in 0L until 5_000L) {
            return
        }
        usbDumpsysRefreshInFlight = true
        usbDumpsysDirty = false
        lastUsbDumpsysSampleElapsedMs = nowElapsedMs
        runCatching {
            btStackExecutor.execute {
                try {
                    var insidePortManager = false
                    var braceDepth = 0
                    var denied = false
                    val output = runBoundedCommandLines(
                        command = listOf("/system/bin/dumpsys", "usb"),
                        maxLines = 3_500,
                        maxChars = 131_072,
                    ) { line, sb ->
                        val trimmed = line.trim()
                        if (!insidePortManager) {
                            if (line.contains("Permission Denial", ignoreCase = true) ||
                                line.contains("Can't find service", ignoreCase = true)
                            ) {
                                denied = true
                                false
                            } else if (trimmed.startsWith("port_manager={")) {
                                insidePortManager = true
                                braceDepth = line.count { it == '{' } - line.count { it == '}' }
                                val hasSpace = appendBoundedLine(sb, line, 131_072)
                                hasSpace && braceDepth > 0
                            } else {
                                true
                            }
                        } else {
                            val hasSpace = appendBoundedLine(sb, line, 131_072)
                            braceDepth += line.count { it == '{' } - line.count { it == '}' }
                            hasSpace && braceDepth > 0
                        }
                    }
                    if (denied) {
                        usbDumpDenied = true
                        synchronized(privilegedCacheLock) {
                            if (cachedUsbDumpsysText.isNotEmpty()) {
                                cachedUsbDumpsysText = ""
                                usbTopologyDirty = true
                            }
                        }
                    } else if (output.isNotBlank()) {
                        synchronized(privilegedCacheLock) {
                            if (!closed.get() && hasDumpPermission()) {
                                if (cachedUsbDumpsysText != output) {
                                    cachedUsbDumpsysText = output
                                    usbTopologyDirty = true
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Ignore process sandbox failures
                } finally {
                    usbDumpsysRefreshInFlight = false
                }
            }
        }.onFailure {
            usbDumpsysRefreshInFlight = false
        }
    }

    private fun readUsbPeripherals(nowElapsedMs: Long): UsbPeripheralTelemetrySnapshot {
        ensureUsbListenersRegistered()
        val hasDump = hasDumpPermission()
        scheduleUsbDumpsysIfPermitted(hasDump, nowElapsedMs)

        val dt = nowElapsedMs - lastUsbSampleElapsedMs
        if (!usbTopologyDirty &&
            lastUsbSampleElapsedMs != 0L &&
            dt in 0L until 2_500L &&
            cachedUsbSnapshot.hasDumpPermission == hasDump
        ) {
            return cachedUsbSnapshot
        }
        lastUsbSampleElapsedMs = nowElapsedMs
        val usbDumpsysText = synchronized(privilegedCacheLock) {
            usbTopologyDirty = false
            cachedUsbDumpsysText
        }

        val rawSysfs = UsbPeripheralParsers.readSysfsUsbDirectory(usbSysfsRoot)
        val correlated = collectCorrelatedUsbCapabilities(rawSysfs)
        val typeCPorts = if (hasDump && usbDumpsysText.isNotEmpty()) {
            UsbPeripheralParsers.parseUsbDumpsysPorts(usbDumpsysText, nowElapsedMs)
        } else {
            emptyList()
        }

        val prelim = UsbPeripheralParsers.buildUsbTopologySnapshot(
            rawDevices = rawSysfs,
            correlatedByVidPid = correlated,
            hasDumpPermission = hasDump,
            typeCPorts = typeCPorts,
        )
        val events = usbHotplugTracker.recordSample(prelim.nodes, nowElapsedMs)
        val snap = prelim.copy(hotplugEvents = events)
        cachedUsbSnapshot = snap
        return snap
    }

    private fun collectCorrelatedUsbCapabilities(
        rawSysfs: List<UsbPeripheralParsers.RawSysfsUsbDevice>,
    ): Map<Pair<Int, Int>, UsbCorrelatedInfo> {
        val map = HashMap<Pair<Int, Int>, UsbCorrelatedInfo>()

        // 1. UsbManager host devices (endpoint & configuration counts)
        runCatching {
            val usbMgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            val devMap = usbMgr?.deviceList.orEmpty()
            for (uDev in devMap.values) {
                val key = (uDev.vendorId and 0xFFFF) to (uDev.productId and 0xFFFF)
                var epTotal = 0
                for (i in 0 until uDev.interfaceCount) {
                    epTotal += runCatching { uDev.getInterface(i).endpointCount }.getOrDefault(0)
                }
                val prev = map[key] ?: UsbCorrelatedInfo()
                map[key] = prev.copy(
                    usbManagerEndpointTotal = maxOf(prev.usbManagerEndpointTotal, epTotal),
                    usbManagerConfigCount = maxOf(prev.usbManagerConfigCount, uDev.configurationCount),
                    isPresentInUsbManager = true,
                )
            }
        }

        // 2. InputManager external USB HID devices (keyboard type, pointer/gamepad/stylus sources, API 31+ battery %)
        runCatching {
            val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
            val ids = im?.inputDeviceIds ?: IntArray(0)
            for (id in ids) {
                val dev = im?.getInputDevice(id) ?: continue
                if (dev.isVirtual) continue
                val vid = dev.vendorId and 0xFFFF
                val pid = dev.productId and 0xFFFF
                if (vid == 0 && pid == 0) continue
                val isExt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { dev.isExternal }.getOrDefault(true)
                } else {
                    true
                }
                val srcLabels = ArrayList<String>(4)
                val sources = dev.sources
                if ((sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                    dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                ) {
                    srcLabels += "Alphabetic Keyboard"
                }
                if ((sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
                    srcLabels += "Mouse"
                }
                if ((sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) {
                    srcLabels += "Touchpad"
                }
                if ((sources and InputDevice.SOURCE_STYLUS) == InputDevice.SOURCE_STYLUS) {
                    srcLabels += "Stylus"
                }
                if ((sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                ) {
                    srcLabels += "Gamepad / Joystick"
                }
                if (srcLabels.isEmpty()) continue

                val battPct = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        val bs = dev.batteryState
                        if (bs.isPresent && bs.capacity in 0f..1f) (bs.capacity * 100f).toInt() else -1
                    }.getOrDefault(-1)
                } else {
                    -1
                }
                val key = vid to pid
                val prev = map[key] ?: UsbCorrelatedInfo()
                val mergedSrc = listOfNotNull(prev.inputSourcesSummary, srcLabels.joinToString(" · "))
                    .flatMap { it.split(" · ") }
                    .distinct()
                    .joinToString(" · ")
                map[key] = prev.copy(
                    inputSourcesSummary = mergedSrc,
                    inputBatteryPercent = if (battPct in 0..100) battPct else prev.inputBatteryPercent,
                    isExternalInputDevice = prev.isExternalInputDevice || isExt,
                )
            }
        }

        // 3. AudioManager USB DAC / Headset sample rates, bit depths & channels
        runCatching {
            val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val usbAudioDevices = audioMgr?.getDevices(
                AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS,
            ).orEmpty().filter { info ->
                info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    info.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    info.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            }
            if (usbAudioDevices.isNotEmpty()) {
                val audioCandidates = rawSysfs.filter { r ->
                    r.interfaces.any { it.classCode == 0x01 || it.driverName.equals("snd-usb-audio", ignoreCase = true) }
                }
                for (aInfo in usbAudioDevices) {
                    val prodName = aInfo.productName?.toString()?.trim().orEmpty()
                    val matchedRaw = audioCandidates.firstOrNull { r ->
                        prodName.isNotEmpty() && (
                            r.product.contains(prodName, ignoreCase = true) ||
                                prodName.contains(r.product.trim(), ignoreCase = true)
                            )
                    } ?: audioCandidates.singleOrNull()
                    if (matchedRaw != null) {
                        val maxHz = runCatching { aInfo.sampleRates.maxOrNull() }.getOrNull() ?: 48_000
                        val maxCh = runCatching { aInfo.channelCounts.maxOrNull() }.getOrNull() ?: 2
                        val encs = runCatching { aInfo.encodings }.getOrNull() ?: IntArray(0)
                        val bitLabel = when {
                            encs.contains(AudioFormat.ENCODING_PCM_32BIT) ||
                                encs.contains(AudioFormat.ENCODING_PCM_FLOAT) -> "32-bit"
                            encs.contains(AudioFormat.ENCODING_PCM_24BIT_PACKED) -> "24-bit"
                            else -> "16-bit"
                        }
                        val typeStr = if (aInfo.type == AudioDeviceInfo.TYPE_USB_HEADSET) "USB Headset" else "USB Audio DAC"
                        val summary = String.format(Locale.US, "%s · Up to %.1f kHz · %s · %dch", typeStr, maxHz / 1000f, bitLabel, maxCh)
                        val key = (matchedRaw.vendorId and 0xFFFF) to (matchedRaw.productId and 0xFFFF)
                        val prev = map[key] ?: UsbCorrelatedInfo()
                        map[key] = prev.copy(audioCapabilitiesSummary = summary)
                    }
                }
            }
        }

        // 4. CameraManager external UVC cameras
        runCatching {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            val extCamIds = camMgr?.cameraIdList.orEmpty().filter { id ->
                val chars = runCatching { camMgr?.getCameraCharacteristics(id) }.getOrNull()
                chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
            }
            if (extCamIds.isNotEmpty()) {
                val uvcNodes = rawSysfs.filter { r ->
                    r.removable != "fixed" && r.interfaces.any { it.classCode == 0x0e || it.driverName == "uvcvideo" }
                }
                for (uvc in uvcNodes) {
                    val key = (uvc.vendorId and 0xFFFF) to (uvc.productId and 0xFFFF)
                    val prev = map[key] ?: UsbCorrelatedInfo()
                    map[key] = prev.copy(cameraSummary = "External UVC Camera (${extCamIds.size} stream(s) registered)")
                }
            }
        }

        // 5. StorageManager removable USB volumes
        runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            val removableVols = sm?.storageVolumes.orEmpty().filter { it.isRemovable }
            if (removableVols.isNotEmpty()) {
                val storageNodes = rawSysfs.filter { r ->
                    r.interfaces.any { it.classCode == 0x08 || it.driverName in setOf("usb-storage", "uas") }
                }
                val volDesc = removableVols.joinToString(", ") { v ->
                    val desc = SysfsParsers.sanitizeSensorName(v.getDescription(context), "USB Drive")
                    "$desc (${v.state})"
                }
                for (st in storageNodes) {
                    val key = (st.vendorId and 0xFFFF) to (st.productId and 0xFFFF)
                    val prev = map[key] ?: UsbCorrelatedInfo()
                    map[key] = prev.copy(storageVolumeSummary = volDesc)
                }
            }
        }

        return map
    }

    private fun onA2dpConnectionOrProxyChanged() {
        a2dpCodecStatusDenied = false
        a2dpCodecDirty = true
        cachedA2dpCodecInfo = null
        lastProbedA2dpDevice = null
        synchronized(privilegedCacheLock) {
            cachedLogcatCodecKey = ""
            cachedLogcatCodecSnapshot = null
        }
    }

    private fun ensureA2dpBroadcastReceiverRegistered() {
        if (closed.get()) return
        val appCtx = context.applicationContext
        synchronized(registrationLock) {
            if (closed.get() || a2dpReceiverRegistered) return
            a2dpReceiverRegistered = true
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(ACTION_A2DP_CODEC_CONFIG_CHANGED)
                }
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        when (intent?.action) {
                            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> onA2dpConnectionOrProxyChanged()
                            ACTION_A2DP_CODEC_CONFIG_CHANGED -> a2dpCodecDirty = true
                        }
                    }
                }
                // Both BluetoothA2dp actions are <protected-broadcast> sent by com.android.bluetooth (UID 1002),
                // so RECEIVER_EXPORTED is required on Android 14+ while preventing third-party spoofing.
                ContextCompat.registerReceiver(appCtx, rx, filter, ContextCompat.RECEIVER_EXPORTED)
                a2dpBroadcastReceiver = rx
            }
        }
    }

    private fun probeA2dpCodecStatusOnce(proxy: BluetoothA2dp, activeDevice: BluetoothDevice): CachedA2dpCodecInfo? {
        val cacheKey = "BluetoothA2dp.getCodecStatus:${proxy.javaClass.name}"
        val getCodecStatusMethod = resolveMethodOnce(
            cacheKey,
            proxy.javaClass,
            "getCodecStatus",
            BluetoothDevice::class.java,
        ) ?: return null
        val statusObj = try {
            getCodecStatusMethod.invoke(proxy, activeDevice)
        } catch (t: Throwable) {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            if (root is SecurityException) {
                a2dpCodecStatusDenied = true
            } else if (isPermanentReflectionDenial(t)) {
                markMethodUnavailable(cacheKey)
            }
            return null
        } ?: return null

        return runCatching {
            var cType = -1
            var sRate = 0
            var bSample = 0
            var chMode = 0
            var spec1 = 0L
            val cfgObj = resolveMethodOnce("BluetoothCodecStatus.getCodecConfig", statusObj.javaClass, "getCodecConfig")
                ?.invoke(statusObj)
            if (cfgObj != null) {
                cType = (resolveMethodOnce("BluetoothCodecConfig.getCodecType", cfgObj.javaClass, "getCodecType")
                    ?.invoke(cfgObj) as? Number)?.toInt() ?: -1
                sRate = (resolveMethodOnce("BluetoothCodecConfig.getSampleRate", cfgObj.javaClass, "getSampleRate")
                    ?.invoke(cfgObj) as? Number)?.toInt() ?: 0
                bSample = (resolveMethodOnce("BluetoothCodecConfig.getBitsPerSample", cfgObj.javaClass, "getBitsPerSample")
                    ?.invoke(cfgObj) as? Number)?.toInt() ?: 0
                chMode = (resolveMethodOnce("BluetoothCodecConfig.getChannelMode", cfgObj.javaClass, "getChannelMode")
                    ?.invoke(cfgObj) as? Number)?.toInt() ?: 0
                spec1 = (resolveMethodOnce("BluetoothCodecConfig.getCodecSpecific1", cfgObj.javaClass, "getCodecSpecific1")
                    ?.invoke(cfgObj) as? Number)?.toLong() ?: 0L
            }
            val selectableList = resolveMethodOnce(
                "BluetoothCodecStatus.getCodecsSelectableCapabilities",
                statusObj.javaClass,
                "getCodecsSelectableCapabilities",
            )?.invoke(statusObj) as? List<*>
            val selectableSummary = selectableList
                ?.mapNotNull { cap ->
                    if (cap == null) return@mapNotNull null
                    val t = (resolveMethodOnce("BluetoothCodecConfig.getCodecType", cap.javaClass, "getCodecType")
                        ?.invoke(cap) as? Number)?.toInt()
                    if (t != null && t >= 0) WirelessTelemetryParsers.formatBluetoothCodecType(t) else null
                }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString(", ")

            CachedA2dpCodecInfo(
                codecType = cType,
                sampleRate = sRate,
                bitsPerSample = bSample,
                channelMode = chMode,
                codecSpecific1 = spec1,
                selectableSummary = selectableSummary,
            )
        }.getOrNull()
    }

    private fun invokeDisplayModeVsyncRate(activeMode: android.view.Display.Mode): Float? {
        val cacheKey = "Display.Mode.getVsyncRate"
        val method = resolveMethodOnce(cacheKey, activeMode.javaClass, "getVsyncRate") ?: return null
        return try {
            (method.invoke(activeMode) as? Float)?.takeIf { it.isFinite() && it > 0f }
        } catch (t: Throwable) {
            if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
            null
        }
    }

    private fun invokeDisplayHasArrSupport(display: android.view.Display): Boolean? {
        val cacheKey = "Display.hasArrSupport"
        val method = resolveMethodOnce(cacheKey, display.javaClass, "hasArrSupport") ?: return null
        return try {
            method.invoke(display) as? Boolean
        } catch (t: Throwable) {
            if (isPermanentReflectionDenial(t)) markMethodUnavailable(cacheKey)
            null
        }
    }

    private fun readSystemProperty(key: String): String? {
        val method = resolveSystemPropertiesGetMethod() ?: return null
        return try {
            (method.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSmallFile(file: File, maxBytes: Int = 256): String? {
        val pathKey = file.path
        if (pathKey in unreadablePaths) return null
        fileOpenObserverForTesting?.invoke(pathKey)
        return try {
            Files.newInputStream(file.toPath()).use { input -> readBoundedUtf8(input, maxBytes) }
        } catch (t: Throwable) {
            if (isPermissionFailure(t)) {
                unreadablePaths += pathKey
            }
            null
        }
    }

    private inline fun <T> runCatching(block: () -> T): SafeAttempt<T> = try {
        SafeAttempt(block(), null)
    } catch (t: Throwable) {
        SafeAttempt(null, t)
    }

    companion object {
        internal const val WIFI_DUMPSYS_MAX_CHARS = 65_536

        private const val ACTION_A2DP_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"

        internal fun appendBoundedLine(sb: StringBuilder, line: String, maxChars: Int): Boolean {
            val remaining = maxChars - sb.length
            if (remaining <= 0) return false
            if (line.length + 1 <= remaining) {
                sb.append(line).append('\n')
                return sb.length < maxChars
            }
            sb.append(line, 0, remaining)
            return false
        }

        internal fun hasUsefulWifiDumpsysMetadata(meta: WifiDumpsysRegMetadata): Boolean =
            meta.countryAndSource != null ||
                meta.driver6GhzChannelListSeen ||
                meta.wifiResConfig6GhzSta != null ||
                meta.wifiResConfig6GhzSoftAp != null ||
                meta.mentionsIwlwifi

        private val DEFAULT_XE_THROTTLE_REASON_FILES = listOf(
            "reason_pl1",
            "reason_pl2",
            "reason_pl4",
            "reason_prochot",
            "reason_ratl",
            "reason_thermal",
            "reason_vr_edc",
            "reason_vr_tdc",
            "reason_vr_thermalert",
        )

        private class OptionalMethod(val method: Method?)

        private val reflectedMethods = ConcurrentHashMap<String, OptionalMethod>()

        @android.annotation.SuppressLint("PrivateApi")
        private fun resolveSystemPropertiesGetMethod(): Method? {
            return reflectedMethods.getOrPut("SystemProperties.get") {
                val m = try {
                    Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                } catch (_: Throwable) {
                    null
                }
                OptionalMethod(m)
            }.method
        }

        private fun resolveMethodOnce(
            cacheKey: String,
            targetClass: Class<*>,
            methodName: String,
            vararg paramTypes: Class<*>,
        ): Method? {
            return reflectedMethods.getOrPut(cacheKey) {
                val m = try {
                    targetClass.getMethod(methodName, *paramTypes)
                } catch (_: Throwable) {
                    null
                }
                OptionalMethod(m)
            }.method
        }

        private fun markMethodUnavailable(cacheKey: String) {
            reflectedMethods[cacheKey] = OptionalMethod(null)
        }

        private fun isPermanentReflectionDenial(t: Throwable): Boolean {
            val root = (t as? InvocationTargetException)?.targetException ?: t
            return root is IllegalAccessException ||
                root is NoSuchMethodException ||
                root is LinkageError ||
                (root is SecurityException && root.message?.contains("hidden", ignoreCase = true) == true)
        }

        internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String? {
            if (maxBytes <= 0) return null
            val buf = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, total, maxBytes - total)
                if (n <= 0) break
                total += n
            }
            return if (total <= 0) null else String(buf, 0, total, Charsets.UTF_8).trim()
        }

        internal fun readBoundedLine(
            reader: BufferedReader,
            maxLineChars: Int,
            shouldStop: () -> Boolean = { false },
        ): String? {
            if (maxLineChars <= 0) return null
            val sb = StringBuilder(minOf(maxLineChars, 256))
            var sawAnyChar = false
            while (!shouldStop()) {
                val ch = reader.read()
                if (ch == -1) {
                    return if (sawAnyChar) sb.toString() else null
                }
                sawAnyChar = true
                if (ch == '\n'.code) {
                    return sb.toString()
                }
                if (ch == '\r'.code) {
                    reader.mark(1)
                    val next = reader.read()
                    if (next != -1 && next != '\n'.code) {
                        reader.reset()
                    }
                    return sb.toString()
                }
                if (sb.length < maxLineChars) {
                    sb.append(ch.toChar())
                }
            }
            return null
        }

        internal fun isPermissionFailure(t: Throwable): Boolean {
            if (t is NoSuchFileException) return false
            if (t is AccessDeniedException || t is SecurityException) return true
            var cur: Throwable? = t
            while (cur != null) {
                if (cur is AccessDeniedException || cur is SecurityException) return true
                val msg = cur.message.orEmpty()
                if (msg.contains("Permission denied", ignoreCase = true) ||
                    msg.contains("Operation not permitted", ignoreCase = true) ||
                    msg.contains("EACCES", ignoreCase = true) ||
                    msg.contains("EPERM", ignoreCase = true)
                ) {
                    return true
                }
                cur = cur.cause
            }
            return t is IOException && t.message?.contains("denied", ignoreCase = true) == true
        }
    }
}

internal class SafeAttempt<out T>(private val value: Any?, private val error: Throwable?) {
    @Suppress("UNCHECKED_CAST")
    fun getOrNull(): T? = if (error == null) value as T? else null

    inline fun onFailure(action: (Throwable) -> Unit): SafeAttempt<T> {
        if (error != null) action(error)
        return this
    }
}

@Suppress("UNCHECKED_CAST")
internal fun <R, T : R> SafeAttempt<T>.getOrDefault(defaultValue: R): R =
    this.getOrNull() ?: defaultValue
