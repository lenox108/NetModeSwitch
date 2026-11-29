package com.netmode.switcher

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * After a reboot the modem brings every SIM up in its own default network mode (OxygenOS puts
 * 5G back), the hotspot is off and a VPN may stay down. The modem resets the mode once the SIM
 * has loaded — often after the boot catch-up has already
 * run, or written its mode only to have it replaced. No event says so: the rules in force had
 * their start long ago, and SimWatch takes its first look as the baseline. So here the app
 * waits for access and the SIMs, then gives each slot the mode of the rule in force, looking
 * again a few times while the modem settles; the hotspot and the VPN of the rules in force
 * likewise (see [AppFreezer.reassertAfterBoot]).
 */
object BootNet {

    private const val TAG = "netmode"
    private const val WAIT_STEP_MS = 5_000L
    private const val WAIT_MAX_MS = 5 * 60_000L

    /** Counted from the moment the SIMs are there; the modem may reset the mode more than once. */
    private val LOOKS_MS = longArrayOf(0L, 15_000L, 45_000L, 120_000L)

    @Volatile private var job: Job? = null

    private fun netRules(): Boolean =
        Prefs.dualSimEnabled || Prefs.appRules.any { it.enabled && it.hasActions && it.netMode != null }

    private fun linkRules(): Boolean =
        Prefs.appRules.any { it.enabled && it.hasActions && (it.hotspot != null || it.vpn != null) }

    fun start() {
        if (!netRules() && !linkRules()) return
        synchronized(this) {
            if (job?.isActive == true) return
            job = App.scope.launch { runCatching { run() }.onFailure { Log.w(TAG, "boot check failed", it) } }
        }
    }

    private suspend fun run() {
        val began = SystemClock.elapsedRealtime()
        fun late() = SystemClock.elapsedRealtime() - began > WAIT_MAX_MS
        while (!Privileged.available()) {
            // AccessWait starts this again once access is there.
            if (late()) { Log.w(TAG, "boot check: no root/Shizuku yet"); return }
            delay(WAIT_STEP_MS)
        }
        val net = netRules()
        // The hotspot and the VPN need no SIM: past the wait they are looked at all the same.
        while (net && Sims.refresh().isEmpty() && !late()) delay(WAIT_STEP_MS)
        var at = 0L
        for ((i, look) in LOOKS_MS.withIndex()) {
            delay(look - at)
            at = look
            if (net) look(dualSim = i == 0 || i == LOOKS_MS.lastIndex)
            // From the second look: the Wi-Fi stack and the network are up by then.
            if (i > 0) runCatching { AppFreezer.reassertAfterBoot() }.onFailure { Log.w(TAG, "boot hotspot/VPN check failed", it) }
        }
    }

    private suspend fun look(dualSim: Boolean) {
        var ruleSet = false
        for (sim in Sims.refresh()) {
            val mode = runCatching { AppFreezer.onSimAdded(sim.slot, recheck = true, boot = true) }.getOrNull()
            if (mode != null) ruleSet = true
        }
        if (dualSim && !ruleSet && Prefs.dualSimEnabled) runCatching { DualSim.sync("после перезагрузки") }
    }
}
