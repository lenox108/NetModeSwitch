package com.netmode.switcher

import android.content.ComponentName
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One-tap hotspot with its traffic through the proxy or the VPN — the two buttons on the
 * hotspot screen and the two shade tiles.
 */
object HotspotControl {

    /** Last known state, so a tile can paint at once without waiting for a shell call. */
    @Volatile var lastOn: Boolean = false
        private set

    suspend fun isOn(): Boolean =
        (TetherRoute.apInterface() != null).also { lastOn = it }

    /** Whether the hotspot is up in [mode] right now, as last seen. */
    fun activeIn(mode: TetherMode): Boolean = lastOn && Prefs.tetherMode == mode

    /**
     * Hotspot off → on in [mode]. On in [mode] → off, and back to direct so that switching the
     * hotspot on the usual way later does not quietly tunnel it. On in another mode → switch
     * the mode without restarting the hotspot. Returns a line for the log.
     */
    /** One toggle at a time: a second tap while the first is starting would undo it. */
    private val busy = kotlinx.coroutines.sync.Mutex()

    internal suspend fun saveSettings(next: ApSettings, old: ApSettings): String? {
        if (!busy.tryLock()) return "Подожди завершения предыдущей команды точки доступа"
        try { return HotspotConfig.write(next, old) } finally { busy.unlock() }
    }

    suspend fun toggle(mode: TetherMode): String {
        if (!busy.tryLock()) return "точка доступа: подожди, предыдущая команда ещё выполняется"
        try {
            return toggleLocked(mode)
        } finally {
            busy.unlock()
        }
    }

    /** Explicit launch: pressing an already active preset must never turn sharing off. */
    internal suspend fun startPreset(preset: HotspotPreset, before: (ApSettings, Boolean) -> Unit = { _, _ -> }): String {
        if (!busy.tryLock()) return "Точка доступа: подожди, предыдущая команда ещё выполняется"
        try {
            if (Privileged.choose() != Backend.ROOT) return "Для быстрого запуска нужен root"
            if (Compat.SDK < 30) return "На Android 10 диапазон выбирается в системных настройках"
            val capability = HotspotConfig.capability()
            if (HotspotBands.known(capability)) Prefs.hotspotAvailableBands = HotspotBands.resolve(capability, Compat.SDK, Prefs.hotspotAvailableBands)
            if (preset.band !in Prefs.hotspotAvailableBands) return "${preset.bandLabel}: диапазон недоступен на этом телефоне"
            val result = presetDevice().run(preset, before)
            Prefs.log("Быстрый запуск: $result")
            return result
        } finally {
            HotspotTiles.refresh()
            busy.unlock()
        }
    }

    /** The hotspot screen's power button: this band, channel and route, restarting only if needed. */
    internal suspend fun startRadio(band: String, channel: Int, mode: TetherMode): String {
        if (!busy.tryLock()) return "Точка доступа: подожди, предыдущая команда ещё выполняется"
        try {
            if (Privileged.choose() != Backend.ROOT) return "Для запуска нужен root"
            val result = presetDevice().launch(band, channel, mode)
            Prefs.log("Точка доступа: $result")
            return result
        } finally {
            HotspotTiles.refresh()
            busy.unlock()
        }
    }

    /**
     * Writes a band and channel picked on the hotspot screen into Android's config while the
     * hotspot is off, so the system shade and plain "on" use them too. Returns the saved config,
     * or null when nothing was written (hotspot running, no root, invalid, busy).
     */
    internal suspend fun saveRadio(band: String, channel: Int): ApSettings? {
        if (band == "keep" || Compat.SDK < 30 || !busy.tryLock()) return null
        try {
            if (Privileged.choose() != Backend.ROOT) return null.also { Prefs.log("Точка доступа: выбор частоты не записан — нет root") }
            if (isOn()) return null
            val old = HotspotConfig.read() ?: return null.also { Prefs.log("Точка доступа: выбор частоты не записан — не прочитаны настройки") }
            val single = band in listOf("2", "5", "6")
            val wantChannel = if (single) channel else 0
            if (ApRadio.key(old.radio) == band && (!single || old.channel == wantChannel)) return old
            val next = old.copy(band = band, channel = wantChannel, radio = ApRadio.value(band, wantChannel, old.radio))
            val error = HotspotConfig.validate(next, old) ?: HotspotConfig.write(next, old)
            if (error != null) return null.also { Prefs.log("Точка доступа: ${ApRadio.label(band)} · кан. $wantChannel не записан — $error") }
            Prefs.log("Точка доступа: выбран диапазон ${ApRadio.label(band)}" + if (wantChannel != 0) " · кан. $wantChannel" else "")
            return HotspotConfig.read()
        } finally {
            HotspotTiles.refresh()
            busy.unlock()
        }
    }

