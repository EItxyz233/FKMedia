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
            hookOplusAppStartup(mod);
            Logs.i(TAG, "system hooks installed on " + svc.getName()
                    + " (" + handles.size() + ")");
        } catch (Throwable t) {
            Logs.e(TAG, "system hook failed: " + t);
        }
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
                return (android.media.session.MediaController) c;
            }
            // 2) 遍历：先找包名匹配的
            android.media.session.MediaController playing = null;
            for (Object v : map.values()) {
                if (!(v instanceof android.media.session.MediaController)) continue;
                android.media.session.MediaController mc =
                        (android.media.session.MediaController) v;
                if (Transport.PKG.equals(mc.getPackageName())) return mc;
                try {
                    android.media.session.PlaybackState ps = mc.getPlaybackState();
                    if (ps != null && ps.getState() == android.media.session.PlaybackState.STATE_PLAYING) {
                        playing = mc;
                    }
                } catch (Throwable ignored) { }
            }
            return playing;
        } catch (Throwable ignored) { }
        return null;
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
                        String cmd = intent != null ? intent.getStringExtra(Transport.EXTRA_CMD) : null;
                        if (cmd == null) return;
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
                            default: return;
                        }
                        Logs.i(TAG, "CTRL " + cmd + " -> " + mc.getPackageName());
                    } catch (Throwable t) {
                        Logs.w(TAG, "CTRL failed: " + t);
                    }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter(Transport.ACTION_CTRL);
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
     * CTRL 广播的发送方校验：能拿到发送包名时，只接受目标播放器 / 小布；
     * 拿不到发送方信息（system context 注册的接收器可能拿不到）时放行，保持兼容。
     */
    private static boolean isTrustedSender(android.content.BroadcastReceiver recv) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 34) return true;
            String pkg = recv.getSentFromPackage();
            if (pkg == null) return true;
            return Transport.PKG.equals(pkg) || XposedEntry.XIAOBU.equals(pkg);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 控制中心唤醒开关（Settings.Secure.fkmedia_ctrl_center / 总开关）。 */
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
                if (containsPkg(list)) return r;
                try {
                    Object info = newPlayerInfo();
                    if (info != null) list.add(info);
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

    /** ColorOS 自启管理会拦我们的 startService；对外入口 shouldPreventStartService 对私有 action 返回 false */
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
