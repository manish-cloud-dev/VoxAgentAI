package com.voxagent.ai

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import com.voxagent.ai.ui.AgentStudioSheet
import com.voxagent.ai.ui.MainViewModel
import com.voxagent.ai.ui.VoiceHomeScreen

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(perms)

        setContent {
            val darkScheme = darkColorScheme(
                primary = Color(0xFF38BDF8),
                background = Color(0xFF0B0E14),
                surface = Color(0xFF131924)
            )
            MaterialTheme(colorScheme = darkScheme) {
                val vm: MainViewModel = viewModel()
                var showStudio by remember { mutableStateOf(false) }

                VoiceHomeScreen(
                    viewModel = vm,
                    onOpenStudio = { showStudio = true }
                )

                if (showStudio) {
                    AgentStudioSheet(
                        viewModel = vm,
                        onDismiss = { showStudio = false }
                    )
                }
            }
        }
    }
}