    private fun presetDevice() = HotspotPresetStart(object : HotspotPresetStart.Device {
        override suspend fun read() = HotspotConfig.read()
        override suspend fun validate(next: ApSettings, old: ApSettings): String? {
            return HotspotConfig.validate(next, old)
        }
        override suspend fun write(next: ApSettings, old: ApSettings) = HotspotConfig.write(next, old)
        override suspend fun isOn() = HotspotControl.isOn()
        override suspend fun activeBands(): Set<String> {
            val infos = HotspotMonitor.readRadio().optJSONArray("infos") ?: return emptySet()
            return (0 until infos.length()).mapNotNull { i ->
                when (infos.getJSONObject(i).optInt("frequency")) {
                    in 2412..2484 -> "2"
                    in 5160..5885 -> "5"
                    in 5935..7115 -> "6"
                    else -> null
                }
            }.toSet()
        }
        override suspend fun stop(): Boolean {
            // Keep the old protected route while the AP stops; never switch to DIRECT here.
            Privileged.exec("${cli()} stop")
            for (i in 0 until 10) { if (!isOn()) return true; delay(300) }
            return !isOn()
        }
        override suspend fun ensureOn(mode: TetherMode): String {
            if (isOn() && Prefs.tetherMode == mode) return "Уже включено · ${TetherRoute.apply()}"
            return toggleLocked(mode)
        }
    })

    internal suspend fun restoreRadio(radio: String, enabled: Boolean, mode: TetherMode): String? {
        if (!busy.tryLock()) return "Точка доступа занята"
        try { return presetDevice().restore(radio, enabled, mode) }
        finally { HotspotTiles.refresh(); busy.unlock() }
    }

    /**
     * [keepRoute]: the hotspot screen shows the chosen route next to its power button, so it
     * stays chosen there. Tiles and widgets keep the old behaviour and fall back to direct.
     */
    suspend fun stop(keepRoute: Boolean = false): String {
        if (!busy.tryLock()) return "Точка доступа: подожди, предыдущая команда ещё выполняется"
        try {
            return if (isOn()) toggleLocked(Prefs.tetherMode, keepRoute) else "Точка доступа уже выключена"
        } finally { busy.unlock() }
    }

    /** Explicit "on": never turns an already running hotspot off; switches its route instead. */
    suspend fun start(mode: TetherMode): String {
        if (!busy.tryLock()) return "Точка доступа: подожди, предыдущая команда ещё выполняется"
        try {
            if (isOn() && Prefs.tetherMode == mode) return "Точка доступа уже включена · ${TetherRoute.apply()}"
            return toggleLocked(mode)
        } finally { busy.unlock() }
    }

    private suspend fun toggleLocked(mode: TetherMode, keepRoute: Boolean = false): String {
        if (Privileged.choose() != Backend.ROOT) return "раздача через ${TetherRoute.label(mode)}: нужен root"
        val on = isOn()
        val line = when {
            on && Prefs.tetherMode == mode -> {
                Privileged.exec("${cli()} stop")
                for (i in 0 until 10) {
                    if (!isOn()) break
                    delay(300)
                }
                // Only once it is really down: clients of a hotspot that stayed up must not
                // fall through to the direct route.
                if (isOn()) {
                    "точка доступа не выключилась — раздача через ${TetherRoute.label(mode)} оставлена"
                } else {
                    if (!keepRoute) Prefs.tetherMode = TetherMode.DIRECT
                    TetherRoute.apply()
                    "точка доступа выключена"
                }
            }
            on -> {
                Prefs.tetherMode = mode
                TetherWatch.sync()
                TetherRoute.apply()
            }
            else -> {
                Prefs.tetherMode = mode
                TetherWatch.sync()
                Privileged.exec("${cli()} start")
                // The tether broadcast re-applies too; this covers a process that is not
                // registered for it yet.
                for (i in 0 until 20) {
                    if (isOn()) break
                    delay(500)
                }
                val route = TetherRoute.apply()
                if (lastOn) "точка доступа включена · $route" else "точка доступа не включилась"
            }
        }
        Prefs.log(line)
        HotspotTiles.refresh()
        return line
    }

    private fun cli() = "CLASSPATH=${App.ctx.applicationInfo.sourceDir} app_process /system/bin com.netmode.switcher.HotspotCli"
}

abstract class BaseHotspotTileService : TileService() {

    protected abstract val mode: TetherMode
    protected abstract val labelRes: Int

    override fun onStartListening() {
        super.onStartListening()
        paint(busy = false)
        App.scope.launch {
            HotspotControl.isOn()
            // Painted directly, never through HotspotTiles.refresh(): asking for a listening
            // state from inside onStartListening() calls onStartListening() again, forever.
            paint(busy = false)
        }
    }

    override fun onClick() {
        super.onClick()
        paint(busy = true)
        App.scope.launch {
            HotspotControl.toggle(mode)
            paint(busy = false)
        }
    }

    private fun paint(busy: Boolean) {
        val tile = qsTile ?: return
        val active = HotspotControl.activeIn(mode)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_hotspot_tile)
        tile.label = getString(labelRes)
        tile.subtitle = if (busy) getString(R.string.working) else getString(if (active) R.string.ap_tile_on else R.string.ap_tile_off)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}

class HotspotProxyTileService : BaseHotspotTileService() {
    override val mode = TetherMode.PROXY
    // Short in the shade, where "Раздача · Proxy" is cut off; the manifest keeps the long
    // name for the list tiles are added from.
    override val labelRes = R.string.ap_tile_short_proxy
}

class HotspotVpnTileService : BaseHotspotTileService() {
    override val mode = TetherMode.VPN
    override val labelRes = R.string.ap_tile_short_vpn
}

object HotspotTiles {
    /** Repaints both tiles after a change made outside them (never call from a tile). */
    fun refresh() {
        Widgets.update()
        HotspotPresetTiles.refresh()
        listOf(HotspotProxyTileService::class.java, HotspotVpnTileService::class.java).forEach { cls ->
            runCatching { TileService.requestListeningState(App.ctx, ComponentName(App.ctx, cls)) }
        }
    }
}
