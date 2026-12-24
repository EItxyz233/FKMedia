package fkmedia.coloros;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * 入口。三个作用域：
 *  - com.neoruaa.meilox：hook MusicService.onStartCommand，做「唤醒后起播」。
 *  - system：hook ColorOS 媒体中心"无会话时唤醒历史播放应用"的路径；
 *            以及 CTRL 接收器（用 MediaController.TransportControls 执行 play/pause/next/prev）。
 *  - com.heytap.speechassist：小布助手的音乐控制（XiaobuHook）。
 * 空闲时无常驻开销：不启动服务、不轮询、不持有 WakeLock。
 */
public final class XposedEntry extends XposedModule {
    private static final String TAG = "FKMedia";
    static final String XIAOBU = "com.heytap.speechassist";
    static final String NEGSCREEN = "com.coloros.assistantscreen";
    static final String UMS = "com.oplus.pantanal.ums";

    /** 等 MeiloX 的恢复协程把 PlaybackSnapshot 装回队列的最长时间 */
    private static final int WAIT_MS = 10000;

    private final List<HookHandle> playerHooks = new ArrayList<HookHandle>();
    private boolean systemHooked;

    // ---------- 生命周期 ----------

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        Config.attach(this);
        Logs.init(this, sysContext());
        if (systemHooked) return;
        systemHooked = true;
        SystemHook.install(this, param.getClassLoader());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String pkg = packageName(param);
        if (pkg == null) return;
        Config.attach(this);
        Logs.init(this, appContext());
        if (!playerHooks.isEmpty()) return;
        try {
            if (Transport.PKG.equals(pkg)) {
                hookService(param.getClassLoader());
            } else if (XIAOBU.equals(pkg)) {
                XiaobuHook.install(this, param.getClassLoader(), playerHooks);
            } else if (NEGSCREEN.equals(pkg)) {
                NegScreenHook.install(this, param.getClassLoader(), playerHooks);
            } else if (UMS.equals(pkg)) {
                UmsHook.install(this, param.getClassLoader(), playerHooks);
            }
        } catch (Throwable t) {
            Logs.e(TAG, "hook failed: " + t);
        }
    }

    @Override
    public boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        // 框架会接管旧一代的 HookHandle；这里只清自己的状态
        playerHooks.clear();
        SystemHook.uninstall();
        systemHooked = false;
        return true;
    }

    @Override
    public void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        if (param.isSystemServer()) {
            Config.attach(this);
            Logs.init(this, sysContext());
            if (!systemHooked) {
                systemHooked = true;
                SystemHook.install(this, systemClassLoader());
            }
            return;
        }
        String cur = currentPackage();
        Config.attach(this);
        Logs.init(this, appContext());
        if (Transport.PKG.equals(cur) || XIAOBU.equals(cur) || NEGSCREEN.equals(cur)
                || UMS.equals(cur)) {
            try {
                ClassLoader cl = appClassLoader();
                if (cl != null) {
                    if (Transport.PKG.equals(cur)) hookService(cl);
                    else if (XIAOBU.equals(cur)) XiaobuHook.install(this, cl, playerHooks);
                    else if (NEGSCREEN.equals(cur)) NegScreenHook.install(this, cl, playerHooks);
                    else UmsHook.install(this, cl, playerHooks);
                }
            } catch (Throwable t) {
                Logs.e(TAG, "hot reload hook failed: " + t);
            }
        }
    }

    /** ActivityThread 的 system context（system_server 里可用）。 */
    private static Context sysContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object ctx = at.getMethod("getSystemContext").invoke(th);
                if (ctx instanceof Context) return (Context) ctx;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 当前应用 context。 */
    private static Context appContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object app = at.getMethod("getApplication").invoke(th);
                if (app instanceof Context) return (Context) app;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static ClassLoader systemClassLoader() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object ctx = at.getMethod("getSystemContext").invoke(th);
                if (ctx instanceof android.content.Context) {
                    return ((android.content.Context) ctx).getClassLoader();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static ClassLoader appClassLoader() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object app = at.getMethod("getApplication").invoke(th);
                if (app instanceof android.content.Context) {
                    return ((android.content.Context) app).getClassLoader();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static String currentPackage() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object app = at.getMethod("getApplication").invoke(th);
                if (app instanceof android.content.Context) {
                    return ((android.content.Context) app).getPackageName();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    // ---------- 播放器侧 ----------

    private void hookService(ClassLoader cl) throws Throwable {
        Class<?> svc = Class.forName(Transport.SVC, false, cl);
        Method onStart = svc.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class);
        onStart.setAccessible(true);
        deoptimize(onStart);
        HookHandle h = hook(onStart)
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .setId("fkmedia-onStartCommand")
            .intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Intent intent = (Intent) chain.getArg(0);
                    String action = intent != null ? intent.getAction() : null;
                    Object svc0 = chain.getThisObject();
                    if (svc0 instanceof android.content.Context
                            && !enabled((android.content.Context) svc0)) {
                        return chain.proceed();
                    }
                    if (svc0 instanceof android.content.Context) Logs.refresh((android.content.Context) svc0);
                    if (Transport.ACTION_RESUME.equals(action)) {
                        // 必须让原 onStartCommand 继续执行：media3 的 MediaSessionService
                        // 要在 super.onStartCommand 里把 service 转成前台，否则 5 秒后被杀
                        Object ret = chain.proceed();
                        try {
                            scheduleAction(chain.getThisObject(), action);
                        } catch (Throwable t) {
                            Logs.e(TAG, "action failed: " + t);
                        }
                        return ret;
                    }
                    return chain.proceed();
                }
            });
        playerHooks.add(h);
        Logs.i(TAG, "hooked " + Transport.SVC + ".onStartCommand");
    }

    // ---------- 用户暂停检测（打断 reapplyPlay）----------

    private static volatile long sPauseHookAt;
    private static Class<?> sPauseHookedClass;

    /**
     * 用户暂停检测：MeiloX 的 player（media3 Player）里 pause() 被混淆成 K(false)（setPlayWhenReady(false)），
     * 所以 hook 它的 K(boolean)：
     *   - 参数 true  —— 是我们自己补播用的，忽略
     *   - 参数 false —— 用户按了暂停 / 停止，记时间，reapplyPlay 就停手
     * 如果能找到 pause() 方法也一起 hook（通用兼容）。
     */
    private void ensurePauseHook(Object player) {
        if (player == null) return;
        Class<?> c = player.getClass();
        if (sPauseHookedClass == c) return;
        boolean any = false;
        try {
            Method k = findMethod(c, "K", boolean.class);
            if (k != null) {
                k.setAccessible(true);
                playerHooks.add(hook(k).setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("fkmedia-player-K")
                        .intercept(new Hooker() {
                            @Override
                            public Object intercept(Chain chain) throws Throwable {
                                try {
                                    Object a0 = chain.getArg(0);
                                    if (Boolean.FALSE.equals(a0)) {
                                        sPauseHookAt = System.currentTimeMillis();
                                        Logs.d(TAG, "player K(false) observed");
                                    }
                                } catch (Throwable ignored) { }
                                return chain.proceed();
                            }
                        }));
                any = true;
            }
        } catch (Throwable t) {
            Logs.d(TAG, "hook player.K failed: " + t);
        }
        try {
            Method pause = findMethod(c, "pause");
            if (pause != null) {
                pause.setAccessible(true);
                playerHooks.add(hook(pause).setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("fkmedia-player-pause")
                        .intercept(new Hooker() {
                            @Override
                            public Object intercept(Chain chain) throws Throwable {
                                try {
                                    sPauseHookAt = System.currentTimeMillis();
                                    Logs.d(TAG, "player pause observed");
                                } catch (Throwable ignored) { }
                                return chain.proceed();
                            }
                        }));
                any = true;
            }
        } catch (Throwable t) {
            Logs.d(TAG, "hook player.pause failed: " + t);
        }
        if (any) {
            sPauseHookedClass = c;
            Logs.i(TAG, "hooked player pause-detection on " + c.getName());
        }
    }

    /** 是否在 startedAt 之后被用户暂停过（或以其他方式来自控制中心的操作）。 */
    private static boolean userPausedSince(long startedAt, Object svc) {
        if (sPauseHookAt > startedAt) return true;
        return svc instanceof Context && Config.actionAt((Context) svc) > startedAt;
    }

    /** 上一个 action 的登记时间（防重复：ColorOS 的 DOWN/UP 或连点会连发两次 ACTION_RESUME） */
    private long lastActionAt;
    private String lastAction;

    /** 总开关（各作用域调用）。 */
    static boolean enabled(android.content.Context ctx) {
        return Config.enabled(ctx);
    }

    /** 等队列恢复后执行动作。最多等 WAIT_MS 毫秒，每 100ms 重试一次。 */
    private void scheduleAction(final Object svc, final String action) {
        // 去重：1.5 秒内同一个 action 只处理一次
        long now = System.currentTimeMillis();
        if (action != null && action.equals(lastAction) && now - lastActionAt < 1500) {
            Logs.d(TAG, "skip dup " + action);
            return;
        }
        lastAction = action;
        lastActionAt = now;

        final Handler h = new Handler(Looper.getMainLooper());
        final long deadline = System.currentTimeMillis() + WAIT_MS;
        final long startedAt = System.currentTimeMillis();
        h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Object player = invokePlayer(svc);
                    if (player == null) {
                        if (System.currentTimeMillis() < deadline) h.postDelayed(this, 100);
                        return;
                    }
                    if (!hasCurrentItem(player)) {
                        if (System.currentTimeMillis() < deadline) {
                            h.postDelayed(this, 100);
                        } else {
                            Logs.d(TAG, "queue still empty, give up");
                        }
                        return;
                    }
                    // 走到这里的只剩 ACTION_RESUME（唤醒后起播）
                    ensurePauseHook(player);
                    invokeBool(player, "K", true);
                    // 恢复协程会把快照里的 playWhenReady 再覆盖一次（常为 false），
                    // 导致"封面出来但仍暂停"。持续补 K(true) 把它拉回来。
                    // 但用户一旦有操作（CTRL 广播 → markAction），立刻停手。
                    reapplyPlay(h, svc, 12, startedAt);
                    Logs.d(TAG, "action " + action);
                } catch (Throwable t) {
                    Logs.e(TAG, "action failed: " + t);
                }
            }
        });
    }

    /**
     * 持续补 K(true)：每 250ms 一次，共 n 次（覆盖恢复协程把 playWhenReady 写回 false）。
     * startedAt 之后若用户有动作（Config.actionAt > startedAt），立即停止补播。
     */
    private int playReadyStreak;

    private void reapplyPlay(final Handler h, final Object svc, final int n, final long startedAt) {
        if (n <= 0) return;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (userPausedSince(startedAt, svc)) {
                        Logs.d(TAG, "reapply stopped by user action");
                        return;
                    }
                    Object player = invokePlayer(svc);
                    if (player != null) {
                        // 恢复协程已经把我们补的 playWhenReady 保留下来了（真的在播）→ 不用再补。
                        // 保守：要连续 2 次为 true 且已经补过 1 秒（n <= 8）才停，防止恢复协程
                        // 在 250ms 之后再盖一次 playWhenReady=false。
                        if (n <= 8 && isPlayWhenReady(player)) {
                            if (playReadyStreak >= 2) {
                                Logs.d(TAG, "reapply: already playing, stop");
                                return;
                            }
                            playReadyStreak++;
                        } else {
                            playReadyStreak = 0;
                        }
                        invokeBool(player, "K", true);
                    }
                } catch (Throwable t) {
                    Logs.d(TAG, "reapply failed: " + t);
                }
                reapplyPlay(h, svc, n - 1, startedAt);
            }
        }, 250);
    }

    /** media3 Player.getPlayWhenReady()（个别版本可能被混淆，找不到就当 false 继续补）。 */
    private static boolean isPlayWhenReady(Object player) {
        try {
            Method m = findMethod(player.getClass(), "getPlayWhenReady");
            if (m == null) return false;
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(player));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void invokeBool(Object player, String name, boolean v) throws Exception {
        Method m = findMethod(player.getClass(), name, boolean.class);
        if (m != null) {
            m.setAccessible(true);
            m.invoke(player, v);
        }
    }

    private static Object invokePlayer(Object svc) throws Exception {
        Method m = findMethod(svc.getClass(), "I0");
        if (m == null) return null;
        m.setAccessible(true);
        return m.invoke(svc);
    }

    /** Li71.s0(): 队列是否有当前项（有则可直接播放）。 */
    private static boolean hasCurrentItem(Object player) {
        try {
            Method s0 = findMethod(player.getClass(), "s0");
            if (s0 == null) return true;
            s0.setAccessible(true);
            return Boolean.TRUE.equals(s0.invoke(player));
        } catch (Throwable t) {
            return true;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    private static String packageName(XposedModuleInterface.PackageReadyParam p) {
        try {
            return p.getApplicationInfo().packageName;
        } catch (Throwable t) {
            return null;
        }
    }
}
