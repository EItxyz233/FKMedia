package fkmedia.coloros;

import android.content.Context;
import android.content.Intent;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * system_server 侧：只针对 com.neoruaa.meilox。
 *
 * ColorOS 无会话时按媒体键的路径：
 *   OplusMediaControlService.sendEventNullControl(playerId)
 *     -> mPlayerIdToHistoryPkgMap 取 pkgName
 *     -> startHistoryMediaApp(pkgName, KeyEvent)
 *        -> startMediaAppByRecordIntent / startMediaAppByBroadcast
 * 它只认白名单包 + 旧版 MediaSession 记录的 media_button_receiver；
 * MeiloX 用 media3（MediaSession2Record），永远进不了那条通道。
 *
 * 只补三件事（都只对 com.neoruaa.meilox 生效）：
 *   1. isInHistoryPlayInfoWhiteList(meilox) -> true
 *   2. getHistoryMediaPlayerInfoList() 结果补一项并同步历史 map
 *   3. startHistoryMediaApp(meilox, key)  -> 直接拉起 MusicService
 *
 * 抗更新：类名优先直查、失败用 AIDL 桩锚点扫描；方法名优先、按签名兜底。
 * 任一步失败只记日志、绝不抛给系统。
 */
final class SystemHook {
    private static final String TAG = "FKMedia";
    private static final String CLS_DEFAULT = "com.android.server.media.OplusMediaControlService";
    private static final String ANCHOR_STUB = "com.oplus.media.IOplusMediaControlManager$Stub";
    private static final String INFO_CLASS = "com.oplus.media.OplusMediaPlayerInfo";
    /** ColorOS 后台启动拦截器（自启管理） */
    private static final String OPPO_ASU = "com.android.server.am.OplusAppStartupManager";

    private static final List<HookHandle> handles = new ArrayList<HookHandle>();
    /** system_server 里的广播接收器（收 MeiloX/小布 发的 CTRL 动作广播） */
    private static Object ctrlRecv;
    /** OplusMediaControlService 实例（hook 时抓到的 thisObject，用来拿 mPlayerIdToControllerMap） */
    private static Object svcInstance;

    private SystemHook() {}

    static void install(XposedEntry mod, ClassLoader sysCl) {
        sMod = mod;
        ctrlRegTried = false;
        try {
            Class<?> svc = findServiceClass(mod, sysCl);
            if (svc == null) {
                Logs.w(TAG, "service class not found, skip system hook");
                return;
            }
            hookWhiteList(mod, svc);
            hookHistoryList(mod, svc);
            hookStartMediaApp(mod, svc);
            hookPlaybackCommand(mod, svc);
            hookOplusAppStartup(mod);
            hookMediaPermission(mod, sysCl);
            Logs.i(TAG, "system hooks installed on " + svc.getName()
                    + " (" + handles.size() + ")");
            scheduleLateInit(svc);
        } catch (Throwable t) {
            Logs.e(TAG, "system hook failed: " + t);
        }
    }

