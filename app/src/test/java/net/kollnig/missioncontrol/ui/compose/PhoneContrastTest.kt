package net.kollnig.missioncontrol.ui.compose

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import net.kollnig.missioncontrol.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PhoneContrastTest {
    @Test
    fun smallTextHasSufficientContrastOnItsSurface() {
        val app = RuntimeEnvironment.getApplication()
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val config = Configuration(app.resources.configuration)
            config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            val context = app.createConfigurationContext(config)
            fun checkContrast(text: Int, surface: Int) {
                val ratio = ColorUtils.calculateContrast(context.getColor(text), context.getColor(surface))
                assertTrue("${context.resources.getResourceEntryName(text)} on " +
                    "${context.resources.getResourceEntryName(surface)} in mode $mode has contrast $ratio", ratio >= 4.5)
            }
            checkContrast(R.color.colorRedOn, R.color.row_surface)
            checkContrast(R.color.colorRedOn, R.color.screen_background)
            checkContrast(R.color.colorRedOn, R.color.bottom_nav_background)
            checkContrast(R.color.colorAccent, R.color.row_surface)
            checkContrast(R.color.timeline_blocked, R.color.row_surface)
            checkContrast(R.color.timeline_allowed, R.color.row_surface)
            checkContrast(android.R.color.white, R.color.colorPrimary)
            checkContrast(R.color.m3_on_surface, R.color.row_surface)
            checkContrast(R.color.m3_on_surface_variant, R.color.row_surface)
            checkContrast(R.color.m3_on_surface_variant, R.color.screen_background)
            checkContrast(R.color.m3_on_secondary_container, R.color.m3_secondary_container)
            checkContrast(R.color.m3_on_secondary, R.color.colorAccent)
            for (theme in listOf(R.style.AppTheme, R.style.AppThemeRed)) {
                val themed = ContextThemeWrapper(context, theme)
                fun role(attribute: Int) = MaterialColors.getColor(themed, attribute, "theme role")
                val ratio = ColorUtils.calculateContrast(
                    role(com.google.android.material.R.attr.colorOnPrimary),
                    role(androidx.appcompat.R.attr.colorPrimary)
                )
                assertTrue("Button label in ${context.resources.getResourceEntryName(theme)} " +
                    "in mode $mode has contrast $ratio", ratio >= 4.5)
            }
        }
    }
}
