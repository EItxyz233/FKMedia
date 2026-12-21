package fkmedia.coloros.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import fkmedia.coloros.Config
import fkmedia.coloros.Logs
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.OverlayDropdownPreference
import io.github.suqi8.coui.kmp.preference.PreferenceCategory
import io.github.suqi8.coui.kmp.preference.SwitchPreference

/**
 * FKMedia 设置页（首页）：功能开关 + 日志等级 + 关于入口。
 */
@Composable
fun SettingsPage(onOpenAbout: () -> Unit) {
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(Config.enabled(ctx)) }
    var ctrlCenter by remember { mutableStateOf(Config.ctrlCenter(ctx)) }
    var xiaobu by remember { mutableStateOf(Config.xiaobu(ctx)) }
    var debug by remember { mutableStateOf(Config.debug(ctx)) }

    CouiPage(title = "FKMedia") {
        item(key = "feature") {
            PreferenceCategory(title = "功能")
            Card(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                CardListGroup {
                    item {
                        SwitchPreference(
                            title = "总开关",
                            summary = "关闭后本模块所有功能停用",
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                Config.putBool(ctx, Config.K_ENABLE, it)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "控制中心唤醒",
                            summary = "无后台时，媒体中心按播放可拉起并续播",
                            checked = ctrlCenter,
                            onCheckedChange = {
                                ctrlCenter = it
                                Config.putBool(ctx, Config.K_CTRL_CENTER, it)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "小布助手",
                            summary = "允许小布语音控制 播放/暂停/上一首/下一首",
                            checked = xiaobu,
                            onCheckedChange = {
                                xiaobu = it
                                Config.putBool(ctx, Config.K_XIAOBU, it)
                            },
                        )
                    }
                }
            }
        }
        item(key = "log") {
            PreferenceCategory(title = "日志")
            Card(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                CardListGroup {
                    item {
                        OverlayDropdownPreference(
                            title = "日志等级",
                            summary = "普通只记关键事件；调试输出详细日志",
                            items = listOf("普通", "调试"),
                            selectedIndex = if (debug) 1 else 0,
                            onSelectedIndexChange = {
                                debug = it == 1
                                Config.putBool(ctx, Config.K_DEBUG, debug)
                                Logs.refresh(ctx)
                            },
                        )
                    }
                }
            }
        }
        item(key = "about") {
            Card(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                CardListGroup {
                    item { ArrowPreference(title = "关于", onClick = onOpenAbout) }
                }
            }
        }
    }
}
