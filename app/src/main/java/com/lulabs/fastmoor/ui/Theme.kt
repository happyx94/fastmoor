package com.lulabs.fastmoor.ui

import android.content.Context
import android.content.res.Configuration
import com.lulabs.fastmoor.core.Prefs

/*
 * Single place for colours, sizes and type. Colour constants stay in the form
 *   const val LIGHT_<ROLE> = 0xAARRGGBB.toInt()
 * because tools/contrast_check.py parses them and checks every text/background pair the UI renders.
 * Add a role here AND its rendered pairs to tools/contrast_check.py in the same change.
 */
object Theme {
    // ---- light ----
    const val LIGHT_BG = 0xFFF6F4EF.toInt()
    const val LIGHT_SURFACE = 0xFFFFFFFF.toInt()
    const val LIGHT_SURFACE2 = 0xFFF1EEE7.toInt()
    const val LIGHT_FIELD = 0xFFFFFFFF.toInt()
    const val LIGHT_TEXT = 0xFF1B1F23.toInt()
    const val LIGHT_MUTED = 0xFF4A5560.toInt()
    const val LIGHT_ACCENT = 0xFF0B6E6E.toInt()
    const val LIGHT_ON_ACCENT = 0xFFFFFFFF.toInt()
    const val LIGHT_ACCENT_TEXT = 0xFF0B6E6E.toInt()
    const val LIGHT_ACCENT_CONTAINER = 0xFFDCEEEB.toInt()
    const val LIGHT_OK = 0xFF1E6B34.toInt()
    const val LIGHT_OK_CONTAINER = 0xFFE0F1E3.toInt()
    const val LIGHT_WARN = 0xFF7A4A00.toInt()
    const val LIGHT_WARN_CONTAINER = 0xFFFCEFD2.toInt()
    const val LIGHT_DANGER = 0xFFB3261E.toInt()
    const val LIGHT_DANGER_CONTAINER = 0xFFFBE4E2.toInt()
    const val LIGHT_OUTLINE = 0xFF737E86.toInt()
    const val LIGHT_DIVIDER = 0xFFE3DED4.toInt()
    const val LIGHT_MARK_TILE = 0xFF0B4F55.toInt()

    // ---- dark ----
    const val DARK_BG = 0xFF0F1416.toInt()
    const val DARK_SURFACE = 0xFF182024.toInt()
    const val DARK_SURFACE2 = 0xFF1F2A2F.toInt()
    const val DARK_FIELD = 0xFF11181B.toInt()
    const val DARK_TEXT = 0xFFE8ECEE.toInt()
    const val DARK_MUTED = 0xFFA9B4BA.toInt()
    const val DARK_ACCENT = 0xFF5FD0C5.toInt()
    const val DARK_ON_ACCENT = 0xFF0F1416.toInt()
    const val DARK_ACCENT_TEXT = 0xFF5FD0C5.toInt()
    const val DARK_ACCENT_CONTAINER = 0xFF123B3A.toInt()
    const val DARK_OK = 0xFF7FD89A.toInt()
    const val DARK_OK_CONTAINER = 0xFF15301F.toInt()
    const val DARK_WARN = 0xFFF2B544.toInt()
    const val DARK_WARN_CONTAINER = 0xFF3A2C0E.toInt()
    const val DARK_DANGER = 0xFFFF8A80.toInt()
    const val DARK_DANGER_CONTAINER = 0xFF3B1A18.toInt()
    const val DARK_OUTLINE = 0xFF7C8B93.toInt()
    const val DARK_DIVIDER = 0xFF27333A.toInt()
    const val DARK_MARK_TILE = 0xFF0B4F55.toInt()

    // ---- type (sp) ----
    const val T_DISPLAY = 24f   // app name in the Macros header
    const val T_TITLE = 20f     // page titles
    const val T_HEAD = 17f      // card titles, macro names
    const val T_BODY = 16f      // body text, fields, rows
    const val T_SMALL = 14f     // secondary text
    const val T_LABEL = 13f     // chips, badges, section labels
    const val T_NAV = 12f       // bottom-nav labels

    // ---- sizes (dp) ----
    const val PAD = 16          // page side padding
    const val GAP = 12          // gap between cards
    const val CARD_PAD = 14
    const val RADIUS = 16f      // cards
    const val R_BTN = 14f       // buttons, fields
    const val TOUCH = 48        // minimum touch target
    const val MAX_W = 640       // content max width (landscape / tablets)

    /** Resolved dark flag: Prefs.THEME ("system" | "light" | "dark"), system = Configuration.uiMode. */
    fun isDark(ctx: Context, cfg: Configuration = ctx.resources.configuration): Boolean =
        when (Prefs.get(ctx).getString(Prefs.THEME, "system")) {
            "light" -> false
            "dark" -> true
            else -> (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
}

/** Resolved palette. Property names map to the constants: textOn… → TEXT, accentContainer → ACCENT_CONTAINER, etc. */
class Pal(val dark: Boolean) {
    private fun c(light: Int, dark: Int) = if (this.dark) dark else light
    val bg = c(Theme.LIGHT_BG, Theme.DARK_BG)
    val surface = c(Theme.LIGHT_SURFACE, Theme.DARK_SURFACE)
    val surface2 = c(Theme.LIGHT_SURFACE2, Theme.DARK_SURFACE2)
    val field = c(Theme.LIGHT_FIELD, Theme.DARK_FIELD)
    val text = c(Theme.LIGHT_TEXT, Theme.DARK_TEXT)
    val muted = c(Theme.LIGHT_MUTED, Theme.DARK_MUTED)
    val accent = c(Theme.LIGHT_ACCENT, Theme.DARK_ACCENT)
    val onAccent = c(Theme.LIGHT_ON_ACCENT, Theme.DARK_ON_ACCENT)
    val accentText = c(Theme.LIGHT_ACCENT_TEXT, Theme.DARK_ACCENT_TEXT)
    val accentContainer = c(Theme.LIGHT_ACCENT_CONTAINER, Theme.DARK_ACCENT_CONTAINER)
    val ok = c(Theme.LIGHT_OK, Theme.DARK_OK)
    val okContainer = c(Theme.LIGHT_OK_CONTAINER, Theme.DARK_OK_CONTAINER)
    val warn = c(Theme.LIGHT_WARN, Theme.DARK_WARN)
    val warnContainer = c(Theme.LIGHT_WARN_CONTAINER, Theme.DARK_WARN_CONTAINER)
    val danger = c(Theme.LIGHT_DANGER, Theme.DARK_DANGER)
    val dangerContainer = c(Theme.LIGHT_DANGER_CONTAINER, Theme.DARK_DANGER_CONTAINER)
    val outline = c(Theme.LIGHT_OUTLINE, Theme.DARK_OUTLINE)
    val divider = c(Theme.LIGHT_DIVIDER, Theme.DARK_DIVIDER)
    val markTile = c(Theme.LIGHT_MARK_TILE, Theme.DARK_MARK_TILE)

    /** Ripple / pressed overlay (decorative, not a text background). */
    val ripple: Int get() = (if (dark) 0x33FFFFFF else 0x1F0B3B3B)
    /** Ripple on filled accent buttons. */
    val rippleOnAccent: Int get() = (if (dark) 0x33000000 else 0x40FFFFFF)

    /** Dialog themes that match the resolved palette even when the user forces light/dark. */
    val dialogTheme: Int get() =
        if (dark) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
}
