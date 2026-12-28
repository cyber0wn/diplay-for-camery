package com.shilapi.xcertplay.settings

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.DiPlayButton
import com.shilapi.xcertplay.DiPlayButtonKind
import com.shilapi.xcertplay.DiPlayPalette
import com.shilapi.xcertplay.appDialogBuilder
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.MeterPatch
import com.shilapi.xcertplay.hud.ToyotaMeterSong

/** Instrument-cluster media display settings shared by the home and in-session settings surfaces. */
internal object CamryMeterSettingsSection {
    private const val ROW_GAP_DP = 12
    private const val CONTROL_HEIGHT_DP = 56

    fun create(
        context: Context,
        palette: DiPlayPalette,
        overlay: Boolean = false,
        indexText: (String) -> Unit = {},
    ): LinearLayout {
        val theme = if (overlay) SettingsTheme.overlay(palette) else SettingsTheme.card(palette)
        fun text(id: Int) = context.getString(id)
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lateinit var render: () -> Unit
        render = {
            root.removeAllViews()
            if (overlay) {
                root.addView(
                    SettingsWidgets.createCategoryHeader(context, text(R.string.settings_camry_meter_title), theme),
                    LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = theme.dp(context, ROW_GAP_DP)
                    },
                )
            }
            val songEnabled = ToyotaMeterSong.enabled(context)
            indexText(text(R.string.settings_camry_meter_song_title))
            root.addView(
                SettingsWidgets.createSwitchRow(
                    context = context,
                    label = text(R.string.settings_camry_meter_song_title),
                    description = text(R.string.settings_camry_meter_song_description),
                    checked = songEnabled,
                    theme = theme,
                    onChanged = { enabled ->
                        ToyotaMeterSong.setEnabled(context, enabled)
                        render()
                    },
                ).rowView,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(context, ROW_GAP_DP) },
            )
            indexText(text(R.string.settings_camry_meter_persist_title))
            root.addView(
                SettingsWidgets.createSwitchRow(
                    context = context,
                    label = text(R.string.settings_camry_meter_persist_title),
                    description = text(R.string.settings_camry_meter_persist_description),
                    checked = ToyotaMeterSong.persistOn(context),
                    theme = theme,
                    enabled = songEnabled,
                    onChanged = { persist ->
                        ToyotaMeterSong.setPersist(context, persist)
                        render()
                    },
                ).rowView,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(context, ROW_GAP_DP) },
            )
            indexText(text(R.string.settings_camry_meter_patch_title))
            root.addView(
                SettingsWidgets.createSwitchRow(
                    context = context,
                    label = text(R.string.settings_camry_meter_patch_title),
                    description = text(R.string.settings_camry_meter_patch_description),
                    checked = MeterPatch.enabled(context),
                    theme = theme,
                    onChanged = { enabled ->
                        MeterPatch.setEnabled(context, enabled)
                        render()
                    },
                ).rowView,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(context, ROW_GAP_DP) },
            )
            root.addView(
                TextView(context).apply {
                    text = text(R.string.settings_camry_meter_patch_hint)
                    textSize = 14f
                    setTextColor(if (MeterPatch.enabled(context)) palette.warning else theme.textSecondary)
                },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(context, ROW_GAP_DP) },
            )
            val icons = MeterPatch.iconValues
            val labels = icons.map { icon ->
                when (icon) {
                    MeterPatch.ICON_NONE -> text(R.string.settings_camry_meter_icon_none)
                    MeterPatch.ICON_IQT -> text(R.string.settings_camry_meter_icon_iqt)
                    MeterPatch.ICON_IPOD -> text(R.string.settings_camry_meter_icon_ipod)
                    else -> text(R.string.settings_camry_meter_icon_music)
                }
            }
            val current = MeterPatch.modeIcon(context).let { icons.indexOf(it).coerceAtLeast(0) }
            val iconTitle = "${text(R.string.settings_camry_meter_icon_title)} · ${labels[current]}"
            indexText(text(R.string.settings_camry_meter_icon_title))
            root.addView(
                DiPlayButton(context).apply {
                    this.text = iconTitle
                    textSize = 16f
                    minHeight = theme.dp(context, CONTROL_HEIGHT_DP)
                    style(DiPlayButtonKind.SECONDARY, palette, overlay)
                    setOnClickListener {
                        var selected = current
                        context.appDialogBuilder()
                            .setTitle(R.string.settings_camry_meter_icon_title)
                            .setSingleChoiceItems(labels.toTypedArray(), current) { _, which -> selected = which }
                            .setPositiveButton(R.string.save) { _, _ ->
                                MeterPatch.setModeIcon(context, icons[selected])
                                render()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                },
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = theme.dp(context, ROW_GAP_DP)
                },
            )
            root.addView(
                TextView(context).apply {
                    text = text(R.string.settings_camry_meter_icon_hint)
                    textSize = 14f
                    setTextColor(theme.textSecondary)
                },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(context, ROW_GAP_DP) },
            )
        }
        render()
        return root
    }
}
