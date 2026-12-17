package com.jrees.wowcompanion

/**
 * THOR SCREEN FORK: THE START SCREENS IN THOR SCREEN'S OWN LOOK (the user, 2026-12-17: "revamp the UI so that it uses our styling and
 * not ds forevers"). On = the kit's pieces the start screens are made of ([UiKit] button, module, border, focus, the two typefaces) are
 * drawn as the Thor Screen page draws its own (pc/web/style.css: flat dark panes, a thin edge, round corners, gold headings, the
 * system's sans-serif), the theme is [ThemePresets.THOR], no game art is behind them ([LoadingScene]), and the rows and words that
 * belong to DS Forever alone are gone. Off (the default, the tests) = DS Forever's look, untouched.
 */
object ThorLook {
    @Volatile @JvmStatic var on = false

    /** the page's --ok: a check that passed */
    const val OK = 0xFF4FD06B.toInt()
    /** a button pressed (the page's button:active) */
    const val DOWN = 0xFF3A2F20.toInt()

    /** this device's corner for a box [h] px high: the page's 8 px corners at its size on the Thor's screens */
    fun corner(h: Float): Float = (h * 0.16f).coerceIn(8f, 18f)
}
