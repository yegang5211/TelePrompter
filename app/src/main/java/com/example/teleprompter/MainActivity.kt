package com.example.teleprompter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.teleprompter.camera.CameraController
import com.example.teleprompter.data.ScriptStore
import com.example.teleprompter.data.SettingsStore
import com.example.teleprompter.ui.navigation.AppNav
import com.example.teleprompter.ui.record.RecordViewModel
import com.example.teleprompter.ui.theme.TelePrompterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TelePrompterTheme {
                val store = remember { ScriptStore(applicationContext) }
                val settingsStore = remember { SettingsStore(applicationContext) }
                val camera = remember { CameraController(applicationContext) }

                val factory = remember {
                    RecordViewModel.Factory(applicationContext, camera, settingsStore, store)
                }

                AppNav(
                    store = store,
                    settingsStore = settingsStore,
                    camera = camera,
                    recordVmFactory = factory
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
