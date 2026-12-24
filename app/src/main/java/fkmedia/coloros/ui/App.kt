package fkmedia.coloros.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.suqi8.coui.kmp.nav.core.NavDisplay
import io.github.suqi8.coui.kmp.nav.core.NavDisplayEffects
import io.github.suqi8.coui.kmp.nav.core.NavKey
import io.github.suqi8.coui.kmp.nav.core.rememberNavBackStack
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.ColorSchemeMode
import io.github.suqi8.coui.kmp.theme.ThemeController
import kotlinx.serialization.Serializable

/** 页面：设置（首页）、关于（二级页）。 */
@Serializable
sealed interface Route : NavKey {
    @Serializable
    data object Settings : Route

    @Serializable
    data object About : Route
}

/** 深色模式跟随系统（同时写进窗口的 uiMode，保证窗口背景 #1F1F1F 而不是白底）。 */
@Composable
fun App() {
    val darkMode = isSystemInDarkTheme()
    val controller = remember(darkMode) {
        ThemeController(ColorSchemeMode.System, isDark = darkMode)
    }
    val backStack = rememberNavBackStack<Route>(Route.Settings)

    COUITheme(controller = controller) {
        Box(modifier = Modifier.fillMaxSize()) {
            NavDisplay(
                backStack = backStack,
                modifier = Modifier.fillMaxSize(),
                onBack = { backStack.removeLastOrNull() },
                effects = NavDisplayEffects(
                    enableCornerClip = true,
                    cornerClipRadius = Dp.Unspecified, // 跟随系统屏幕圆角
                ),
            ) {
                entry<Route.Settings> { SettingsPage(onOpenAbout = { backStack.add(Route.About) }) }
                entry<Route.About> { AboutPage(onBack = { backStack.removeLastOrNull() }) }
            }
        }
    }
}
