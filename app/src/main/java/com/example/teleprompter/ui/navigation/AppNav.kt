package com.example.teleprompter.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoCall
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.teleprompter.camera.CameraController
import com.example.teleprompter.data.ScriptStore
import com.example.teleprompter.data.SettingsStore
import com.example.teleprompter.ui.editor.EditorScreen
import com.example.teleprompter.ui.home.HomeScreen
import com.example.teleprompter.ui.record.RecordScreen
import com.example.teleprompter.ui.record.RecordViewModel
import com.example.teleprompter.ui.settings.SettingsScreen
import com.example.teleprompter.ui.update.UpdateHost
import com.example.teleprompter.update.UpdateViewModel

sealed class Screen(val route: String, val label: String, val icon: ImageVector) {
    object Home : Screen("home", "文稿", Icons.Default.Home)
    object Record : Screen("record", "录制", Icons.Default.VideoCall)
    object Settings : Screen("settings", "设置", Icons.Default.Settings)
}

@Composable
fun AppNav(
    store: ScriptStore,
    settingsStore: SettingsStore,
    camera: CameraController,
    recordVmFactory: RecordViewModel.Factory
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val showBottomBar = currentRoute in listOf(Screen.Home.route, Screen.Settings.route)
    val updateViewModel: UpdateViewModel = viewModel()

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                if (showBottomBar) {
                    NavigationBar {
                        listOf(Screen.Home, Screen.Settings).forEach { screen ->
                            NavigationBarItem(
                                selected = currentRoute == screen.route,
                                onClick = { navController.navigate(screen.route) },
                                icon = { Icon(screen.icon, contentDescription = screen.label) },
                                label = { Text(screen.label) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            NavHost(
                navController = navController,
                startDestination = Screen.Home.route,
                modifier = Modifier.padding(padding)
            ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    store = store,
                    onEdit = { id -> navController.navigate("editor?id=${id ?: ""}") },
                    onRecord = { id -> navController.navigate("record?id=$id") }
                )
            }
            composable(
                "editor?id={id}",
                arguments = listOf(navArgument("id") {
                    type = NavType.StringType
                    defaultValue = ""
                })
            ) { entry ->
                EditorScreen(
                    store = store,
                    scriptId = entry.arguments?.getString("id")?.takeIf { it.isNotBlank() },
                    onDone = { navController.popBackStack() }
                )
            }
            composable(
                "record?id={id}",
                arguments = listOf(navArgument("id") {
                    type = NavType.StringType
                    defaultValue = ""
                })
            ) { entry ->
                val vm: RecordViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                    factory = recordVmFactory
                )
                RecordScreen(
                    scriptId = entry.arguments?.getString("id")?.takeIf { it.isNotBlank() },
                    camera = camera,
                    viewModel = vm,
                    onClose = { navController.popBackStack() }
                )
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    store = settingsStore,
                    onCheckUpdate = {
                        updateViewModel.checkForUpdates(force = true, notifyResult = true)
                    }
                )
            }
            }
        }
        UpdateHost(
            viewModel = updateViewModel,
            updatesAllowed = currentRoute?.startsWith("record") != true
        )
    }
}
