package fkmedia.coloros.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import fkmedia.coloros.Config
import fkmedia.coloros.Logs
import fkmedia.coloros.ScopeRestart
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.SnackbarHostState
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Refresh
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.OverlayDropdownPreference
import io.github.suqi8.coui.kmp.preference.PreferenceCategory
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * FKMedia 设置页（首页）：功能开关 + 日志等级 + 关于入口。
 */
@Composable
fun SettingsPage(onOpenAbout: () -> Unit) {
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(Config.enabled(ctx)) }
    var ctrlCenter by remember { mutableStateOf(Config.getBool(ctx, Config.K_CTRL_CENTER, true)) }
    var xiaobu by remember { mutableStateOf(Config.getBool(ctx, Config.K_XIAOBU, true)) }
    var negscreen by remember { mutableStateOf(Config.getBool(ctx, Config.K_NEGSCREEN, true)) }
    var cardVisible by remember { mutableStateOf(Config.getBool(ctx, Config.K_CARD_VISIBLE, true)) }
    var debug by remember { mutableStateOf(Config.debug(ctx)) }
    fun saved(key: String, wanted: Boolean, fallback: Boolean): Boolean {
        if (Config.putBool(ctx, key, wanted) && Config.storedBool(ctx, key, fallback) == wanted) {
            val sent = Config.sendToSystem(ctx, Config.encode(ctx))
            if (sent) return wanted
            // The local owner is already durably changed; don't present the old state as applied.
            android.widget.Toast.makeText(ctx, "设置已保存，等待系统进程就绪", android.widget.Toast.LENGTH_SHORT).show()
            return wanted
        }
        android.widget.Toast.makeText(ctx, "设置保存失败", android.widget.Toast.LENGTH_SHORT).show()
        return fallback
    }
    var showRestartDialog by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    CouiPage(
        title = "FKMedia",
        snackbarHostState = snackbar,
        actions = {
            IconButton(onClick = { showRestartDialog = true }) {
                Icon(
                    imageVector = COUIIcons.Refresh,
                    contentDescription = "重启作用域",
                    tint = COUITheme.colorScheme.labelPrimary,
                )
            }
        },
        overlays = {
            OverlayDialog(
                show = showRestartDialog,
                title = "是否重启作用域",
                onDismissRequest = { showRestartDialog = false },
            ) {
                DialogButtonBar(
                    negative = DialogButtonBarAction("取消", onClick = { showRestartDialog = false }),
                    positive = DialogButtonBarAction("确定", onClick = {
                        showRestartDialog = false
                        scope.launch(Dispatchers.IO) {
                            val res = ScopeRestart.restart()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                when (res) {
                                    is ScopeRestart.Result.Ok ->
                                        android.widget.Toast.makeText(ctx, "已发送停止请求，等待下次启动", android.widget.Toast.LENGTH_SHORT).show()
                                    is ScopeRestart.Result.NoSu ->
                                        android.widget.Toast.makeText(ctx, "无su权限", android.widget.Toast.LENGTH_SHORT).show()
                                    is ScopeRestart.Result.Failed ->
                                        android.widget.Toast.makeText(ctx, "重启失败：${res.reason}", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }),
                )
            }
        },
    ) {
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
                                enabled = saved(Config.K_ENABLE, it, enabled)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "控制中心唤醒",
                            summary = "无后台时，媒体中心按播放可拉起并续播",
                            checked = enabled && ctrlCenter,
                            enabled = enabled,
                            onCheckedChange = {
                                ctrlCenter = saved(Config.K_CTRL_CENTER, it, ctrlCenter)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "小布助手",
                            summary = "允许小布语音控制 播放/暂停/上一首/下一首",
                            checked = enabled && xiaobu,
                            enabled = enabled,
                            onCheckedChange = {
                                xiaobu = saved(Config.K_XIAOBU, it, xiaobu)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "负一屏超音乐",
                            summary = "把 FKMedia 接入负一屏「超音乐」卡片（音源、按钮、进度、封面）",
                            checked = enabled && negscreen,
                            enabled = enabled,
                            onCheckedChange = {
                                negscreen = saved(Config.K_NEGSCREEN, it, negscreen)
                            },
                        )
                    }
                    item {
                        SwitchPreference(
                            title = "音乐聚合卡",
                            summary = "删掉白名单音乐 App 后，桌面/负一屏的「音乐聚合卡」仍然显示",
                            checked = enabled && cardVisible,
                            enabled = enabled,
                            onCheckedChange = {
                                cardVisible = saved(Config.K_CARD_VISIBLE, it, cardVisible)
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
                            items = listOf("普通", "调试"),
                            selectedIndex = if (debug) 1 else 0,
                            onSelectedIndexChange = {
                                debug = saved(Config.K_DEBUG, it == 1, debug)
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
