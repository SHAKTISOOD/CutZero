package com.cutzero.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.cutzero.app.ui.Bg
import com.cutzero.app.ui.CutZeroTheme
import com.cutzero.app.ui.EditorScreen
import com.cutzero.app.ui.ExportScreen
import com.cutzero.app.ui.HomeScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            CutZeroTheme {
                val nav = rememberNavController()
                NavHost(
                    navController = nav,
                    startDestination = "home",
                    modifier = Modifier.fillMaxSize().background(Bg),
                    enterTransition = { fadeIn() },
                    exitTransition = { fadeOut() },
                ) {
                    composable("home") { entry ->
                        HomeScreen(onOpen = { id -> if (entry.isActive) nav.navigate("editor/$id") })
                    }
                    composable("editor/{id}") { entry ->
                        val id = entry.arguments?.getString("id").orEmpty()
                        EditorScreen(
                            projectId = id,
                            onBack = { if (entry.isActive) nav.popBackStack() },
                            onExport = { if (entry.isActive) nav.navigate("export/$id") },
                        )
                    }
                    composable("export/{id}") { entry ->
                        ExportScreen(
                            projectId = entry.arguments?.getString("id").orEmpty(),
                            onClose = { if (entry.isActive) nav.popBackStack() },
                        )
                    }
                }
            }
        }
    }

    /** False while a screen is animating away, which stops double taps navigating twice. */
    private val NavBackStackEntry.isActive get() = lifecycle.currentState == Lifecycle.State.RESUMED
}
