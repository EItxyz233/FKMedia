# FKMedia

ColorOS 媒体控制增强的 LSPosed 模块：让小布助手与控制中心能控制第三方播放器（当前默认目标为 MeiloX，`com.neoruaa.meilox`）。

## 功能

- **控制中心唤醒**：媒体中心在无后台会话时按播放，能拉起播放器并续播。
- **小布助手**：语音「下一首 / 暂停 / 播放 / 上一首」可控制播放器。
- **通用动作**：播放/暂停/切歌走 `MediaController.TransportControls`（与系统媒体键同一路径，对任意播放器通用）。
- **负一屏超音乐**：把 FKMedia 作为音源接入负一屏「超音乐」卡片（音源、按钮、进度、封面）。
- **音乐聚合卡**：让 UMS 认为白名单音乐 App 已安装，删了这些 App 后桌面/负一屏的「音乐聚合卡」仍然显示。
- **重启作用域**：设置页右上角按钮，确认后用 root 一键重启作用域内的应用（MeiloX、小布、负一屏、UMS）。
- **设置页 GUI**：总开关、控制中心唤醒、小布助手、负一屏超音乐、音乐聚合卡、日志等级（普通/调试），关于页。

## 环境

- OnePlus / OPPO 设备，ColorOS 17（Android 17 API 37），LSPosed（libxposed API 102）。
- 不需要额外权限：设置页的开关存在模块自己的 SharedPreferences 里，hook 侧通过 libxposed 的
  `XposedInterface.getRemotePreferences()` 读取（LSPosed 提供的跨进程配置通道）。
- 「重启作用域」需要设备已 root（KSU / Magisk 的 `su`）；没有 `su` 时点确定会提示「无su权限」。

## 作用域（LSPosed）

- `com.neoruaa.meilox`（目标播放器）
- `system`
- `com.heytap.speechassist`（小布助手）
- `com.coloros.assistantscreen`（负一屏「超音乐」卡片：音源列表里显示 FKMedia，图标用模块图标）
- `com.oplus.pantanal.ums`（卡片平台 UMS：「音乐聚合卡」的显示条件）

## 负一屏（超音乐卡片）

负一屏的超音乐卡片只认内置的 5 个音源（QQ音乐/网易云/酷狗/酷我/音乐），由 `r90.c.a` 写死。
本模块把 `FKMedia` 作为第 sid=99 的「合法音源」接进去：

- **音源列表**：hook `MusicSourceKt.getMusicSourceListFromPluginData` / `MusicDataManager.getMusicSourceList`，
  追加一个 `FKMedia` 音源（图标换成模块自己的应用图标）；`getActiveMusicSource` 只在你选中的源就是
  FKMedia 时才接管（选了别的源不会被强行切回）。开关关掉后会把 FKMedia 从缓存列表里移除。
- **控制按钮**：hook `compose.f.e(sid)`，sid=99 时返回一个 `r90.b` 代理控制器，按原厂 `r90.b` 的语义映射：
  `next()`→下一首、`d()`→上一首、`pause()`→暂停、`g()`→播放/暂停切换、`b()`→爱心（走 MeiloX 的
  「喜欢这首歌」自定义动作）、`e()`/`h()`→请求播放信息。动作统一走 system_server 的 CTRL 广播
  （`MediaController.TransportControls`，与系统媒体键同一条路）。
- **播放信息/进度**：system_server 侧读 `MediaController` 的 metadata/state 后回 INFO 广播，负一屏侧
  构造 `MusicEvent`（PlaySongChanged / PlayStateChanged，事件码 0xa / 0xc）和
  `MusicDataResult$SongTime`（数据码 0x100）分发给原厂的 observer，进度条随之刷新；
  同时监听 `MediaController.Callback`，切歌/状态变化时立刻推（不用等负一屏的轮询）。
  推送只在换歌或播放状态变化时发出，纯进度变化不推（负一屏可见时自己轮询），息屏放歌不额外广播。
- **封面**：MeiloX 的 MediaMetadata 带 512x512 的封面 Bitmap。负一屏的封面加载器（`y90.c$a.call`）
  只会按 http(s) URL 用 OkHttp 下载，所以模块在负一屏进程内起了一个只监听 `127.0.0.1:48765` 的
  小 HTTP 服务提供封面 JPEG，把 `Song.coverUrl` 指向它；下载、缓存、解码、高斯模糊背景全部走原厂流程。
  封面只在换歌时压缩一次，进度刷新不重复带图。
- **唤醒时机**：滑进负一屏（或切歌）时若 MeiloX 没有会话，不会唤醒它（暂停的歌不会被重新播起来）；
  只有点了卡片上的按钮（CTRL 指令）才会拉起播放器并起播。

桌面/负一屏的「音乐聚合卡」小组件原本只在设备上装有白名单音乐 App（QQ/网易云/酷狗/酷我/音乐）时才出现
（判定在卡片平台 UMS 的 `CloudCardConfig.appLimit`）。本模块在 UMS 进程里 hook `AppLimitUtil.d/e`，
让白名单里的 localApp 条件恒为真 —— 不改数据库，删掉这些 App 后卡片依然显示。

## 构建

```sh
./gradlew assembleRelease
```

- 需要 JDK 21、Android SDK（compileSdk 37）。
- 依赖 COUI 2.3.0（`io.github.suqi8.coui.kmp:*`）与 `androidx.activity:activity-compose:1.13.0`。

## 配置项（SharedPreferences `fkmedia_prefs`）

设置页写入模块的 SharedPreferences，hook 进程用 `XposedInterface.getRemotePreferences("fkmedia_prefs")` 读。

| 键 | 说明 | 默认 |
| --- | --- | --- |
| `enable` | 总开关 | true |
| `ctrl_center` | 控制中心唤醒 | true |
| `xiaobu` | 小布助手 | true |
| `negscreen` | 负一屏超音乐卡片 | true |
| `card_visible` | 音乐聚合卡（删白名单 App 也显示） | true |
| `debug` | 调试日志（false 普通 / true 调试） | false |

## 结构

```
app/src/main/java/fkmedia/coloros/
  XposedEntry.java    模块入口与播放器侧 hook（唤醒后起播）
  SystemHook.java      system_server 侧：媒体中心历史白名单 / 拉起 / CTRL 接收器
  XiaobuHook.java      小布助手（n80.b.m 控制器选择）代理控制器
  NegScreenHook.java   负一屏超音乐卡片（音源/按钮/进度/封面 HTTP）
  UmsHook.java         UMS 卡片平台（appLimit 里的 localApp 判定）
  ScopeRestart.kt      一键重启作用域（root）
  Transport.java       动作传输（CTRL 广播 / ACTION_RESUME）
  Config.java          SharedPreferences 配置读写
  Logs.java            日志（普通 / 调试两级）
  ui/                  Compose 设置页（COUI 17 风格，源自 COUI coui-app skill scaffold，Apache-2.0）
```

## 致谢

- [COUI](https://github.com/suqi8/coui)：ColorOS 17 风格的 Compose 组件库（UI 引用）。
- [libxposed](https://github.com/libxposed/api)：Xposed API。

## 许可

MIT
