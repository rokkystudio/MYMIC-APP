package badfox.logic.mymic

import android.content.Context
import android.content.res.Configuration
import badfox.logic.neoui.NeoThemeMode
import badfox.logic.neoui.NeoTopBarView
import badfox.logic.neoui.NeoUiSettings

/**
 * Stores and applies the standard NeoUI theme and language preferences for MYMIC.
 */
class UiSettings(context: Context) {
    private val uiSettings = NeoUiSettings(
        context = context,
        preferencesName = PREFERENCES_NAME,
        defaultTheme = NeoThemeMode.DARK,
        defaultLanguageTag = null,
    )

    /**
     * Applies the saved theme and language to an activity configuration.
     */
    fun applyToConfiguration(configuration: Configuration) {
        uiSettings.applyToConfiguration(configuration)
    }

    /**
     * Applies the saved night mode to all AppCompat activities.
     */
    fun applyAppCompatNightMode() {
        uiSettings.applyAppCompatNightMode()
    }

    /**
     * Binds the standard NeoUI theme and language selectors to the saved preferences.
     */
    fun bindTopBarUi(topBar: NeoTopBarView, onChanged: () -> Unit) {
        uiSettings.bindTopBar(
            topBar = topBar,
            languageTags = listOf("en", "ru"),
            onChanged = onChanged,
        )
    }

    private companion object {
        const val PREFERENCES_NAME = "mymic_ui"
    }
}
