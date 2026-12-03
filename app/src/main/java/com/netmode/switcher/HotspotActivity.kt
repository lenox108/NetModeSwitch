package com.netmode.switcher

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.netmode.switcher.databinding.ActivityHotspotBinding
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The Wi-Fi hotspot's own settings: name, password, protection, band, channel and the rest. */
class HotspotActivity : AppCompatActivity() {

    private lateinit var ui: ActivityHotspotBinding
    private var loaded: ApSettings? = null
    private var caps = ApCapability(32, emptyMap())

    // The option lists get the saved value added when it is not among them: otherwise saving
    // only a new name would silently reset, say, a limit of 7 clients or an unusual channel.
    private var secValues = listOf("wpa2", "wpa3t", "wpa3", "open")
    private var clientValues = listOf(0, 1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 25, 32)
    private var timeoutValues = listOf(0L, 1, 3, 5, 10, 15, 30, 60)
    private var savedChannel = 0
    private lateinit var bands: HotspotBandButtons
    private var saveBusy = false

    /** The form as last loaded or saved: "save" only shows when it has something to save. */
    private var savedForm: String? = null
    private lateinit var panel: HotspotPanel
    private lateinit var screen: HotspotScreen
    private lateinit var presets: HotspotPresetsUi
    private val countryScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        lifecycleScope.launch {
            val selectedChannel = channels().getOrNull(ui.channel.selectedItemPosition) ?: 0
            caps = runCatching { HotspotConfig.capability() }.getOrDefault(caps)
            if (HotspotBands.known(caps)) Prefs.hotspotAvailableBands = HotspotBands.resolve(caps, Compat.SDK, Prefs.hotspotAvailableBands)
            presets.bindAvailable(Prefs.hotspotAvailableBands)
            bands.bind(band(), Prefs.hotspotAvailableBands)
            fillChannels(selectedChannel)
            showBandHint()
            paintTweakControls(Privileged.choose() == Backend.ROOT)
            paintPower()
            panel.refresh()
        }
    }
    private val routeIds = mapOf(TetherMode.DIRECT to R.id.routeDirect, TetherMode.VPN to R.id.routeVpn, TetherMode.PROXY to R.id.routeProxy)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityHotspotBinding.inflate(layoutInflater)
        setContentView(ui.root)
        screen = HotspotScreen(ui)
        screen.restore(savedInstanceState)
        presets = HotspotPresetsUi(this, ui) { preset ->
            performHotspotAction(reloadRadio = true) { HotspotControl.startPreset(preset) }
        }
        ui.toolbar.setNavigationOnClickListener { finish() }
        ui.wifiCountry.setOnClickListener {
            countryScreen.launch(android.content.Intent(this, WifiCountryActivity::class.java))
        }
        ui.save.setOnClickListener { save() }
        bands = HotspotBandButtons(ui)
        val avail = Prefs.hotspotAvailableBands
        bands.bind(Prefs.hotspotPickBand?.takeIf { it in avail } ?: listOf("2", "5").firstOrNull { it in avail } ?: "keep", avail)
        bands.setEnabled(false)
        bands.onChange = { fillChannels(Prefs.hotspotPickChannel(band())); rememberPick(); showBandHint(); paintPower() }
        panel = HotspotPanel(this, ui) { on -> powerOn = on; paintPower() }
        panel.start()
        ui.autoOff.setOnCheckedChangeListener { _, on ->
            ui.timeoutRow.visibility = if (on) View.VISIBLE else View.GONE
            paintSave()
        }
        ui.security.onChange = {
            ui.passLayout.visibility = if (secValues[it] == "open") View.GONE else View.VISIBLE
            paintSave()
        }
        ui.channel.onChange = { rememberPick(); paintPower() }
        ui.clients.onChange = { paintSave() }
        ui.timeout.onChange = { paintSave() }
        listOf(ui.hidden, ui.ax, ui.randomMac).forEach { it.setOnCheckedChangeListener { _, _ -> paintSave() } }
        listOf(ui.ssid, ui.pass).forEach { field ->
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = paintSave()
            })
        }
        ui.save.isEnabled = false
        ui.save.visibility = View.GONE
        setupTether()
        setupTweaks()
        ui.powerButton.setOnClickListener {
            // The tag holds the last painted state: the button does what its label says.
            val route = selectedRoute()
            val radio = radioTarget()
            when {
                ui.powerButton.tag == true && !radioDirty() -> performHotspotAction { HotspotControl.stop(keepRoute = true) }
                // Band and channel are saved to Android first, so the shade starts the same.
                radio != null -> performHotspotAction(reloadRadio = true) { HotspotControl.startRadio(radio.first, radio.second, route) }
                else -> performHotspotAction { HotspotControl.start(route) }
            }
        }
        ui.toolbar.menu.add(R.string.ap_add_tiles).setOnMenuItemClickListener { addTiles(); true }
        paintQuick()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        screen.save(outState)
        super.onSaveInstanceState(outState)
    }

    private fun load() {
        lifecycleScope.launch {
            val s = runCatching { HotspotConfig.read() }.getOrNull()
            caps = runCatching { HotspotConfig.capability() }.getOrDefault(caps)
            if (HotspotBands.known(caps)) Prefs.hotspotAvailableBands = HotspotBands.resolve(caps, Compat.SDK, Prefs.hotspotAvailableBands)
            presets.bindAvailable(Prefs.hotspotAvailableBands)
            if (s == null) {
                // Before Android 11 the hotspot settings are another API (WifiConfiguration),
                // not supported here: they stay in the system settings, the routes still work.
                ui.savedSummary.setText(if (Compat.SDK < 30) R.string.ap_legacy else R.string.ap_read_failed)
                bands.setEnabled(false)
                ui.channel.isEnabled = false
                return@launch
            }
            loaded = s
            ui.ssid.setText(s.ssid)
            ui.pass.setText(s.pass)
            val secLabels = mutableListOf(getString(R.string.ap_sec_wpa2), getString(R.string.ap_sec_wpa3t),
                getString(R.string.ap_sec_wpa3), getString(R.string.ap_sec_open))
            if (s.sec !in secValues) { secValues = secValues + s.sec; secLabels += s.sec.uppercase() }
            ui.security.setItems(secLabels, secValues.indexOf(s.sec))
            ui.passLayout.visibility = if (s.sec == "open") View.GONE else View.VISIBLE
            // The last pick on this screen wins over Android's radio, which a shade tile may have changed.
            val pick = Prefs.hotspotPickBand?.takeIf { it in Prefs.hotspotAvailableBands }
            bands.bind(pick ?: ApRadio.key(s.radio), Prefs.hotspotAvailableBands)
            showBandHint()
            savedChannel = s.channel
            fillChannels(if (pick != null && pick == band()) Prefs.hotspotPickChannel(pick) else s.channel)
            clientValues = (clientValues.filter { it <= caps.max } + s.clients).distinct().sorted()
            ui.clients.setItems(clientValues.map { if (it == 0) getString(R.string.ap_no_limit) else it.toString() },
                clientValues.indexOf(s.clients).coerceAtLeast(0))
            ui.autoOff.isChecked = s.autoOff
            ui.timeoutRow.visibility = if (s.autoOff) View.VISIBLE else View.GONE
            timeoutValues = (timeoutValues + s.timeout).distinct().sorted()
            ui.timeout.setItems(timeoutValues.map { if (it == 0L) getString(R.string.ap_default) else getString(R.string.ap_minutes, it) },
                timeoutValues.indexOf(s.timeout).coerceAtLeast(0))
            ui.hidden.isChecked = s.hidden
            ui.ax.isChecked = s.ax
            ui.randomMac.isChecked = s.randomMac
            ui.save.isEnabled = true
            paintTweakControls(Privileged.choose() == Backend.ROOT)
            savedForm = form()
            paintSave()
            paintPower()
            showStatus()
            // A pick from an earlier visit may not be in Android yet (e.g. made while it was on).
            if (pick != null) pushPick()
        }
    }

    /** Band and channel are not here: they are applied by the power button, not by "save". */
    private fun form(): String = listOf(
        ui.ssid.text, ui.pass.text, ui.security.selectedItemPosition,
        ui.clients.selectedItemPosition, ui.autoOff.isChecked, ui.timeout.selectedItemPosition,
        ui.hidden.isChecked, ui.ax.isChecked, ui.randomMac.isChecked,
    ).joinToString("\u0000")

    private fun paintSave() {
        val saved = savedForm
        ui.save.visibility = if (saved != null && form() != saved) View.VISIBLE else View.GONE
    }

    private fun showStatus() {
        loaded?.let { ui.savedSummary.text = "${it.ssid} · ${it.sec.uppercase()}" }
        panel.refresh()
    }

    private fun band(): String = bands.selectedKey

    private fun rememberPick() {
        if (band() == "keep") return
        Prefs.hotspotPickBand = band()
        Prefs.setHotspotPickChannel(band(), selectedChannel())
        pushPick()
    }

    private fun pushPick() {
        if (band() == "keep") return
        // While the hotspot is off, store the pick in Android too: the main card, the plain
        // hotspot tile and the system shade then start on the same band.
        if (powerOn == true || loaded == null || tetherBusy) return
        val (key, channel) = band() to selectedChannel()
        lifecycleScope.launch {
            val saved = HotspotControl.saveRadio(key, channel) ?: return@launch
            if (isDestroyed || band() != key) return@launch
            loaded = saved
            savedChannel = saved.channel
            paintPower()
        }
    }

    private fun showBandHint() {
        ui.bandHint.text = buildList {
            when (band()) {
                "auto25" -> add("Авто: Android выберет один диапазон — 2,4 или 5 ГГц.")
                "dual25" -> add("2,4 и 5 ГГц одновременно. Android может отключать незанятый диапазон для экономии энергии.")
                "keep" -> add("Сохранится текущая системная конфигурация диапазонов и каналов.")
                else -> if (caps.channels[band()].orEmpty().isEmpty())
                    add("Список каналов ${ApRadio.label(band())} недоступен. Оставь канал «Авто»; возможность применения проверит Android при сохранении.")
            }
        }.joinToString("\n")
        ui.bandHint.visibility = if (ui.bandHint.text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun setRouteEnabled(enabled: Boolean) {
        listOf(ui.routeDirect, ui.routeVpn, ui.routeProxy).forEach { it.isEnabled = enabled }
    }

    private fun selectedRoute(): TetherMode = routeIds.entries.firstOrNull { it.value == ui.routeGroup.checkedButtonId }?.key ?: Prefs.tetherMode

    private fun channels(): List<Int> {
        val list = listOf(0) + caps.channels[band()].orEmpty()
        // The saved channel stays pickable on its own band even if the list lacks it.
        val own = savedChannel.takeIf { it != 0 && loaded?.let { s -> ApRadio.key(s.radio) } == band() }
        // The channel picked earlier on this band stays pickable too.
        val pick = Prefs.hotspotPickChannel(band()).takeIf { it != 0 }
        return (list + listOfNotNull(own, pick)).distinct()
    }

    private fun fillChannels(selected: Int) {
        val list = channels()
        ui.channel.isEnabled = band() in listOf("2", "5", "6")
        ui.channel.setItems(list.map { if (it == 0) getString(R.string.ap_auto) else it.toString() },
            list.indexOf(selected).coerceAtLeast(0))
    }

    /** Last read hotspot state for the power button; null when unknown. */
    private var powerOn: Boolean? = null

    private fun selectedChannel(): Int = channels().getOrNull(ui.channel.selectedItemPosition) ?: 0

    /** Band key and channel the power button applies, or null to leave Android's radio as it is. */
    private fun radioTarget(): Pair<String, Int>? {
        if (loaded == null || Compat.SDK < 30 || band() == "keep") return null
        return band() to if (band() in listOf("2", "5", "6")) selectedChannel() else 0
    }

    /** The picked band or channel differs from what the running hotspot uses. */
    private fun radioDirty(): Boolean {
        val s = loaded ?: return false
        val (key, channel) = radioTarget() ?: return false
        return key != ApRadio.key(s.radio) || (key in listOf("2", "5", "6") && channel != s.channel)
    }

    private fun paintPower() {
        val route = if (Prefs.tetherMode == TetherMode.DIRECT) getString(R.string.ap_route_direct) else TetherRoute.label(Prefs.tetherMode)
        val radio = radioTarget()
        val freq = radio?.let { (key, channel) ->
            val name = when (key) { "2" -> "2,4 ГГц"; "5" -> "5 ГГц"; "6" -> "6 ГГц"; "dual25" -> "2,4 + 5 ГГц"; else -> "Авто" }
            if (channel != 0) "$name · кан. $channel" else name
        }
        val label = getString(R.string.ap_power_on_short) + " · " + listOfNotNull(route, freq).joinToString(" · ")
        HotspotScreen.power(ui, powerOn, Prefs.tetherMode, label, radioDirty())
    }

    private fun save() {
        if (saveBusy || tetherBusy) return
        val base = loaded ?: return
        val sec = secValues[ui.security.selectedItemPosition]
        val ssid = ui.ssid.text.toString().trim()
        val pass = ui.pass.text.toString()
        when {
            ssid.isEmpty() -> return toast(R.string.ap_ssid_required)
            sec != "open" && pass.length < 8 -> return toast(R.string.ap_pass_short)
        }
        val s = base.copy(
            ssid = ssid,
            pass = if (sec == "open") "" else pass,
            sec = sec,
            hidden = ui.hidden.isChecked,
            clients = clientValues[ui.clients.selectedItemPosition],
            autoOff = ui.autoOff.isChecked,
            timeout = timeoutValues[ui.timeout.selectedItemPosition],
            ax = ui.ax.isChecked,
            randomMac = ui.randomMac.isChecked,
        )
        saveBusy = true
        paintTweakControls(false)
        lifecycleScope.launch {
            val error = runCatching { HotspotControl.saveSettings(s, base) }.getOrElse { it.message ?: it.javaClass.simpleName }
            saveBusy = false
            if (error == null) {
                loaded = runCatching { HotspotConfig.read() }.getOrNull() ?: s
                savedForm = form()
                paintSave()
                Prefs.log("точка доступа: сохранено — ${HotspotConfig.summary(loaded!!)}")
                toast(R.string.ap_saved)
                showStatus()
            } else {
                Toast.makeText(this@HotspotActivity, getString(R.string.ap_save_failed, error), Toast.LENGTH_LONG).show()
            }
            paintTweakControls(Privileged.choose() == Backend.ROOT)
        }
    }

    private fun paintQuick() {
        lifecycleScope.launch {
            // The settings screen must remain usable while root / Shizuku is unavailable.
            powerOn = runCatching { HotspotControl.isOn() }.getOrNull()
            paintPower()
            val root = Privileged.choose() == Backend.ROOT
            // Keep the route buttons in step with what the power button or a preset just did.
            programmatic = true
            setRouteEnabled(true)
            ui.routeGroup.check(routeIds.getValue(Prefs.tetherMode))
            ui.proxyRow.visibility = if (Prefs.tetherMode == TetherMode.PROXY) View.VISIBLE else View.GONE
            programmatic = false
            paintTweakControls(root)
        }
    }

    private fun performHotspotAction(reloadRadio: Boolean = false, action: suspend () -> String) {
        if (tetherBusy || tweaksBusy || saveBusy) return
        tetherBusy = true
        paintTweakControls(false)
        ui.presetStatus.visibility = View.VISIBLE
        ui.presetStatus.setText(R.string.working)
        // A frequency switch must finish even if the user leaves this page mid-restart.
        App.scope.launch {
            val line = runCatching { action() }.getOrElse { "Ошибка: ${it.message}" }
            val current = if (reloadRadio) runCatching { HotspotConfig.read() }.getOrNull() else null
            withContext(Dispatchers.Main) {
                tetherBusy = false
                if (!isDestroyed) {
                    ui.tetherStatus.text = line
                    ui.presetStatus.text = line
                    if (current != null) {
                        // Keep unsaved identity/advanced edits; only the launched band is replaced.
                        loaded = current
                        savedChannel = current.channel
                        bands.bind(ApRadio.key(current.radio), Prefs.hotspotAvailableBands)
                        fillChannels(current.channel)
                        showBandHint()
                    }
                    paintQuick()
                    showStatus()
                }
            }
        }
    }

    /** One request at a time; a second one while the first dialog is up is refused unseen. */
    private fun addTiles(remaining: List<Pair<Class<*>, Int>> = listOf(
        HotspotProxyTileService::class.java to R.string.ap_tile_proxy,
        HotspotVpnTileService::class.java to R.string.ap_tile_vpn,
    )) {
        if (android.os.Build.VERSION.SDK_INT < 33 || !Compat.canRequestTile) return Compat.tilesByHand(this)
        val (cls, label) = remaining.firstOrNull() ?: return
        getSystemService(android.app.StatusBarManager::class.java).requestAddTileService(
            android.content.ComponentName(this, cls), getString(label),
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_hotspot_tile), mainExecutor,
        ) { result ->
            if (result == android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                Toast.makeText(this, getString(R.string.tile_already, getString(label)), Toast.LENGTH_SHORT).show()
            }
            addTiles(remaining.drop(1))
        }
    }

    /** Proxy choices: the saved one plus whatever listens on 127.0.0.1 right now. */
    private var proxies: List<String> = emptyList()

    /** One explicit route choice, applied immediately. */
    private fun setupTether() {
        ui.checkTether.setOnClickListener {
            ui.checkTether.isEnabled = false
            lifecycleScope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching { TetherRoute.diagnostics() }.getOrElse { "Проверка не завершилась: ${it.message}" }
                }
                if (!isDestroyed) {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this@HotspotActivity)
                        .setTitle(R.string.tether_check).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
                    paintTweakControls(Privileged.choose() == Backend.ROOT)
                }
            }
        }
        val mode = Prefs.tetherMode
        ui.routeGroup.check(routeIds.getValue(mode))
        ui.proxyRow.visibility = if (mode == TetherMode.PROXY) View.VISIBLE else View.GONE
        proxies = listOf(Prefs.tetherProxy)
        fillProxies()
        ui.routeGroup.addOnButtonCheckedListener { _, _, checked ->
            if (checked && !programmatic) {
                ui.proxyRow.visibility = if (selectedRoute() == TetherMode.PROXY) View.VISIBLE else View.GONE
                setTether()
            }
        }
        ui.proxyAddr.onChange = { i ->
            if (i == proxies.size) manualProxy()
            else {
                Prefs.tetherProxy = proxies[i].substringBefore(' ')
                // A detected local proxy needs no login.
                Prefs.tetherProxyUser = ""
                Prefs.tetherProxyPass = ""
                setTether()
            }
        }
        lifecycleScope.launch {
            val found = runCatching { TetherRoute.localProxies() }.getOrDefault(emptyList())
                .map { (port, proc) -> "127.0.0.1:$port" + if (proc.isNotEmpty()) " ($proc)" else "" }
            proxies = (listOf(Prefs.tetherProxy) + found).distinctBy { it.substringBefore(' ') }
            fillProxies()
            showTether(null)
        }
    }

    /** The detected and saved proxies, then "enter manually" as the last item. */
    private fun fillProxies() {
        val current = Prefs.tetherProxy + if (Prefs.tetherProxyUser.isNotEmpty()) " (с логином)" else ""
        val labels = listOf(current) + proxies.drop(1) + getString(R.string.proxy_manual)
        ui.proxyAddr.setItems(labels, 0)
    }

    private fun manualProxy() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        fun field(hint: Int, value: String, type: Int): com.google.android.material.textfield.TextInputEditText {
            val layout = com.google.android.material.textfield.TextInputLayout(this).apply { setHint(hint) }
            val edit = com.google.android.material.textfield.TextInputEditText(layout.context).apply {
                setText(value); inputType = type; maxLines = 1
            }
            layout.addView(edit)
            box.addView(layout)
            return edit
        }
        val cur = Prefs.tetherProxy
        val host = field(R.string.proxy_host, cur.substringBeforeLast(':'),
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val port = field(R.string.proxy_port, cur.substringAfterLast(':', ""), android.text.InputType.TYPE_CLASS_NUMBER)
        val user = field(R.string.proxy_user, Prefs.tetherProxyUser, android.text.InputType.TYPE_CLASS_TEXT)
        val pass = field(R.string.proxy_pass, Prefs.tetherProxyPass,
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.proxy_manual_title)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val h = host.text.toString().trim()
                val p = port.text.toString().trim().toIntOrNull()
                if (h.isEmpty() || p == null || p !in 1..65535) {
                    toast(R.string.proxy_invalid)
                    fillProxies()
                    return@setPositiveButton
                }
                Prefs.tetherProxy = "$h:$p"
                Prefs.tetherProxyUser = user.text.toString().trim()
                Prefs.tetherProxyPass = pass.text.toString()
                proxies = listOf(Prefs.tetherProxy) + proxies.drop(1).filter { it.substringBefore(' ') != Prefs.tetherProxy }
                fillProxies()
                setTether()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> fillProxies() }
            .show()
    }

    /** Set while the switches are changed from code, so that is not taken for a tap. */
    private var programmatic = false
    private var tweaksBusy = false
    private var tetherBusy = false

    private var ttlValues = emptyList<Int>()

    private fun setupTweaks() {
        ui.fixTtl.isChecked = Prefs.tetherTtlEnabled
        fillTtlValues()
        ui.fixTtl.setOnCheckedChangeListener { _, on ->
            if (!programmatic) {
                Prefs.tetherTtlEnabled = on
                applyTweaks()
            }
        }
        ui.ttlValue.onChange = { index ->
            if (index == ttlValues.size) manualTtl()
            else {
                Prefs.tetherTtlValue = ttlValues[index]
                applyTweaks()
            }
        }
        ui.checkTweaks.setOnClickListener { diagnoseTtl() }
        // Also refreshes a screen opened after a network callback or a background restoration.
        applyTweaks()
    }

    private fun fillTtlValues() {
        ttlValues = (listOf(0, 64, 128, 255) + Prefs.tetherTtlValue).distinct().sorted()
        ui.ttlValue.setItems(ttlValues.map {
            if (it == 0) getString(R.string.tether_ttl_auto) else it.toString()
        } + getString(R.string.tether_ttl_manual), ttlValues.indexOf(Prefs.tetherTtlValue))
    }

    private fun manualTtl() {
        fillTtlValues()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = com.google.android.material.textfield.TextInputLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            setHint(R.string.tether_ttl_value)
        }
        val edit = com.google.android.material.textfield.TextInputEditText(layout.context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            maxLines = 1
            if (Prefs.tetherTtlValue != 0) setText(Prefs.tetherTtlValue.toString())
            filters = arrayOf(android.text.InputFilter.LengthFilter(3))
        }
        layout.addView(edit)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tether_ttl_value)
            .setView(layout)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val value = edit.text.toString().trim().toIntOrNull()
                if (value == null || value !in 1..255) {
                    layout.error = getString(R.string.tether_ttl_invalid)
                } else {
                    Prefs.tetherTtlValue = value
                    fillTtlValues()
                    dialog.dismiss()
                    applyTweaks()
                }
            }
        }
        dialog.show()
    }

    private fun diagnoseTtl() {
        ui.checkTweaks.isEnabled = false
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching { NetworkTweaks.diagnose() }.getOrElse { TtlReport("Проверка не завершилась: ${it.message}", false, null) }
            }
            ui.checkTweaks.isEnabled = true
            if (isDestroyed) return@launch
            val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this@HotspotActivity)
                .setTitle(R.string.tether_tweaks_check)
                .setMessage(report.text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.copy) { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("TTL", report.text))
                }
            report.loadable?.let { path ->
                dialog.setNegativeButton(R.string.tether_ttl_load_module) { _, _ ->
                    lifecycleScope.launch {
                        val line = withContext(Dispatchers.IO) { NetworkTweaks.loadModule(path) }
                        Prefs.log("TTL: $line ($path)")
                        Toast.makeText(this@HotspotActivity, line, Toast.LENGTH_LONG).show()
                        applyTweaks()
                    }
                }
            }
            dialog.show()
        }
    }

    private fun paintTweakControls(root: Boolean) {
        val ready = root && !tweaksBusy && !tetherBusy && !saveBusy
        ui.fixTtl.isEnabled = ready
        ui.ttlValue.isEnabled = ready && Prefs.tetherTtlEnabled
        ui.checkTweaks.isEnabled = ready
        ui.checkTether.isEnabled = ready
        ui.ttlRow.visibility = if (Prefs.tetherTtlEnabled) View.VISIBLE else View.GONE
        ui.tweaksOffloadHint.visibility = if (Prefs.tetherTtlEnabled) View.VISIBLE else View.GONE
        setRouteEnabled(ready)
        ui.powerButton.isEnabled = ready
        ui.powerButton.alpha = if (ready) 1f else 0.5f
        ui.ttlRouteHint.visibility = if (Prefs.tetherTtlEnabled && Prefs.tetherMode != TetherMode.DIRECT) View.VISIBLE else View.GONE
        presets.setEnabled(ready && loaded != null && Compat.SDK >= 30)
        ui.save.isEnabled = loaded != null && !tetherBusy && !saveBusy
        bands.setEnabled(loaded != null && !tetherBusy && !saveBusy)
        ui.channel.isEnabled = loaded != null && !tetherBusy && !saveBusy && band() in listOf("2", "5", "6")
    }

    /** The operation survives activity destruction, so turning a switch off always restores. */
    private fun applyTweaks(inspect: Boolean = false) {
        if (tweaksBusy) return
        tweaksBusy = true
        paintTweakControls(false)
        ui.tweaksStatus.setText(R.string.working)
        App.scope.launch {
            val line = runCatching {
                if (inspect) NetworkTweaks.recheck()
                WifiMonitor.syncAll()
                val applied = NetworkTweaks.apply()
                TetherWatch.sync()
                if (inspect) NetworkTweaks.inspect() else applied
            }.getOrElse { "TTL / IPv6: ошибка ${it.message}" }
            // Re-evaluate foreground-service need after a successful restoration.
            WifiMonitor.register()
            val root = Privileged.choose() == Backend.ROOT
            withContext(Dispatchers.Main) {
                tweaksBusy = false
                if (!isDestroyed) {
                    ui.tweaksStatus.text = line.ifBlank { getString(R.string.tether_tweaks_off) }
                    paintTweakControls(root)
                }
            }
        }
    }

    private fun setTether() {
        if (programmatic) return
        Prefs.tetherMode = selectedRoute()
        setRouteEnabled(false)
        tetherBusy = true
        paintTweakControls(false)
        ui.tetherStatus.setText(R.string.working)
        lifecycleScope.launch {
            TetherWatch.sync()
            val line = runCatching { TetherRoute.apply() }.getOrElse { "раздача: ошибка ${it.message}" }
            tetherBusy = false
            Prefs.log(line)
            showTether(line)
            paintQuick()
            panel.refresh()
        }
    }

    private fun showTether(line: String?) {
        lifecycleScope.launch {
            val root = Privileged.choose() == Backend.ROOT
            setRouteEnabled(root)
            paintTweakControls(root)
            if (!tweaksBusy) ui.tweaksStatus.text = NetworkTweaks.status.ifBlank { getString(R.string.tether_tweaks_off) }
            ui.tetherStatus.text = when {
                !root -> getString(R.string.tether_need_root)
                line != null -> line
                else -> when (Prefs.tetherMode) {
                    TetherMode.DIRECT -> "Интернет SIM раздаётся как есть"
                    TetherMode.VPN -> "Устройства выходят в интернет через VPN телефона. Без VPN раздача блокируется"
                    TetherMode.PROXY -> "Устройства выходят в интернет через Proxy. Без Proxy раздача блокируется"
                }
            }
        }
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
}
