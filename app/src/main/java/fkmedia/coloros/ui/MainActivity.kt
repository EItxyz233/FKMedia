package fkmedia.coloros.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import fkmedia.coloros.Config

/**
 * FKMedia 设置页（COUI / ColorOS 17 风格）。
 * 窗口与系统栏跟随系统深浅色：窗口底色也按深浅切换，避免动画/缝隙处露出白底。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val darkMode = isSystemInDarkTheme()
            DisposableEffect(darkMode) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkMode },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkMode },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                // 窗口底色跟随 COUI 页面背景：浅 #F0F1F2，深 #000000
                window.setBackgroundDrawable(
                    ColorDrawable(if (darkMode) 0xFF000000.toInt() else 0xFFF0F1F2.toInt())
                )
                onDispose {}
            }
            App()
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-publish when returning to the UI in case system_server was not ready earlier.
        Config.sendToSystem(this, Config.encode(this))
    }
}