        /**
     * 热重载（安装新版）后，system_server 里原有的 hook 状态被清掉（uninstall），
     * 但新 hook 要等到有方法被调到才会 catchSvc → ensureCtrlReceiver。
     * 如果那段时间没有播放活动，CTRL 接收器就一直没注册（REQ_INFO 没人回 → 负一屏拿不到数据）。
     * 这里在 install 后延迟初始化：直接找到 service 实例 + 注册 receiver。
     */
    private static void scheduleLateInit(final Class<?> svcClass) {
        try {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (svcInstance == null) svcInstance = findServiceInstance(svcClass);
                        ensureCtrlReceiver();
                        Logs.d(TAG, "late init: svc=" + (svcInstance != null)
                                + " ctrlRecv=" + (ctrlRecv != null));
                    } catch (Throwable t) {
                        Logs.w(TAG, "late init failed: " + t);
                    }
                }
            }, 1500);
        } catch (Throwable t) {
            Logs.w(TAG, "scheduleLateInit failed: " + t);
        }
    }

    /**
     * 找 OplusMediaControlService 实例。
     * 它不在 ServiceManager 里，也不在 ActivityThread.mServices 里：
     * 由 OplusSystemServerEx 创建并通过静态单例 sInstance 持有（getInstance(Context) 可取）。
     */
    private static Object findServiceInstance(Class<?> svcClass) {
        try {
            for (Field f : svcClass.getDeclaredFields()) {
                if (f.getType() == svcClass) {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v != null) return v;
                }
            }
            // 单例还没建：调 getInstance(Context)（OplusSystemServerEx 也是这么拿的）
            Context ctx = systemContext();
            if (ctx != null) {
                Method gi = svcClass.getDeclaredMethod("getInstance", Context.class);
                gi.setAccessible(true);
                Object v = gi.invoke(null, ctx);
                if (v != null) return v;
            }
        } catch (Throwable t) {
            Logs.d(TAG, "findServiceInstance(singleton) failed: " + t);
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th == null) return null;
            for (Field f : at.getDeclaredFields()) {
                if (!f.getName().contains("mServices")) continue;
                f.setAccessible(true);
                Object v = f.get(th);
                if (v instanceof java.util.Map) {
                    for (Object o : ((java.util.Map<?, ?>) v).values()) {
                        if (o == null) continue;
                        if (svcClass.isInstance(o)) return o;
                        // mServices 的值可能是服务本身，也可能是别的容器
                        for (Field ff : o.getClass().getDeclaredFields()) {
                            try {
                                ff.setAccessible(true);
                                Object x = ff.get(o);
                                if (svcClass.isInstance(x)) return x;
                            } catch (Throwable ignored) { }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Logs.d(TAG, "findServiceInstance failed: " + t);
        }
        return null;
    }

    static void uninstall() {
        ctrlRegTried = false;
        for (HookHandle h : handles) {
            try { h.unhook(); } catch (Throwable ignored) { }
        }
        handles.clear();
        try {
            if (ctrlRecv != null) {
                Context ctx = systemContext();
                if (ctx != null) ctx.unregisterReceiver((android.content.BroadcastReceiver) ctrlRecv);
            }
        } catch (Throwable ignored) { }
        ctrlRecv = null;
    }

    private static void catchSvc(Chain chain) {
        try {
            Object t = chain.getThisObject();
            if (t != null) svcInstance = t;
        } catch (Throwable ignored) { }
        ensureCtrlReceiver();
    }

    /**
     * 懒注册 CTRL 接收器：不能在 system_server 启动的模块安装阶段注册
     * （那时 ActivityManager 还没就绪 → registerReceiver 会 NPE，导致 system_server 崩/重启）。
     * 改为第一次 hook 被走到时再注册（此时系统早已就绪）。
     */
    private static XposedEntry sMod;
    private static boolean ctrlRegTried;

    private static void ensureCtrlReceiver() {
        if (ctrlRegTried) return;
        ctrlRegTried = true;
        XposedEntry m = sMod;
        if (m == null) { ctrlRegTried = false; return; }
        try {
            installCtrlReceiver(m);
        } catch (Throwable t) {
            ctrlRegTried = false;   // 允许下次再试
        }
    }

    /**
     * 找一个"当前可控制"的 MediaController。
     * 优先目标播放器（Transport.PKG）；找不到就取任意一个「正在播放」的
     * —— 这样换别的播放器也能用（通用）。
     * 返回 null = 没有任何可用 controller。
     */
    private static android.media.session.MediaController findController() {
        Object svc = svcInstance;
        if (svc == null) return null;
        try {
            Field f = svc.getClass().getDeclaredField("mPlayerIdToControllerMap");
            f.setAccessible(true);
            Object o = f.get(svc);
            if (!(o instanceof Map)) return null;
            Map<?, ?> map = (Map<?, ?>) o;
            // 1) 目标播放器（playerId = hashCode 字符串，ColorOS 的约定）
            Object c = map.get(String.valueOf(Transport.PKG.hashCode()));
            if (c instanceof android.media.session.MediaController) {
                android.media.session.MediaController mc = (android.media.session.MediaController) c;
                ensureControllerCallback(mc);
                return mc;
            }
            // 2) 遍历：只找包名匹配的（不要 fallback 到别的播放器，
            //    否则会误控到系统自带音乐）
            for (Object v : map.values()) {
                if (!(v instanceof android.media.session.MediaController)) continue;
                android.media.session.MediaController mc =
                        (android.media.session.MediaController) v;
                if (Transport.PKG.equals(mc.getPackageName())) {
                    ensureControllerCallback(mc);
                    return mc;
                }
            }
            return null;
        } catch (Throwable ignored) { }
        return null;
    }

    /** 已注册回调的 controller（避免重复 register；换歌/换 controller 时重新注册）。 */
    private static android.media.session.MediaController cbController;
    private static android.media.session.MediaController.Callback cbObject;

    /**
     * 监听 MediaController 的元数据/播放状态变化 → 立刻推一条 INFO 给负一屏。
     * 否则只有负一屏自己每 ~950ms 的 e() 来问才会更新（切歌要等几秒，还得重进负一屏）。
     * 这是标准 MediaSession 的 push 通道，OPPO 音乐等原厂音源在进程内也是同样的事件驱动。
     */
    private static void ensureControllerCallback(final android.media.session.MediaController mc) {
        try {
            if (mc == null || mc == cbController) return;
            android.media.session.MediaController old = cbController;
            if (old != null && cbObject != null) {
                try { old.unregisterCallback(cbObject); } catch (Throwable ignored) { }
            }
            android.media.session.MediaController.Callback cb =
                    new android.media.session.MediaController.Callback() {
                        @Override
                        public void onPlaybackStateChanged(android.media.session.PlaybackState st) {
                            pushInfoAsync();
                        }
                        @Override
                        public void onMetadataChanged(android.media.MediaMetadata md) {
                            pushInfoAsync();
                        }
                    };
            mc.registerCallback(cb, new android.os.Handler(android.os.Looper.getMainLooper()));
            cbController = mc;
            cbObject = cb;
            Logs.d(TAG, "controller callback registered -> " + mc.getPackageName());
        } catch (Throwable t) {
            Logs.d(TAG, "controller callback failed: " + t);
        }
    }

    /** 上一次已推给负一屏的 (state|title|artist)：只在这些真变了才推（进度刷新不推）。 */
    private static volatile String sPushedKey;

    private static void pushInfoAsync() {
        try {
            Context c = systemContext();
            if (c == null) return;
            // 息屏放歌时节流：media3 在播放中会每秒更新一次 PlaybackState（只有 position 变、state 不变）。
            // 这种情况不推 —— 负一屏可见时会自己按 REQ_INFO 轮询进度；只有换歌 / 播放状态变化才推。
            android.media.session.MediaController mc = findController();
            if (mc != null) {
                android.media.MediaMetadata m = mc.getMetadata();
                android.media.session.PlaybackState ps = mc.getPlaybackState();
                String key = (ps == null ? 0 : ps.getState())
                        + "|" + (m == null ? null : m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
                        + "|" + (m == null ? null : m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST));
                if (key.equals(sPushedKey)) return;
                sPushedKey = key;
            }
            sendPlayInfo(c, -1);
        } catch (Throwable ignored) { }
    }

    /** 没有 controller 时：拉起目标播放器的 service（ACTION_RESUME），它会恢复会话并起播。 */
    private static void wakeTarget() {
        try {
            Context ctx = systemContext();
            if (ctx == null) return;
            Intent i = new Intent(Transport.ACTION_RESUME);
            i.setClassName(Transport.PKG, Transport.SVC);
            long token = android.os.Binder.clearCallingIdentity();
            try {
                ctx.startForegroundService(i);
            } finally {
                android.os.Binder.restoreCallingIdentity(token);
            }
        } catch (Throwable t) { }
    }

    /**
     * 在 system_server 注册接收器：收 fkmedia.coloros.CTRL 广播（extra cmd=play|pause|next|prev），
     * 用 MediaController.TransportControls 执行 —— 和系统媒体键/控制中心同一条路。
     */
    private static void installCtrlReceiver(final XposedEntry mod) {
        try {
            Context ctx = systemContext();
            if (ctx == null) { Logs.w(TAG, "no system context, skip receiver"); return; }
            android.content.BroadcastReceiver recv = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    try {
                        Logs.refresh(c);
                        if (!XposedEntry.enabled(c)) return;
                        if (!isTrustedSender(this)) return;
                        if (intent != null && Transport.ACTION_REQ_INFO.equals(intent.getAction())) {
                            sendPlayInfo(c, intent.getIntExtra(Transport.EXTRA_TAG, 0),
                                    intent.getBooleanExtra(Transport.EXTRA_WANT_ART, false));
                            return;
                        }
                        String cmd = intent != null ? intent.getStringExtra(Transport.EXTRA_CMD) : null;
                        if (cmd == null) return;
                        // 记下用户动作时间：播放器侧 reapplyPlay 会据此停手，
                        // 避免「刚唤醒就点暂停」在 3 秒内被补回播放。
                        Config.markAction(c);
                        android.media.session.MediaController mc = findController();
                        if (mc == null) {
                            // 没有 session（播放器可能已被杀）→ 走唤醒：拉起目标 service 让它恢复+起播
                            Logs.i(TAG, "CTRL " + cmd + " : no controller -> wake");
                            wakeTarget();
                            return;
                        }
                        android.media.session.MediaController.TransportControls tc = mc.getTransportControls();
                        switch (cmd) {
                            case Transport.CMD_PLAY: tc.play(); break;
                            case Transport.CMD_PAUSE: tc.pause(); break;
                            case Transport.CMD_NEXT: tc.skipToNext(); break;
                            case Transport.CMD_PREV: tc.skipToPrevious(); break;
                            case Transport.CMD_TOGGLE: {
                                int st = mc.getPlaybackState() == null ? 0 : mc.getPlaybackState().getState();
                                if (st == android.media.session.PlaybackState.STATE_PLAYING) tc.pause();
                                else tc.play();
                                break;
                            }
                            case Transport.CMD_FAVOR: {
                                android.media.session.PlaybackState ps = mc.getPlaybackState();
                                if (ps == null) return;
                                java.util.List<android.media.session.PlaybackState.CustomAction> acts =
                                        ps.getCustomActions();
                                if (acts != null) {
                                    for (android.media.session.PlaybackState.CustomAction a : acts) {
                                        String n = String.valueOf(a.getName());
                                        String ac = String.valueOf(a.getAction());
                                        boolean hit = n.contains("\u559c\u6b22") || n.contains("\u6536\u85cf")
                                                || n.toLowerCase().contains("like")
                                                || n.toLowerCase().contains("favor")
                                                || ac.toLowerCase().contains("like")
                                                || ac.toLowerCase().contains("favor");
                                        Logs.d(TAG, "CTRL favor candidate name=" + n + " action=" + ac);
                                        if (hit) {
                                            tc.sendCustomAction(a, new android.os.Bundle());
                                            Logs.i(TAG, "CTRL favor -> " + n);
                                            return;
                                        }
                                    }
                                }
                                Logs.d(TAG, "CTRL favor: no custom action");
                                break;
                            }
                            default: return;
                        }
                        Logs.i(TAG, "CTRL " + cmd + " -> " + mc.getPackageName());
                    } catch (Throwable t) {
                        Logs.w(TAG, "CTRL failed: " + t);
                    }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter(Transport.ACTION_CTRL);
            f.addAction(Transport.ACTION_REQ_INFO);
            try {
                ctx.registerReceiver(recv, f, Context.RECEIVER_EXPORTED);
            } catch (Throwable t) {
                ctx.registerReceiver(recv, f);
            }
            ctrlRecv = recv;
            Logs.i(TAG, "ctrl receiver registered");
        } catch (Throwable t) {
            Logs.w(TAG, "ctrl receiver failed: " + t);
        }
    }


    /**
     * 上一次成功读到的播放信息快照：没会话时用它回一条「暂停态」的 INFO，
     * 让负一屏仍显示卡片（歌名/封面/播放键），用户点按钮才会走 CTRL 去唤醒。
     * 内存里一份；换歌时（title/artist 变了）才顺带写一份到 Settings.Secure
     * （system_server 写不需要权限）—— 这样 system_server 重启（模块热更新）后快照还在。
     * 不设过期：这就是“上一次播放的歌”，没会话时负一屏仍能显示它并让你点播放键唤醒。
     */
    private static volatile String sLastTitle, sLastArtist, sLastCover;
    private static volatile long sLastDur;
    private static final String SK_TITLE = "fkmedia_snap_title";
    private static final String SK_ARTIST = "fkmedia_snap_artist";
    private static final String SK_DUR = "fkmedia_snap_dur";
    private static final String SK_COVER = "fkmedia_snap_cover";

    private static boolean snapshotValid(Context c) {
        if (sLastTitle == null && sLastArtist == null) loadSnapshot(c);
        return sLastTitle != null || sLastArtist != null;
    }

    private static void loadSnapshot(Context c) {
        try {
            String t = android.provider.Settings.Secure.getString(c.getContentResolver(), SK_TITLE);
            String a = android.provider.Settings.Secure.getString(c.getContentResolver(), SK_ARTIST);
            if (t == null && a == null) return;
            sLastTitle = t;
            sLastArtist = a;
            sLastDur = android.provider.Settings.Secure.getLong(c.getContentResolver(), SK_DUR, 0L);
            sLastCover = android.provider.Settings.Secure.getString(c.getContentResolver(), SK_COVER);
        } catch (Throwable ignored) { }
    }

    /** 换歌时写一份快照（system_server 写 Settings.Secure 不需要额外权限）。 */
    private static void saveSnapshot(Context c, String title, String artist, long dur, String cover) {
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            android.provider.Settings.Secure.putString(cr, SK_TITLE, title);
            android.provider.Settings.Secure.putString(cr, SK_ARTIST, artist);
            android.provider.Settings.Secure.putLong(cr, SK_DUR, dur);
            android.provider.Settings.Secure.putString(cr, SK_COVER, cover);
        } catch (Throwable ignored) { }
    }

    /**
     * 负一屏要当前播放信息（REQ_INFO）时：用我们手里的 MediaController（通用 MediaSession 接口）
     * 读 metadata/state，回一条 INFO 广播（携带 tag 原样带回）。负一屏那边据此构造 MusicEvent。
     */
    /** 封面压缩缓存：同一首歌（title|artist）只压一次 JPEG，进度刷新不再重复压图/广播大包。 */
    private static volatile String sArtKey;
    private static volatile byte[] sArtBytes;

    private static void sendPlayInfo(Context c, int tag) {
        sendPlayInfo(c, tag, false);
    }

    /** wantArt=true：请求方没有封面缓存（负一屏进程刚重启等），这次强制带封面字节。 */
    private static void sendPlayInfo(Context c, int tag, boolean wantArt) {
        try {
            android.media.session.MediaController mc = findController();
            if (mc == null) {
                // 没 controller = 播放器没会话（被杀 / 暂停后撤了会话）。这里**不**唤醒
                // （REQ_INFO 是负一屏周期来问的，唤醒会把暂停的歌播起来）。
                // 但回一条「上次的快照 + 暂停态」：负一屏卡片仍有内容/播放键，
                // 用户点播放键 → 负一屏发 CTRL → CTRL 的 no-controller 分支才 wakeTarget。
                if (snapshotValid(c)) {
                    Intent out = new Intent(Transport.ACTION_INFO);
                    out.putExtra(Transport.EXTRA_TAG, tag);
                    out.putExtra(Transport.EXTRA_TITLE, sLastTitle);
                    out.putExtra(Transport.EXTRA_ARTIST, sLastArtist);
                    out.putExtra(Transport.EXTRA_DURATION, sLastDur);
                    out.putExtra(Transport.EXTRA_POSITION, 0L);
                    out.putExtra(Transport.EXTRA_STATE,
                            android.media.session.PlaybackState.STATE_PAUSED);
                    // 快照只带封面 URL（几十字节），不带 JPEG 字节 —— 负一屏按 URL 缓存过封面，
                    // 不用每次都再广播几十 KB 的图（省电）。
                    if (sLastCover != null) out.putExtra(Transport.EXTRA_COVER, sLastCover);
                    c.sendBroadcast(out);
                    Logs.d(TAG, "REQ_INFO: no controller -> cached snapshot (paused)");
                } else {
                    Logs.d(TAG, "REQ_INFO: no controller -> skip (no wake, no cache)");
                }
                return;
            }
            android.media.MediaMetadata m = mc.getMetadata();
            android.media.session.PlaybackState ps = mc.getPlaybackState();
            Intent out = new Intent(Transport.ACTION_INFO);
            out.putExtra(Transport.EXTRA_TAG, tag);
            // 只有元数据真的变了（换歌）才带封面字节；进度刷新只带 title/artist/duration/pos/state。
            boolean artChanged = false;
            String artKey = null;
            if (m != null) {
                String t0 = m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                String a0 = m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                out.putExtra(Transport.EXTRA_TITLE, t0);
                out.putExtra(Transport.EXTRA_ARTIST, a0);
                long dur0 = m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION);
                out.putExtra(Transport.EXTRA_DURATION, dur0);
                boolean changed = (t0 == null ? sLastTitle != null : !t0.equals(sLastTitle))
                        || (a0 == null ? sLastArtist != null : !a0.equals(sLastArtist));
                sLastTitle = t0;
                sLastArtist = a0;
                sLastDur = dur0;
                artKey = (t0 == null ? "" : t0) + "|" + (a0 == null ? "" : a0);
                artChanged = !artKey.equals(sArtKey) || wantArt;
                if (artChanged) {
                    android.graphics.Bitmap art = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART);
                    if (art == null) art = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
                    if (art == null) art = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                    Logs.d(TAG, "REQ_INFO art=" + (art != null ? art.getWidth() + "x" + art.getHeight() : "null")
                            + " keys=" + m.keySet());
                    sArtBytes = null;
                    if (art != null) {
                        try {
                            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                            art.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bo);
                            sArtBytes = bo.toByteArray();
                        } catch (Throwable t) {
                            Logs.d(TAG, "REQ_INFO art compress failed: " + t);
                        }
                    }
                    // 只有真的拿到封面才记 sArtKey：否则这首歌第一次带 metadata 时还没封面
                    // （如刚起播/元数据未加载完），以后也不会再重试 → 封面永远没了。
                    if (sArtBytes != null) sArtKey = artKey;
                }
                String cover = "fkmedia://cover/" + (t0 == null ? "" : t0) + "/" + (a0 == null ? "" : a0);
                out.putExtra(Transport.EXTRA_COVER, cover);
                sLastCover = cover;
                if (changed) saveSnapshot(c, t0, a0, dur0, cover);
            }
            if (artChanged && sArtBytes != null) {
                out.putExtra(Transport.EXTRA_ART, sArtBytes);
            }
            if (ps != null) {
                // PlaybackState.getPosition() 是上次更新时的位置，要按 updated/speed 推算当前进度
                long curPos = ps.getPosition();
                float sp = ps.getPlaybackSpeed();
                if (ps.getState() == android.media.session.PlaybackState.STATE_PLAYING && sp > 0f) {
                    long dt = System.currentTimeMillis() - ps.getLastPositionUpdateTime();
                    if (dt > 0 && dt < 60000) curPos += (long) (dt * sp);
                }
                out.putExtra(Transport.EXTRA_POSITION, curPos);
                out.putExtra(Transport.EXTRA_STATE, ps.getState());
            }
            c.sendBroadcast(out);
            Logs.d(TAG, "REQ_INFO -> INFO tag=" + tag + " pkg=" + mc.getPackageName()
                    + " art=" + (artChanged && sArtBytes != null ? sArtBytes.length : 0));
        } catch (Throwable t) {
            Logs.w(TAG, "REQ_INFO failed: " + t);
        }
    }

    /**
     * CTRL 广播的发送方校验：能拿到发送包名时，只接受目标播放器 / 小布；
     * 拿不到发送方信息（system context 注册的接收器可能拿不到）时放行，保持兼容。
     */
    private static boolean isTrustedSender(android.content.BroadcastReceiver recv) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 34) return true;
            String pkg = recv.getSentFromPackage();
            if (pkg == null) return true;
            return Transport.PKG.equals(pkg) || XposedEntry.XIAOBU.equals(pkg)
                    || XposedEntry.NEGSCREEN.equals(pkg);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 控制中心唤醒开关（SharedPreferences: ctrl_center / 总开关）。 */
    private static boolean ctrlCenterOn() {
        try {
            Context c = systemContext();
            return c != null && Config.ctrlCenter(c);
        } catch (Throwable t) {
            return true;
        }
    }

    // ---------- 类定位：多 ClassLoader 依次尝试 ----------

    private static List<ClassLoader> loaders() {
        List<ClassLoader> out = new ArrayList<ClassLoader>(6);
        out.add(null); // boot classloader
        // system_server 里加载 services.jar / oplus-services.jar 的 PathClassLoader
        try { out.add(Class.forName("android.app.ActivityThread").getClassLoader()); }
        catch (Throwable ignored) { }
        try { out.add(ClassLoader.getSystemClassLoader()); } catch (Throwable ignored) { }
        try { out.add(SystemHook.class.getClassLoader()); } catch (Throwable ignored) { }
        try { out.add(Thread.currentThread().getContextClassLoader()); } catch (Throwable ignored) { }
        return out;
    }

    private static ClassLoader preferred;

    private static Class<?> tryClass(String name) {
        List<ClassLoader> ls = new ArrayList<ClassLoader>(loaders());
        if (preferred != null) ls.add(0, preferred);
        for (ClassLoader cl : ls) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static Class<?> findServiceClass(XposedEntry mod, ClassLoader sysCl) {
        preferred = sysCl;
        Class<?> c = tryClass(CLS_DEFAULT);
        if (c != null) return c;
        // 锚点：IOplusMediaControlManager$Stub 的子类
        Class<?> stub = tryClass(ANCHOR_STUB);
        if (stub != null) {
            for (Class<?> cand : loadedClasses()) {
                if (stub.isAssignableFrom(cand) && cand != stub) return cand;
            }
        }
        return null;
    }

    /** 仅在类名被改时才会走到；读取 ClassLoader.class#classes 已加载列表 */
    @SuppressWarnings("unchecked")
    private static List<Class<?>> loadedClasses() {
        List<Class<?>> out = new ArrayList<Class<?>>();
        for (ClassLoader cl : loaders()) {
            if (cl == null) continue;
            try {
                Field f = ClassLoader.class.getDeclaredField("classes");
                f.setAccessible(true);
                Object v = f.get(cl);
                if (v instanceof List) {
                    for (Object o : (List<?>) v) {
                        if (o instanceof Class) out.add((Class<?>) o);
                    }
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    // ---------- 方法定位 ----------

    private static Method method(Class<?> cls, String name, Class<?>... types) {
        try {
            Method m = cls.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** void(String, KeyEvent) —— 类里唯一 */
    private static Method findStartMethod(Class<?> cls) {
        Method m = method(cls, "startHistoryMediaApp", String.class, android.view.KeyEvent.class);
        if (m != null) return m;
        for (Method c : cls.getDeclaredMethods()) {
            if (c.getReturnType() == void.class
                    && c.getParameterCount() == 2
                    && c.getParameterTypes()[0] == String.class
                    && c.getParameterTypes()[1] == android.view.KeyEvent.class) {
                c.setAccessible(true);
                return c;
            }
        }
        return null;
    }

    /** boolean(String) —— 排除黑名单方法 */
    private static Method findWhiteListMethod(Class<?> cls) {
        Method m = method(cls, "isInHistoryPlayInfoWhiteList", String.class);
        if (m != null) return m;
        for (Method c : cls.getDeclaredMethods()) {
            if (c.getReturnType() == boolean.class
                    && c.getParameterCount() == 1
                    && c.getParameterTypes()[0] == String.class
                    && !"isInMediaBlackList".equals(c.getName())) {
                c.setAccessible(true);
                return c;
            }
        }
        return null;
    }

    // ---------- 三个 hook ----------

    private static void hookWhiteList(final XposedEntry mod, Class<?> cls) {
        Method m = findWhiteListMethod(cls);
        if (m == null) { Logs.w(TAG, "whiteList method not found"); return; }
        handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
            @Override
            public Object intercept(Chain chain) throws Throwable {
                catchSvc(chain);
                if (!ctrlCenterOn()) return chain.proceed();
                if (Transport.PKG.equals(chain.getArg(0))) return Boolean.TRUE;
                return chain.proceed();
            }
        }));
    }

    private static void hookHistoryList(final XposedEntry mod, Class<?> cls) {
        Method m = method(cls, "getHistoryMediaPlayerInfoList");
        if (m == null) { Logs.w(TAG, "getHistoryMediaPlayerInfoList not found"); return; }
        handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
            @Override
            @SuppressWarnings("unchecked")
            public Object intercept(Chain chain) throws Throwable {
                catchSvc(chain);
                Object r = chain.proceed();
                if (!ctrlCenterOn()) return r;
                if (!(r instanceof List)) return r;
                List<Object> list = (List<Object>) r;
                try {
                    // 把目标播放器放到「历史播放」的第一位：控制中心默认只认列表第一个
                    // （原来排第一的是系统自带音乐，划掉后台后再点播放就会拉起它）。
                    if (containsPkg(list)) {
                        moveFirst(list);
                    } else {
                        Object info = newPlayerInfo();
                        if (info != null) list.add(0, info);
                    }
                    putHistoryMap(chain.getThisObject());
                } catch (Throwable t) {
                    Logs.w(TAG, "append history item failed: " + t);
                }
                return r;
            }
        }));
    }

    private static void hookStartMediaApp(final XposedEntry mod, Class<?> cls) {
        Method m = findStartMethod(cls);
        if (m == null) { Logs.w(TAG, "startHistoryMediaApp not found"); return; }
        handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
            @Override
            public Object intercept(Chain chain) throws Throwable {
                // ColorOS sendEventNullControl 对一次点击会连调两次：
                //   KeyEvent(DOWN, MEDIA_PLAY) 和 KeyEvent(UP, MEDIA_PLAY)
                // 两次都转发会让 MeiloX 收到两次 ACTION_RESUME → 并发两份
                // scheduleAction 轮询（以及 K(true) 两次）→ 表现为“要点两下”。
                // 只在 ACTION_DOWN 时处理，UP 忽略。
                Object ke = chain.getArg(1);
                if (ke instanceof android.view.KeyEvent
                        && ((android.view.KeyEvent) ke).getAction() == android.view.KeyEvent.ACTION_UP) {
                    return null;
                }
                catchSvc(chain);
                if (!ctrlCenterOn()) return chain.proceed();
                if (!Transport.PKG.equals(chain.getArg(0))) return chain.proceed();
                try {
                    // mPlayerIdToHistoryPkgMap 在 getHistoryMediaPlayerInfoList() 里会被 clear()；
                    // 若此刻被清掉则 pkgName 会是 null。这里兜底再补一次。
                    try { putHistoryMap(chain.getThisObject()); } catch (Throwable ignored) { }
                    Context ctx = systemContext();
                    if (ctx != null) {
                        Intent i = new Intent(Transport.ACTION_RESUME);
                        i.setClassName(Transport.PKG, Transport.SVC);
                        // system_server 里调 startService 必须清掉调用方身份，
                        // 否则 enforceCallingPackage 会因 uid 不匹配抛 SecurityException
                        long token = android.os.Binder.clearCallingIdentity();
                        try {
                            ctx.startForegroundService(i);
                        } finally {
                            android.os.Binder.restoreCallingIdentity(token);
                        }
                        Logs.i(TAG, "resume -> " + Transport.SVC);
                    }
                } catch (Throwable t) {
                    Logs.e(TAG, "resume failed: " + t);
                }
                return null;
            }
        }));
    }

    /**
     * 控制中心媒体面板的播放/暂停走 playbackCommandDataProc(int, MediaController)（1=play 2=pause ...）。
     * 在这里 markAction：用户按了暂停/切歌等，播放器侧 reapplyPlay 就会立刻停手，
     * 避免「刚唤醒就点暂停」在 3 秒内被补回播放（误触）。
     */
    private static void hookPlaybackCommand(final XposedEntry mod, Class<?> cls) {
        Method m = null;
        for (Method c : cls.getDeclaredMethods()) {
            if ("playbackCommandDataProc".equals(c.getName()) && c.getParameterCount() == 2
                    && c.getParameterTypes()[0] == int.class) {
                m = c;
                break;
            }
        }
        if (m == null) { Logs.w(TAG, "playbackCommandDataProc not found"); return; }
        m.setAccessible(true);
        handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
            @Override
            public Object intercept(Chain chain) throws Throwable {
                try {
                    Logs.d(TAG, "playbackCommandDataProc cmd=" + chain.getArg(0));
                    Context c = systemContext();
                    if (c != null) Config.markAction(c);
                } catch (Throwable ignored) { }
                return chain.proceed();
            }
        }));
    }

    /** ColorOS 自启管理会拦我们的 startService；对外入口 shouldPreventStartService 对私有 action 返回 false */
    /**
     * 放行负一屏对 MediaSessionService 的读取权限（enforceMediaPermissions 会检查
     * MEDIA_CONTENT_CONTROL / NotificationListener，负一屏都没有 → 抛 SecurityException）。
     * 放行后负一屏自己的 getActiveSessions 就能拿到 MeiloX 的 MediaController（通用 MediaSession 接口）。
     */
    private static void hookMediaPermission(final XposedEntry mod, ClassLoader sysCl) {
        try {
            Class<?> cls = null;
            try {
                cls = Class.forName("com.android.server.media.MediaSessionService", false, sysCl);
            } catch (Throwable ignored) { }
            if (cls == null) cls = tryClass("com.android.server.media.MediaSessionService");
            if (cls == null) { Logs.w(TAG, "MediaSessionService not found"); return; }
            Method m = null;
            for (Method c : cls.getDeclaredMethods()) {
                if ("enforceMediaPermissions".equals(c.getName())
                        && c.getParameterCount() == 4
                        && c.getParameterTypes()[0] == String.class
                        && c.getParameterTypes()[1] == int.class
                        && c.getParameterTypes()[2] == int.class
                        && c.getParameterTypes()[3] == int.class) {
                    m = c;
                    break;
                }
            }
            if (m == null) { Logs.w(TAG, "enforceMediaPermissions not found"); return; }
            m.setAccessible(true);
            handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    try {
                        Object pkg = chain.getArg(0);
                        if (pkg instanceof String && XposedEntry.NEGSCREEN.equals(pkg)) {
                            Context c = systemContext();
                            if (c == null || Config.negscreen(c)) return null;   // 放行：负一屏读 MediaSession
                        }
                    } catch (Throwable ignored) { }
                    return chain.proceed();
                }
            }));
            Logs.i(TAG, "hooked MediaSessionService.enforceMediaPermissions (allow neg screen)");
        } catch (Throwable t) {
            Logs.w(TAG, "hook MediaSessionService failed: " + t);
        }
    }

    private static void hookOplusAppStartup(final XposedEntry mod) {
        Class<?> cls = tryClass(OPPO_ASU);
        if (cls == null) { Logs.w(TAG, "OplusAppStartupManager not found"); return; }
        int n = 0;
        for (final Method m : cls.getDeclaredMethods()) {
            if (!"shouldPreventStartService".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            int idx = -1;
            for (int i = 0; i < pt.length; i++) if (pt[i] == Intent.class) idx = i;
            if (idx < 0) continue;
            final int argIdx = idx;
            m.setAccessible(true);
            handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object arg = chain.getArg(argIdx);
                    if (arg instanceof Intent && Transport.ACTION_RESUME.equals(((Intent) arg).getAction())) {
                        return Boolean.FALSE;
                    }
                    return chain.proceed();
                }
            }));
            n++;
        }
        if (n == 0) Logs.w(TAG, "shouldPreventStartService not found");
    }

    // ---------- 工具 ----------

    /** 把目标包名的项挪到列表第一位（如果它已在别的位置）。 */
    @SuppressWarnings("unchecked")
    private static void moveFirst(List<Object> list) {
        for (int i = 1; i < list.size(); i++) {
            Object o = list.get(i);
            if (o == null) continue;
            try {
                Method g = o.getClass().getMethod("getPackageName");
                if (Transport.PKG.equals(g.invoke(o))) {
                    list.remove(i);
                    list.add(0, o);
                    return;
                }
            } catch (Throwable ignored) { }
        }
    }

    private static boolean containsPkg(List<?> list) {
        for (Object o : list) {
            if (o == null) continue;
            try {
                Method g = o.getClass().getMethod("getPackageName");
                if (Transport.PKG.equals(g.invoke(o))) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    private static Object newPlayerInfo() throws Exception {
        Class<?> c = tryClass(INFO_CLASS);
        if (c == null) return null;
        Constructor<?> ctor = c.getConstructor(String.class, int.class, String.class,
                String.class, int.class, android.media.session.MediaSession.Token.class);
        return ctor.newInstance("0", 0, String.valueOf(Transport.PKG.hashCode()), Transport.PKG, 1, null);
    }

    @SuppressWarnings("unchecked")
    private static void putHistoryMap(Object svc) throws Exception {
        Field f = svc.getClass().getDeclaredField("mPlayerIdToHistoryPkgMap");
        f.setAccessible(true);
        Object o = f.get(svc);
        if (o instanceof Map) {
            ((Map<Object, Object>) o).put(String.valueOf(Transport.PKG.hashCode()), Transport.PKG);
        }
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method cur = at.getDeclaredMethod("currentActivityThread");
            cur.setAccessible(true);
            Object th = cur.invoke(null);
            if (th == null) return null;
            Method gs = at.getDeclaredMethod("getSystemContext");
            gs.setAccessible(true);
            return (Context) gs.invoke(th);
        } catch (Throwable t) {
            return null;
        }
    }
}
