package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.core.ui.components.KiwaBottomNavBar
import com.example.core.ui.components.KiwaNavDestination
import com.example.core.ui.theme.KiwaSyncTheme
import com.example.core.ui.theme.KiwaTheme
import com.example.core.ui.theme.ThemeMode
import com.example.feature.common.EnginePendingScreen
import com.example.feature.settings.SettingsScreen
import com.example.feature.status.StatusScreen
import com.example.navigation.KiwaRoutes

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as KiwaSyncApplication).container
        setContent {
            val viewModel: MainViewModel = viewModel(factory = MainViewModel.factory(container))
            val state by viewModel.uiState.collectAsStateWithLifecycle()

            val systemDark = isSystemInDarkTheme()
            val resolvedDark = when (state.preferences.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            SideEffect {
                val transparent = Color.Transparent.toArgb()
                enableEdgeToEdge(
                    statusBarStyle = if (resolvedDark) {
                        SystemBarStyle.dark(transparent)
                    } else {
                        SystemBarStyle.light(transparent, transparent)
                    },
                    navigationBarStyle = if (resolvedDark) {
                        SystemBarStyle.dark(transparent)
                    } else {
                        SystemBarStyle.light(transparent, transparent)
                    },
                )
            }

            KiwaSyncTheme(themeMode = state.preferences.themeMode) {
                KiwaSyncRootShell(
                    state = state,
                    viewModel = viewModel,
                )
            }
        }
    }
}

@Composable
private fun KiwaSyncRootShell(
    state: MainUiState,
    viewModel: MainViewModel,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val p = KiwaTheme.palette

    val destinations = remember {
        listOf(
            KiwaNavDestination(
                route = KiwaRoutes.STATUS,
                label = "Estado",
                icon = Icons.Outlined.Dashboard,
                selectedIcon = Icons.Filled.Dashboard,
                testTag = "nav_tab_status",
            ),
            KiwaNavDestination(
                route = KiwaRoutes.REMOTES,
                label = "Remotos",
                icon = Icons.Outlined.CloudQueue,
                selectedIcon = Icons.Filled.CloudQueue,
                testTag = "nav_tab_remotes",
            ),
            KiwaNavDestination(
                route = KiwaRoutes.TRANSFERS,
                label = "Traspasos",
                icon = Icons.Outlined.SyncAlt,
                selectedIcon = Icons.Filled.SyncAlt,
                testTag = "nav_tab_transfers",
            ),
            KiwaNavDestination(
                route = KiwaRoutes.SETTINGS,
                label = "Ajustes",
                icon = Icons.Outlined.Settings,
                selectedIcon = Icons.Filled.Settings,
                testTag = "nav_tab_settings",
            ),
        )
    }

    val canvasBrush = remember(p.canvasTop, p.canvasBottom) {
        Brush.verticalGradient(listOf(p.canvasTop, p.canvasBottom))
    }

    val navigateToTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBrush),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            KiwaBottomNavBar(
                destinations = destinations,
                currentRoute = currentRoute,
                onNavigate = navigateToTab,
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding(),
        ) {
            NavHost(
                navController = navController,
                startDestination = KiwaRoutes.STATUS,
            ) {
                composable(KiwaRoutes.STATUS) {
                    StatusScreen(
                        state = state,
                        onInitializeVault = viewModel::initializeOrVerifyVault,
                        onWipeTemp = viewModel::wipeTempDirectory,
                        onProbeEngine = viewModel::probeOrInitializeEngine,
                        onOpenSettings = { navigateToTab(KiwaRoutes.SETTINGS) },
                    )
                }
                composable(KiwaRoutes.REMOTES) {
                    EnginePendingScreen(
                        title = "Administración de remotos",
                        stageLabel = "Disponible tras Etapa 2 y 3",
                        summary = "Esta sección se conectará a la API RC de rclone (config/providers y config/create) cuando librclone.aar esté enlazado, sin proveedores ficticios ni configuraciones simuladas.",
                        plannedCapabilities = listOf(
                            "Descubrimiento dinámico de todos los backends oficiales de rclone",
                            "Asistente de alta/edición con máquina de estados no interactiva",
                            "Flujos OAuth mediante Custom Tabs y almacenamiento cifrado en bóveda",
                            "Importación y exportación cifrada con PBKDF2 + AES-256-GCM",
                        ),
                        icon = Icons.Outlined.CloudQueue,
                        onReturnToStatus = { navigateToTab(KiwaRoutes.STATUS) },
                    )
                }
                composable(KiwaRoutes.TRANSFERS) {
                    EnginePendingScreen(
                        title = "Cola de transferencias y sincronización",
                        stageLabel = "Disponible tras Etapa 2 y 5",
                        summary = "KiwaSync ejecutará las transferencias reales en segundo plano mediante ForegroundService (dataSync), WorkManager y estadísticas en vivo de rclone (core/stats).",
                        plannedCapabilities = listOf(
                            "Copia, descarga y transferencia directa entre remotos",
                            "Progreso real, velocidad, cancelación (job/stop) y reintentos",
                            "Sincronización segura con vista previa previa (dry-run) anti-borrado",
                            "Historial persistente local en Room",
                        ),
                        icon = Icons.Outlined.SyncAlt,
                        onReturnToStatus = { navigateToTab(KiwaRoutes.STATUS) },
                    )
                }
                composable(KiwaRoutes.SETTINGS) {
                    SettingsScreen(
                        state = state,
                        onSelectTheme = viewModel::setThemeMode,
                        onToggleReduceMotion = viewModel::setReduceMotion,
                        onSelectConcurrency = viewModel::setMaxConcurrentTransfers,
                        onVerifyVault = viewModel::initializeOrVerifyVault,
                        onWipeTemp = viewModel::wipeTempDirectory,
                    )
                }
            }
        }
    }
}
