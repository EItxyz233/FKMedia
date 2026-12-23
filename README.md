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
- `com.coloros.assistantscreen`（负一屏「超音乐」卡片：音源列表里显示 FKMedia，图标用「音乐」图标）

## 负一屏（超音乐卡片）

负一屏的超音乐卡片只认内置的 5 个音源（QQ音乐/网易云/酷狗/酷我/音乐），由 `r90.c.a` 写死。
本模块把 `FKMedia` 作为第 sid=99 的「合法音源」接进去：

- **音源列表**：hook `MusicSourceKt.getMusicSourceListFromPluginData` / `MusicDataManager.getMusicSourceList`，
  追加一个 `FKMedia` 音源（图标换成模块自己的应用图标）；`getActiveMusicSource` 只在你选中的源就是
  FKMedia 时才接管（选了别的源不会被强行切回）。
- **控制按钮**：hook `compose.f.e(sid)`，sid=99 时返回一个 `r90.b` 代理控制器，按原厂 `r90.b` 的语义映射：
  `next()`→下一首、`d()`→上一首、`pause()`→暂停、`g()`→播放/暂停切换、`b()`→爱心（走 MeiloX 的
  「喜欢这首歌」自定义动作）、`e()`/`h()`→请求播放信息。动作统一走 system_server 的 CTRL 广播
  （`MediaController.TransportControls`，与系统媒体键同一条路）。
- **播放信息/进度**：system_server 侧读 `MediaController` 的 metadata/state 后回 INFO 广播，负一屏侧
  构造 `MusicEvent`（PlaySongChanged / PlayStateChanged，事件码 0xa / 0xc）和
  `MusicDataResult$SongTime`（数据码 0x100）分发给原厂的 observer，进度条随之刷新；
  同时监听 `MediaController.Callback`，切歌/状态变化时立刻推（不用等负一屏的轮询）。
- **封面**：MeiloX 的 MediaMetadata 带 512x512 的封面 Bitmap。负一屏的封面加载器（`y90.c$a.call`）
  只会按 http(s) URL 用 OkHttp 下载，所以模块在负一屏进程内起了一个只监听 `127.0.0.1:48765` 的
  小 HTTP 服务提供封面 JPEG，把 `Song.coverUrl` 指向它；下载、缓存、解码、高斯模糊背景全部走原厂流程。
- **无会话唤醒**：滑进负一屏 / 切歌时若 MeiloX 没有会话，会「安静唤醒」——只把播放器进程拉起来建会话，
  不补播（暂停的歌不会被重新播起来）；只有点了按钮（CTRL 指令）才会真正起播。

已知限制：桌面「音乐聚合卡」小组件只在设备上装有白名单音乐 App（QQ/网易云/酷狗/酷我/音乐）时才会出现，
这个判定不在负一屏进程里（模块的作用域够不到），所以删掉这些 App 后小组件会消失。

## 更新日志

### 1.4.0（versionCode 5）

新增

- 负一屏「超音乐」卡片支持 FKMedia 音源（音源列表、切源、图标）。
- 卡片按钮：上一首 / 下一首 / 暂停-播放 / 爱心（MeiloX 自定义动作「喜欢这首歌」）。
- 卡片显示当前歌曲标题、歌手、进度条（`SongTime` 数据事件）并跟随播放状态刷新。
- 卡片封面：本地 127.0.0.1 封面服务提供 JPEG，原厂 OkHttp 下载 + 缓存 + 高斯模糊背景。
- 播放状态变化即时推送（`MediaController.Callback`），切歌/暂停不用再等轮询。
- 无会话时滑进负一屏会「安静唤醒」播放器进程建会话（不自动播放）；点按钮可正常唤醒起播。
- 负一屏作用域 `com.coloros.assistantscreen`。

修复

- 暂停时滑进负一屏会自动把音乐播起来（`REQ_INFO` 的唤醒改为安静唤醒，只在点按钮时起播）。
- 误触/暂停被补播：`player K(false)` 后停止补播（`reapplyPlay` 检测到用户动作立即停手）。
- 控制中心默认唤醒优先 MeiloX（历史列表把 MeiloX 移到首位）。
- 负一屏切换音源时，选了其他音源会被强行切回 FKMedia（`getActiveMusicSource` 只在选中 FKMedia 时接管）。
- 负一屏在切换音源后不刷新数据（`setSelectedMusicSource` 后主动拉一次播放信息；INFO 接收器常驻注册）。
- 事件分发跨 ClassLoader 调不通（改用反射 `invoke`）；事件码参数传错导致 UI 不更新。
- 热重载后 CTRL 接收器/服务实例丢失导致无响应（install 后延迟初始化 + 单例 `getInstance`）。
- 封面换歌后不刷新（封面文件按 URL 的 md5 区分）。

已知问题

- 桌面「音乐聚合卡」小组件依赖白名单音乐 App 是否安装，卸载后卡片会消失。
- 负一屏「超音乐」的歌曲列表（歌单）不显示（MeiloX 不提供歌单数据）。

## 构建

```sh
./gradlew assembleRelease
```

- 需要 JDK 21、Android SDK（compileSdk 37）。
- 依赖 COUI 2.3.0（`io.github.suqi8.coui.kmp:*`）与 `androidx.activity:activity-compose:1.13.0`。

### 签名

Release 包会读取仓库根目录的 `keystore.properties`（**不入库**，`keystore/` 与 `keystore.properties` 都已在 `.gitignore`）：

```properties
storeFile=keystore/fkmedia.keystore
storePassword=<store 密码>
keyAlias=hwh
keyPassword=<key 密码>
```

- 没有这个文件时（例如别人克隆仓库 / CI），release 仍会构建，只是输出未签名的包。
- 签名用的 keystore（`keystore/fkmedia.keystore`）与密码属于作者私钥，**不随仓库公开**，请自行保管；
  证书指纹（SHA-256）：`E2:FD:90:D1:B7:14:63:C0:12:A0:E0:DA:66:01:0E:78:40:76:B3:53:64:CF:76:18:64:60:C2:65:5D:B9:D3:18`。
- 发布版 APK 已用该密钥签名，可直接覆盖安装旧版本。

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
