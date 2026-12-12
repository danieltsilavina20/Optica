package com.example

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.example.camera.OpticaViewModel
import com.example.ui.OpticaCameraScreen
import com.example.ui.theme.OpticaTheme

class MainActivity : ComponentActivity() {

    private val viewModel: OpticaViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
            LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
                viewModel.onAppPaused()
            }
            OpticaTheme {
                OpticaCameraScreen(viewModel = viewModel)
            }
        }
    }
}
