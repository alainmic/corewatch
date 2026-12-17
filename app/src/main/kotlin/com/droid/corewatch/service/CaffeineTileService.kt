// Copyright 2026 The Corewatch Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.corewatch.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.droid.corewatch.data.CaffeineDuration
import com.droid.corewatch.data.CaffeineEvaluation

/**
 * System Quick Settings Tile (`Corewatch Caffeine`) allowing one-click keep-awake toggling
 * from the Googlebook system tray without switching windows.
 */
open class CaffeineTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        CaffeineController.init(this)
        val eval = CaffeineController.evaluateCurrent(this)
        CaffeineController.syncWakeLock(this, eval.isActive)
        updateTileState(eval)
    }

    override fun onClick() {
        super.onClick()
        val toggle = Runnable {
            val updated = CaffeineController.toggleQuick(this)
            val eval = CaffeineController.evaluateCurrent(this, updated)
            CaffeineController.syncWakeLock(this, eval.isActive)
            updateTileState(eval)
        }
        if (isLocked) {
            runAfterUnlock(toggle)
        } else {
            toggle.run()
        }
    }

    internal open fun runAfterUnlock(action: Runnable) {
        unlockAndRun(action)
    }

    private fun updateTileState(
        eval: CaffeineEvaluation = CaffeineController.evaluateCurrent(this),
    ) {
        val tile = qsTile ?: return
        val cfg = CaffeineController.config.value
        tile.state = if (eval.isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Corewatch Caffeine"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                eval.cutoffTriggered -> eval.activeReason
                eval.isActive && cfg.duration != CaffeineDuration.Off -> cfg.duration.label
                eval.isActive -> "Auto"
                cfg.autoOnAcCharging || cfg.autoOnExternalDisplay -> "Auto (Idle)"
                else -> "Off"
            }
        }
        tile.updateTile()
    }
}
