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
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.example.feature.remotes.RemotesScreen
import com.example.feature.remotes.RemotesViewModel
import com.example.feature.servers.ServersScreen
import com.example.feature.servers.ServersViewModel
import com.example.feature.settings.SettingsScreen
import com.example.feature.status.StatusScreen
import com.example.feature.transfers.TransfersScreen
import com.example.feature.transfers.TransfersViewModel
import com.example.navigation.KiwaRoutes

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as KiwaSyncApplication).container
        val initialRoute = intent?.getStringExtra(EXTRA_OPEN_ROUTE)
        setContent {
            val mainViewModel: MainViewModel = viewModel(factory = MainViewModel.factory(container))
            val remotesViewModel: RemotesViewModel = viewModel(factory = RemotesViewModel.factory(container))
            val serversViewModel: ServersViewModel = viewModel(factory = ServersViewModel.factory(container))
            val transfersViewModel: TransfersViewModel = viewModel(factory = TransfersViewModel.factory(container))
            val mainState by mainViewModel.uiState.collectAsStateWithLifecycle()

            val systemDark = isSystemInDarkTheme()
            val resolvedDark = when (mainState.preferences.themeMode) {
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

            KiwaSyncTheme(themeMode = mainState.preferences.themeMode) {
                KiwaSyncRootShell(
                    mainState = mainState,
                    mainViewModel = mainViewModel,
                    remotesViewModel = remotesViewModel,
                    serversViewModel = serversViewModel,
                    transfersViewModel = transfersViewModel,
                    initialRoute = initialRoute,
                )
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_ROUTE = "kiwasync_open_route"
    }
}

@Composable
private fun KiwaSyncRootShell(
    mainState: MainUiState,
    mainViewModel: MainViewModel,
    remotesViewModel: RemotesViewModel,
    serversViewModel: ServersViewModel,
    transfersViewModel: TransfersViewModel,
    initialRoute: String? = null,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val p = KiwaTheme.palette

    val destinations = remember {
        listOf(
            KiwaNavDestination(KiwaRoutes.STATUS, "Estado", Icons.Outlined.Dashboard, Icons.Filled.Dashboard, "nav_tab_status"),
            KiwaNavDestination(KiwaRoutes.REMOTES, "Remotos", Icons.Outlined.CloudQueue, Icons.Filled.CloudQueue, "nav_tab_remotes"),
            KiwaNavDestination(KiwaRoutes.SERVERS, "Red", Icons.Outlined.Dns, Icons.Filled.Dns, "nav_tab_servers"),
            KiwaNavDestination(KiwaRoutes.TRANSFERS, "Traspasos", Icons.Outlined.SyncAlt, Icons.Filled.SyncAlt, "nav_tab_transfers"),
            KiwaNavDestination(KiwaRoutes.SETTINGS, "Ajustes", Icons.Outlined.Settings, Icons.Filled.Settings, "nav_tab_settings"),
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

    LaunchedEffect(initialRoute) {
        if (initialRoute != null && destinations.any { it.route == initialRoute }) {
            navigateToTab(initialRoute)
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
                        state = mainState,
                        onInitializeVault = mainViewModel::initializeOrVerifyVault,
                        onWipeTemp = mainViewModel::wipeInactiveTempFiles,
                        onProbeEngine = mainViewModel::probeOrInitializeEngine,
                        onOpenTransfers = { navigateToTab(KiwaRoutes.TRANSFERS) },
                        onOpenSettings = { navigateToTab(KiwaRoutes.SETTINGS) },
                    )
                }
                composable(KiwaRoutes.REMOTES) {
                    val remotesState by remotesViewModel.uiState.collectAsStateWithLifecycle()
                    RemotesScreen(state = remotesState, viewModel = remotesViewModel)
                }
                composable(KiwaRoutes.SERVERS) {
                    val serversState by serversViewModel.uiState.collectAsStateWithLifecycle()
                    ServersScreen(state = serversState, viewModel = serversViewModel)
                }
                composable(KiwaRoutes.TRANSFERS) {
                    val transfersState by transfersViewModel.uiState.collectAsStateWithLifecycle()
                    TransfersScreen(state = transfersState, viewModel = transfersViewModel)
                }
                composable(KiwaRoutes.SETTINGS) {
                    SettingsScreen(state = mainState, viewModel = mainViewModel)
                }
            }
        }
    }
}
