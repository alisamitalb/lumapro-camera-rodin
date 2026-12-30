package com.lumapro.camera

import android.graphics.Color as AndroidColor
import android.hardware.SensorManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowCompat
import com.lumapro.camera.ui.LumaCameraScreen
import com.lumapro.camera.ui.LumaViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: LumaViewModel by viewModels()
    private var orientationListener: OrientationEventListener? = null
    private var lastQuantizedOrientation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Proper Android 15/16/17 edge-to-edge dark bars (all UI bars use statusBarsPadding/navigationBarsPadding!)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        // Smooth physical orientation tracking with hysteresis (rotates icons/labels without recreating Activity!)
        orientationListener = object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_UI) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when {
                    orientation >= 335 || orientation < 25 -> 0
                    orientation in 65..115 -> 90
                    orientation in 155..205 -> 180
                    orientation in 245..295 -> 270
                    else -> lastQuantizedOrientation
                }
                if (snapped != lastQuantizedOrientation) {
                    lastQuantizedOrientation = snapped
                    viewModel.onDeviceOrientationChanged(snapped)
                }
            }
        }

        setContent {
            val colors = darkColorScheme(
                primary = Color(0xFFFFD60A),
                onPrimary = Color.Black,
                background = Color.Black,
                surface = Color(0xFF141416),
                onBackground = Color.White,
                onSurface = Color.White,
            )
            MaterialTheme(colorScheme = colors) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    LumaCameraScreen(viewModel = viewModel)
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (viewModel.handleVolumeKey(isVolumeUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.takeIf { it.canDetectOrientation() }?.enable()
        viewModel.onAppResumed()
    }

    override fun onPause() {
        super.onPause()
        orientationListener?.disable()
        viewModel.onAppPaused()
    }
}
