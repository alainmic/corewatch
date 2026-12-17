// Copyright 2026 The Corewatch Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.corewatch.data

import java.util.Locale

data class DrmVersionInfo(
    val driverName: String,
    val description: String,
    val version: String,
)

data class DrmConnectorVrrInfo(
    val connectorName: String,
    val vrrCapable: Boolean,
    val vrrKernelEnabled: Boolean,
    val maxBpc: Int,
    val physicalSizeMm: String,
)

data class IvpuParamInfo(
    val deviceId: Int,
    val revision: Int,
    val maxClockHz: Long,
    val maxContexts: Int,
    val fwApiVersionRaw: Long,
    val engineHeartbeat: Long,
    val tileConfig: Long,
    val activeContexts: Int = 0,
    val liveDpuClockRaw: Long = -1L,
    val liveNceClockRaw: Long = -1L,
    val hasLiveClockIoctl: Boolean = false,
) {
    val maxClockMhz: Int get() = (maxClockHz / 1_000_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    val liveDpuClockMhz: Int?
        get() = if (hasLiveClockIoctl && liveDpuClockRaw >= 0L) {
            normalizeRawClockToMhz(liveDpuClockRaw)
        } else {
            null
        }

    val liveNceClockMhz: Int?
        get() = if (hasLiveClockIoctl && liveNceClockRaw >= 0L) {
            normalizeRawClockToMhz(liveNceClockRaw)
        } else {
            null
        }

    val deviceIdHex: String
        get() = String.format(Locale.US, "0x%04X", deviceId and 0xFFFF)

    val firmwareVersionLabel: String
        get() {
            if (fwApiVersionRaw <= 0L) return "N/A"
            val major = (fwApiVersionRaw ushr 16) and 0xFFFFL
            val minor = fwApiVersionRaw and 0xFFFFL
            return "v$major.$minor"
        }

    companion object {
        internal fun normalizeRawClockToMhz(raw: Long): Int {
            if (raw <= 0L) return 0
            if (raw >= 10_000_000_000L) return 10_000
            return when {
                raw >= 100_000_000L -> ((raw + 500_000L) / 1_000_000L).coerceIn(0L, 10_000L).toInt()
                raw >= 100_000L -> ((raw + 500L) / 1_000L).coerceIn(0L, 10_000L).toInt()
                else -> raw.coerceIn(0L, 10_000L).toInt()
            }
        }
    }
}

/**
 * Unprivileged DRM/Accel ioctl bridge (`DRM_IOCTL_VERSION` on `/dev/dri/renderD*`, `/dev/dri/card*`,
 * and `/dev/accel*`, plus `DRM_IOCTL_IVPU_GET_PARAM` and `DRM_IOCTL_IVPU_METRIC_STREAMER_*` on
 * verified `intel_vpu` `/dev/accel*` nodes for Intel Lunar Lake / Meteor Lake NPUs).
 */
object AccelIoctlBridge {
    internal var testDrmVersionProvider: ((String) -> String?)? = null
    internal var testIvpuParamsProvider: ((String, Boolean) -> LongArray?)? = null
    internal var testDrmConnectorsProvider: ((String) -> String?)? = null

    private val nativeLoaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("corewatch_accel")
            true
        }.getOrDefault(false)
    }

    private val accelPathRegex = Regex("""^/dev/accel(?:/accel)?\d+$""")
    private val driPathRegex = Regex("""^/dev/dri/(?:card|renderD)\d+$""")

    internal fun isAllowedAccelPath(path: String): Boolean =
        path.length < 128 && accelPathRegex.matches(path)

    internal fun isAllowedDriPath(path: String): Boolean =
        path.length < 128 && driPathRegex.matches(path)

    internal fun isAllowedDrmOrAccelPath(path: String): Boolean =
        isAllowedDriPath(path) || isAllowedAccelPath(path)

    @JvmStatic
    private external fun nativeQueryDrmVersion(path: String): String?

    @JvmStatic
    private external fun nativeQueryIvpuParams(path: String, heartbeatOnly: Boolean): LongArray?

    @JvmStatic
    private external fun nativeQueryDrmConnectors(path: String): String?

    @JvmStatic
    private external fun nativeCloseMetricStreamer()

    fun closeMetricStreamer() {
        if (nativeLoaded) {
            runCatching { nativeCloseMetricStreamer() }
        }
    }

    fun queryDrmConnectors(path: String = "/dev/dri/card0"): List<DrmConnectorVrrInfo> {
        val raw = try {
            val override = testDrmConnectorsProvider
            if (override != null) {
                override(path)
            } else if (nativeLoaded && isAllowedDriPath(path)) {
                nativeQueryDrmConnectors(path)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } ?: return emptyList()

        return parseDrmConnectorString(raw)
    }

    fun parseDrmConnectorString(raw: String): List<DrmConnectorVrrInfo> {
        if (raw.isBlank()) return emptyList()
        return raw.split(';').mapNotNull { entry ->
            val parts = entry.trim().split('|')
            if (parts.size < 5) return@mapNotNull null
            val name = SysfsParsers.sanitizeSensorName(parts[0], "")
            if (name.isEmpty()) return@mapNotNull null
            val vrrCapable = parts[1].trim() == "1"
            val vrrEnabled = parts[2].trim() == "1"
            val maxBpc = parts[3].trim().toIntOrNull()?.coerceIn(6, 16) ?: 8
            val sizeMm = SysfsParsers.sanitizeSensorName(parts[4], "")
            DrmConnectorVrrInfo(
                connectorName = name,
                vrrCapable = vrrCapable,
                vrrKernelEnabled = vrrEnabled,
                maxBpc = maxBpc,
                physicalSizeMm = sizeMm,
            )
        }
    }

    fun queryDrmVersion(path: String): DrmVersionInfo? {
        val raw = try {
            val override = testDrmVersionProvider
            if (override != null) {
                override(path)
            } else if (nativeLoaded && isAllowedDrmOrAccelPath(path)) {
                nativeQueryDrmVersion(path)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        return parseDrmVersionString(raw)
    }

    fun parseDrmVersionString(raw: String): DrmVersionInfo? {
        val parts = raw.split('|')
        if (parts.size < 3) return null
        val name = SysfsParsers.sanitizeSensorName(parts[0], "")
        if (name.isEmpty()) return null
        val desc = SysfsParsers.sanitizeSensorName(parts[1], name)
        val ver = SysfsParsers.sanitizeSensorName(parts[2], "1.0.0")
        return DrmVersionInfo(driverName = name, description = desc, version = ver)
    }

    fun queryIvpuParams(path: String, heartbeatOnly: Boolean = false): IvpuParamInfo? {
        val raw = try {
            val override = testIvpuParamsProvider
            if (override != null) {
                override(path, heartbeatOnly)
            } else if (nativeLoaded && isAllowedAccelPath(path)) {
                nativeQueryIvpuParams(path, heartbeatOnly)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        return parseIvpuParamsArray(raw)
    }

    fun parseIvpuParamsArray(raw: LongArray): IvpuParamInfo? {
        if (raw.size < 7) return null
        return IvpuParamInfo(
            deviceId = raw[0].toInt(),
            revision = raw[1].toInt(),
            maxClockHz = raw[2].coerceAtLeast(0L),
            maxContexts = raw[3].coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            fwApiVersionRaw = raw[4].coerceAtLeast(0L),
            engineHeartbeat = raw[5].coerceAtLeast(0L),
            tileConfig = raw[6].coerceAtLeast(0L),
            activeContexts = raw.getOrNull(7)?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0,
            liveDpuClockRaw = raw.getOrNull(8) ?: -1L,
            liveNceClockRaw = raw.getOrNull(9) ?: -1L,
            hasLiveClockIoctl = (raw.getOrNull(10) ?: 0L) != 0L,
        )
    }
}
