package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appName_isKiwaSync() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("KiwaSync", context.getString(R.string.app_name))
    }

    @Test
    fun mainFlow_showsEngineNotBundledAndSwitchesToSettingsThemeControls() {
        composeRule.waitForIdle()
        composeRule.onNodeWithText("KiwaSync").assertIsDisplayed()
        composeRule.onNodeWithText("AAR pendiente (Etapa 2)").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("theme_option_dark").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("theme_option_light").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("theme_option_system").assertIsDisplayed()
    }
}
