# FKMedia

ColorOS 媒体控制增强的 LSPosed 模块：让小布助手与控制中心能控制第三方播放器（当前默认目标为 MeiloX，`com.neoruaa.meilox`）。

## 功能

- **控制中心唤醒**：媒体中心在无后台会话时按播放，能拉起播放器并续播。
- **小布助手**：语音「下一首 / 暂停 / 播放 / 上一首」可控制播放器。
- **通用动作**：播放/暂停/切歌走 `MediaController.TransportControls`（与系统媒体键同一路径，对任意播放器通用）。
- **设置页 GUI**：总开关、控制中心唤醒、小布助手、日志等级（普通/调试），关于页。

## 环境

- OnePlus / OPPO 设备，ColorOS 17（Android 17 API 37），LSPosed（libxposed API 102）。
- 需要授予 `WRITE_SECURE_SETTINGS` 权限，否则设置写入无效：

```sh
adb shell pm grant FKMedia.coloros android.permission.WRITE_SECURE_SETTINGS
```

（Root 设备也可用 su 执行同样命令。）

## 作用域（LSPosed）

- `com.neoruaa.meilox`（目标播放器）
- `system`
- `com.heytap.speechassist`（小布助手）

## 构建

```sh
./gradlew assembleRelease
```

- 需要 JDK 21、Android SDK（compileSdk 37）。
- 依赖 COUI 2.3.0（`io.github.suqi8.coui.kmp:*`）与 `androidx.activity:activity-compose:1.13.0`。
- Release 未签名，请自行签名后再安装。

## 配置项（Settings.Secure）

| 键 | 说明 | 默认 |
| --- | --- | --- |
| `fkmedia_enable` | 总开关 | 1 |
| `fkmedia_ctrl_center` | 控制中心唤醒 | 1 |
| `fkmedia_xiaobu` | 小布助手 | 1 |
| `fkmedia_debug` | 调试日志（0 普通 / 1 调试） | 0 |

## 结构

```
app/src/main/java/fkmedia/coloros/
  XposedEntry.java    模块入口与播放器侧 hook（唤醒后起播）
  SystemHook.java      system_server 侧：媒体中心历史白名单 / 拉起 / CTRL 接收器
  XiaobuHook.java      小布助手（n80.b.m 控制器选择）代理控制器
  Transport.java       动作传输（CTRL 广播 / ACTION_RESUME）
  Config.java          Settings.Secure 配置读写
  Logs.java            日志（普通 / 调试两级）
  ui/                  Compose 设置页（COUI 17 风格，源自 COUI coui-app skill scaffold，Apache-2.0）
```

## 致谢

- [COUI](https://github.com/suqi8/coui)：ColorOS 17 风格的 Compose 组件库（UI 引用）。
- [libxposed](https://github.com/libxposed/api)：Xposed API。

## 许可

MIT
