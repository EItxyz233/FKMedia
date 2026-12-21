package fkmedia.coloros.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.preference.PreferenceCategory

/**
 * 关于页（二级页，带返回）。
 */
@Composable
fun AboutPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val version = remember {
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        } catch (t: Throwable) {
            ""
        }
    }

    CouiPage(title = "关于", onBack = onBack) {
        item(key = "about") {
            PreferenceCategory(title = "关于")
            Card(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                CardListGroup {
                    item { BasicComponent(title = "作者", summary = "Eltxyz") }
                    item { BasicComponent(title = "引用", summary = "COUI") }
                    item { BasicComponent(title = "版本", summary = version) }
                }
            }
        }
    }
}
