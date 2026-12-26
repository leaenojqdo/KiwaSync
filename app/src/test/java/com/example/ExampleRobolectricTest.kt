package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
    fun mainFlow_navigatesAllFourRealTabsAndSwitchesThemeControls() {
        composeRule.waitForIdle()
        composeRule.onNodeWithText("KiwaSync").assertIsDisplayed()
        val hasAar = runCatching { Class.forName("org.rclone.gomobile.Gomobile") }.isSuccess
        val expectedBadge = if (hasAar) "Listo para iniciar" else "AAR no incluido"
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(expectedBadge))
        composeRule.onNodeWithText(expectedBadge).assertIsDisplayed()

        // Navigate to Remotes tab
        composeRule.onNodeWithTag("nav_tab_remotes").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remotos en la nube").assertIsDisplayed()

        // Navigate to Local Servers (Red) tab
        composeRule.onNodeWithTag("nav_tab_servers").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Compartir en red").assertIsDisplayed()
        composeRule.onNodeWithTag("servers_create_button").assertIsDisplayed()
        composeRule.onNodeWithTag("servers_create_dlna_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("server_dlna_friendly_name_input").assertExists()
        composeRule.onNodeWithTag("server_dlna_interval_input").assertExists()
        composeRule.onNodeWithText("Cancelar").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Protocolos preparados en arquitectura"))
        composeRule.onNodeWithText("FTP").assertExists()

        // Navigate to Transfers tab and verify the 3 separated operations
        composeRule.onNodeWithTag("nav_tab_transfers").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Elige claramente entre copiar, archivar con borrado verificado o sincronizar.").assertIsDisplayed()
        composeRule.onNodeWithText("A. Copiar a la nube").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("B. Archivar y liberar espacio"))
        composeRule.onNodeWithText("B. Archivar y liberar espacio").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("C. Sincronizar entre remotos"))
        composeRule.onNodeWithText("C. Sincronizar entre remotos").assertIsDisplayed()

        // Navigate to Settings tab and toggle themes + verify storage/cache and separated config/backup controls
        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("theme_option_dark").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("theme_option_light").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("theme_option_system").assertIsDisplayed()

        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Almacenamiento y caché"))
        composeRule.onNodeWithText("Almacenamiento y caché").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_clean_cache_now_button").assertExists()

        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Seguridad y bóveda cifrada"))
        composeRule.onNodeWithText("Importar configuración de rclone").assertExists()
        composeRule.onNodeWithText("Exportar configuración de rclone").assertExists()
        composeRule.onNodeWithText("Respaldo cifrado de KiwaSync").assertExists()

        // Return to Status tab
        composeRule.onNodeWithTag("nav_tab_status").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Resumen de cola y almacenamiento"))
        composeRule.onNodeWithText("Resumen de cola y almacenamiento").assertIsDisplayed()
    }
}
