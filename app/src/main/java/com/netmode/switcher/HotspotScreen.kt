package com.netmode.switcher

import android.os.Bundle
import android.content.res.ColorStateList
import android.view.View
import androidx.core.view.ViewCompat
import com.google.android.material.color.MaterialColors
import com.netmode.switcher.databinding.ActivityHotspotBinding

/** Presentation only: section disclosure and the power button. */
internal class HotspotScreen(private val ui: ActivityHotspotBinding) {
    private val sections = listOf(
        "stats" to (ui.statsToggle to ui.statsDetails),
        "presets" to (ui.presetsToggle to ui.presetsDetails),
        "identity" to (ui.identityToggle to ui.identityDetails),
        "advanced" to (ui.advancedToggle to ui.advancedDetails),
    )

    /** Remembered across visits; the other sections only across a rotation. */
    private val remembered = mapOf("presets" to true)
    private val prefs = ui.root.context.getSharedPreferences("hotspot_ui", 0)

    fun restore(state: Bundle?) {
        sections.forEach { (key, pair) ->
            val (button, content) = pair
            fun paint(open: Boolean) {
                content.visibility = if (open) View.VISIBLE else View.GONE
                button.setIconResource(if (open) R.drawable.ic_hotspot_collapse else R.drawable.ic_expand)
                ViewCompat.setStateDescription(button, if (open) "Развёрнуто" else "Свёрнуто")
            }
            val default = remembered[key]?.let { prefs.getBoolean("open_$key", it) } ?: false
            paint(state?.getBoolean("hotspot_section_$key") ?: default)
            button.setOnClickListener {
                val open = content.visibility != View.VISIBLE
                paint(open)
                if (key in remembered) prefs.edit().putBoolean("open_$key", open).apply()
            }
        }
    }

    fun save(out: Bundle) {
        sections.forEach { (key, pair) -> out.putBoolean("hotspot_section_$key", pair.second.visibility == View.VISIBLE) }
    }

    companion object {
        /**
         * The one power button and the headline above it. [on] null means the state could not
         * be read: the button then offers "on", which is harmless on a running hotspot.
         */
        fun power(ui: ActivityHotspotBinding, on: Boolean?, mode: TetherMode,
                  offLabel: String = ui.root.context.getString(R.string.ap_power_on), apply: Boolean = false) {
            val ctx = ui.root.context
            val route = TetherRoute.label(mode)
            ui.powerTitle.text = when (on) {
                true -> ctx.getString(R.string.ap_power_state_on) + " · " + route
                false -> ctx.getString(R.string.ap_power_state_off)
                null -> ctx.getString(R.string.ap_power_state_unknown)
            }
            ui.powerButton.tag = on == true
            // Icon-only round button: the label lives in the content description for TalkBack.
            ui.powerButton.text = null
            val label = when {
                on != true -> offLabel
                apply -> ctx.getString(R.string.ap_power_apply)
                else -> ctx.getString(R.string.ap_power_off)
            }
            ui.powerButton.contentDescription =
                if (on == true && apply) label + ". " + ctx.getString(R.string.ap_power_apply_hint) else label
            androidx.appcompat.widget.TooltipCompat.setTooltipText(ui.powerButton, label)
            val (bg, fg) = when {
                on != true -> com.google.android.material.R.attr.colorPrimaryContainer to com.google.android.material.R.attr.colorOnPrimaryContainer
                apply -> com.google.android.material.R.attr.colorTertiaryContainer to com.google.android.material.R.attr.colorOnTertiaryContainer
                else -> com.google.android.material.R.attr.colorErrorContainer to com.google.android.material.R.attr.colorOnErrorContainer
            }
            val bgColor = MaterialColors.getColor(ui.powerButton, bg)
            val fgColor = MaterialColors.getColor(ui.powerButton, fg)
            ui.powerButton.backgroundTintList = ColorStateList.valueOf(bgColor)
            ui.powerButton.setTextColor(fgColor)
            ui.powerButton.iconTint = ColorStateList.valueOf(fgColor)
            ViewCompat.setStateDescription(ui.powerButton, if (on == true) "Включена" else "Выключена")
            ui.liveTraffic.visibility = if (on == true) View.VISIBLE else View.GONE
            ui.ttlRouteHint.visibility = if (mode != TetherMode.DIRECT && Prefs.tetherTtlEnabled) View.VISIBLE else View.GONE
        }
    }
}
