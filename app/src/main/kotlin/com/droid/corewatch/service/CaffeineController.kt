// Copyright 2026 The Corewatch Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.corewatch.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import androidx.core.content.edit
import com.droid.corewatch.data.CaffeineConfig
import com.droid.corewatch.data.CaffeineDuration
import com.droid.corewatch.data.CaffeineEvaluation
import com.droid.corewatch.data.CaffeinePolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide controller for the "Caffeine" Keep-Awake utility, shared between
 * [com.droid.corewatch.MainActivity] and [CaffeineTileService].
 */
object CaffeineController {
    private const val PREFS_NAME = "corewatch_caffeine_prefs"
    private const val KEY_AUTO_AC = "auto_ac"
    private const val KEY_AUTO_EXT_DISPLAY = "auto_ext_display"
    private const val KEY_LOW_BATT_CUTOFF = "low_batt_cutoff"
    private const val MAX_WAKELOCK_HOLD_MS = 4L * 60L * 60_000L // 4-hour bounded lease renewed on tick

    private val _config = MutableStateFlow(CaffeineConfig())
    val config: StateFlow<CaffeineConfig> = _config.asStateFlow()

    private var wakeLock: PowerManager.WakeLock? = null
    private var initializedAppHashCode: Int = 0

    @Synchronized
    fun init(context: Context) {
        val appCtx = context.applicationContext
        val hash = System.identityHashCode(appCtx)
        if (initializedAppHashCode == hash && hash != 0) return
        initializedAppHashCode = hash
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _config.value = CaffeineConfig(
            duration = CaffeineDuration.Off,
            activatedAtElapsedMs = 0L,
            autoOnAcCharging = prefs.getBoolean(KEY_AUTO_AC, false),
            autoOnExternalDisplay = prefs.getBoolean(KEY_AUTO_EXT_DISPLAY, false),
            lowBatteryCutoffPercent = prefs.getInt(KEY_LOW_BATT_CUTOFF, CaffeineConfig.DEFAULT_LOW_BATTERY_CUTOFF),
        )
    }

    fun setDuration(context: Context, duration: CaffeineDuration, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        init(context)
        _config.value = _config.value.copy(
            duration = duration,
            activatedAtElapsedMs = if (duration == CaffeineDuration.Off) 0L else nowElapsedMs,
        )
    }

    fun toggleQuick(context: Context, nowElapsedMs: Long = SystemClock.elapsedRealtime()): CaffeineConfig {
        init(context)
        val next = CaffeinePolicy.toggleQuick(_config.value, nowElapsedMs)
        _config.value = next
        return next
    }

    fun setAutoRules(
        context: Context,
        autoOnAcCharging: Boolean = _config.value.autoOnAcCharging,
        autoOnExternalDisplay: Boolean = _config.value.autoOnExternalDisplay,
    ) {
        init(context)
        val next = _config.value.copy(
            autoOnAcCharging = autoOnAcCharging,
            autoOnExternalDisplay = autoOnExternalDisplay,
        )
        _config.value = next
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_AUTO_AC, autoOnAcCharging)
            putBoolean(KEY_AUTO_EXT_DISPLAY, autoOnExternalDisplay)
        }
    }

    /** Evaluates [CaffeinePolicy] against current battery, charging, and external display state. */
    fun evaluateCurrent(
        context: Context,
        config: CaffeineConfig = _config.value,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): CaffeineEvaluation {
        val appCtx = context.applicationContext
        val sticky: Intent? = runCatching {
            appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val bm = appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val batteryPercent = if (level >= 0) {
            ((level * 100f) / scale).toInt()
        } else {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 1..100 } ?: 85
        }
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 1
        val isPluggedIn = plugged != 0
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || isPluggedIn
        val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val externalDisplayCount = runCatching {
            dm?.displays?.count { it.displayId != Display.DEFAULT_DISPLAY } ?: 0
        }.getOrDefault(0)
        return CaffeinePolicy.evaluate(
            config = config,
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            externalDisplayCount = externalDisplayCount,
            nowElapsedMs = nowElapsedMs,
        )
    }

    internal fun isWakeLockHeldForTesting(): Boolean = synchronized(this) { wakeLock?.isHeld == true }

    /** Synchronizes the system partial wake lock with the evaluated [shouldKeepAwake] state. */
    @Synchronized
    fun syncWakeLock(context: Context, shouldKeepAwake: Boolean) {
        try {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (shouldKeepAwake) {
                val lock = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Corewatch:CaffeineKeepAwake",
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                if (!lock.isHeld) {
                    lock.acquire(MAX_WAKELOCK_HOLD_MS)
                }
            } else {
                wakeLock?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Exception) {
        }
    }
}
