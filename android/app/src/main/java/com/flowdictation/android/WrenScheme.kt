package com.flowdictation.android

import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.annotation.StyleRes

/**
 * The colour schemes (design/2.2/colour/COLOUR.md). Each one is a theme overlay generated from
 * design/2.0.1/tokens.json (values/themes_schemes.xml) that remaps every ?attr/wren* role and the
 * Material 3 roles, so a scheme change is a theme change, not a restart. The list is in picker
 * order and the first entry is the default; generate_tokens.py --check keeps it equal to the source.
 * The default scheme is named after the product, so its name is Brand.NAME, never a literal.
 *
 * In every overlay colorPrimary is the scheme accent and colorOnPrimary is on-accent, so Material
 * widgets and views that use ?attr/colorPrimary follow the scheme too.
 */
object WrenScheme {
    data class Spec(val id: String, val name: String, @StyleRes val overlay: Int)

    val ALL: List<Spec> = listOf(
        Spec("wren", Brand.NAME, R.style.ThemeOverlay_Wren_Scheme_Wren),
        Spec("kingfisher", "Kingfisher", R.style.ThemeOverlay_Wren_Scheme_Kingfisher),
        Spec("ink", "Ink", R.style.ThemeOverlay_Wren_Scheme_Ink),
        Spec("linen", "Linen", R.style.ThemeOverlay_Wren_Scheme_Linen),
        Spec("indigo", "Indigo", R.style.ThemeOverlay_Wren_Scheme_Indigo),
        Spec("iris", "Iris", R.style.ThemeOverlay_Wren_Scheme_Iris),
        Spec("slate", "Slate", R.style.ThemeOverlay_Wren_Scheme_Slate),
        Spec("pine", "Pine", R.style.ThemeOverlay_Wren_Scheme_Pine),
    )

    val DEFAULT: String get() = ALL.first().id

    /** The scheme for an id; unknown or retired ids (for example "wallpaper") give the default. */
    fun spec(id: String?): Spec = ALL.firstOrNull { it.id == id } ?: ALL.first()

    fun resolve(id: String?): String = spec(id).id

    @StyleRes
    fun overlayFor(id: String?): Int = spec(id).overlay

    /** Applies a scheme to a context's theme. Activities call this before super.onCreate. */
    fun apply(context: Context, id: String?) {
        context.theme.applyStyle(overlayFor(id), true)
    }

    /**
     * Themes the application context (Theme.Flow plus the saved scheme). Android gives application
     * and service contexts the device default theme, which lacks the ?attr/wren* roles the styles
     * use; the bubble and the notification are built from that context. Called at startup
     * (FlowApplication) and again when the scheme changes.
     */
    fun applyToApplication(context: Context) {
        val app = context.applicationContext
        app.setTheme(R.style.Theme_Flow)
        apply(app, Prefs(app).colourScheme)
    }

    /**
     * A context themed with Theme.Flow.Base plus the saved scheme, for UI that has no activity:
     * the floating bubble, its caption, notifications, tiles. When the saved appearance is
     * explicitly Light or Dark the configuration's night mode is overridden too, so the colours
     * match the app's screens rather than the phone's setting.
     */
    fun themedContext(base: Context): Context {
        val prefs = Prefs(base)
        val night = when (prefs.themeMode) {
            Prefs.THEME_MODE_DARK -> Configuration.UI_MODE_NIGHT_YES
            Prefs.THEME_MODE_LIGHT -> Configuration.UI_MODE_NIGHT_NO
            else -> null
        }
        val configured = if (night == null) base else {
            val config = Configuration(base.resources.configuration)
            config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            base.createConfigurationContext(config)
        }
        return ContextThemeWrapper(configured, R.style.Theme_Flow_Base).also { apply(it, prefs.colourScheme) }
    }
}
