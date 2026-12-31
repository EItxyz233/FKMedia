package fkmedia.coloros;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/** 各作用域共用入口。只在 MusicService 收到唤醒请求后短时等待队列，无常驻轮询。 */
public final class XposedEntry extends XposedModule {
    private static final String TAG = "FKMedia";
    static final String XIAOBU = "com.heytap.speechassist";
    static final String NEGSCREEN = "com.coloros.assistantscreen";
    static final String UMS = "com.oplus.pantanal.ums";
    static final String SYSTEM = "android";

    private static final int WAIT_MS = 10000;
    private static final int POLL_MS = 100;
    private static final int REPLAY_MS = 250;
    private static final int REPLAYS = 12;

    private final List<HookHandle> playerHooks = new ArrayList<HookHandle>();
    private final Set<Method> pauseHooks = new HashSet<Method>();
    private String scopePackage;
    private boolean retired;
    private ResumeTask pending;
    private long lastToken;
    private long lastStart = -1500L;

    // ---------- 生命周期 ----------

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        installSystem(sysContext(), param.getClassLoader());
    }

    private synchronized void installSystem(Context ctx, ClassLoader cl) {
        if (retired) return;
        Config.attach(this, ctx);
        Logs.init(this, ctx);
        // 由 SystemHook 管理实际安装状态；入口不能在找到系统服务之前就标记成功。
        try {
            SystemHook.install(this, cl);
        } catch (Throwable t) {
            Logs.e(TAG, "system hook failed: " + t);
            uninstallHooks();
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String pkg = packageName(param);
        if (pkg != null) installApp(pkg, appContext(), param.getClassLoader());
    }

    private synchronized void installApp(String pkg, Context ctx, ClassLoader cl) {
        if (retired || cl == null || scopePackage != null) return;
        if (!Transport.PKG.equals(pkg) && !XIAOBU.equals(pkg)
                && !NEGSCREEN.equals(pkg) && !UMS.equals(pkg)) return;
        Config.attach(this, ctx);
        scopePackage = pkg;
        Logs.init(this, ctx);
        try {
            if (Transport.PKG.equals(pkg)) hookService(cl);
            else if (XIAOBU.equals(pkg)) XiaobuHook.install(this, cl, playerHooks);
            else if (NEGSCREEN.equals(pkg)) NegScreenHook.install(this, cl, playerHooks);
            else UmsHook.install(this, cl, playerHooks);
        } catch (Throwable t) {
            Logs.e(TAG, "hook failed: " + t);
            // 半安装也要回滚，下一次回调才能重试。
            uninstallHooks();
        }
    }

    @Override
    public synchronized boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        uninstallHooks();
        retired = true;
        try { Config.detach(); } catch (Throwable t) { Logs.w(TAG, "config cleanup: " + t); }
        return true;
    }

    private void uninstallHooks() {
        cancelPending();
        try { SystemHook.uninstall(); } catch (Throwable t) { Logs.w(TAG, "system cleanup: " + t); }
        try { NegScreenHook.uninstall(); } catch (Throwable t) { Logs.w(TAG, "card cleanup: " + t); }
        try { XiaobuHook.uninstall(); } catch (Throwable t) { Logs.w(TAG, "assistant cleanup: " + t); }
        for (HookHandle h : playerHooks) unhook(h);
        playerHooks.clear();
        pauseHooks.clear();
        scopePackage = null;
    }

    private static void unhook(HookHandle handle) {
        try { handle.unhook(); } catch (Throwable ignored) { }
    }

    @Override
    public void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        // 也兼容尚未主动卸载句柄的旧版。先清旧钩子，再注册同 ID 的新钩子。
        try {
            for (HookHandle h : param.getOldHookHandles()) unhook(h);
        } catch (Throwable ignored) { }
        Context ctx = param.isSystemServer() ? sysContext() : appContext();
        if (ctx != null) {
            retired = false;
            if (param.isSystemServer()) installSystem(ctx, ctx.getClassLoader());
            else installApp(ctx.getPackageName(), ctx, ctx.getClassLoader());
        }
    }

    private static Context sysContext() {
        return activityThreadContext("getSystemContext");
    }

    private static Context appContext() {
        return activityThreadContext("getApplication");
    }

    private static Context activityThreadContext(String getter) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) return (Context) at.getMethod(getter).invoke(th);
        } catch (Throwable ignored) { }
        return null;
    }

    static boolean enabled(Context ctx) {
        return Config.enabled(ctx);
    }

    // ---------- 播放器侧 ----------

    private void hookService(ClassLoader cl) throws Throwable {
        Class<?> svc = Class.forName(Transport.SVC, false, cl);
        Method onStart = svc.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class);
        Method onDestroy = findMethod(svc, "onDestroy");
        if (onDestroy == null) throw new NoSuchMethodException("MusicService.onDestroy");
        onDestroy.setAccessible(true);
        playerHooks.add(hook(onDestroy).setExceptionMode(ExceptionMode.PROTECTIVE)
                .setId("fkmedia-onDestroy").intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        // onDestroy 可能继承自父类，只处理任务所属的实例。
                        synchronized (XposedEntry.this) {
                            if (pending != null && pending.service == chain.getThisObject()) cancelPending();
                        }
                        return chain.proceed();
                    }
                }));
        onStart.setAccessible(true);
        try { deoptimize(onStart); } catch (Throwable ignored) { }
        playerHooks.add(hook(onStart).setExceptionMode(ExceptionMode.PROTECTIVE)
                .setId("fkmedia-onStartCommand").intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        Intent intent = (Intent) chain.getArg(0);
                        Object service = chain.getThisObject();
                        Logs.i(TAG, "onStartCommand " + (intent == null ? null : intent.getAction()));
                        if (!(service instanceof Context) || intent == null
                                || !Transport.ACTION_RESUME.equals(intent.getAction())) return chain.proceed();
                        // media3 的 onStartCommand 必须在主线程上尽快跑到 super.onStartCommand 里
                        // 调用 startForeground：否则系统会以 "startForegroundService() did not then call
                        // Service.startForeground()" 判 ANR 并杀掉进程。
                        // 所以「先 chain.proceed()，做完宿主的事再 prepare()（只记任务/排调度）」。
                        boolean completed = false;
                        Object result = null;
                        try {
                            result = chain.proceed();
                            completed = true;
                        } finally {
                            try {
                                ResumeTask task = prepare((Context) service, intent);
                                if (task != null) {
                                    task.observePlayer();
                                    task.afterStart(completed);
                                }
                            } catch (Throwable t) {
                                Logs.d(TAG, "prepare resume: " + t);
                            }
                        }
                        return result;
                    }
                }));
        Logs.i(TAG, "hooked " + Transport.SVC + ".onStartCommand/onDestroy");
    }

    /** 先登记任务，再进宿主，避免漏掉 onStartCommand 期间的暂停或跨进程新动作。 */
    private synchronized ResumeTask prepare(Context service, Intent intent) {
        if (retired) return null;
        String origin = intent.getStringExtra(Transport.EXTRA_ORIGIN);
        if (origin == null) origin = Transport.SRC_CTRL;
        long requested = intent.getLongExtra(Transport.EXTRA_ACTION_AT, 0L);
        String state = Config.actionState(service);
        long token = Config.tokenOf(state);
        if (token <= 0L || (requested != 0L && requested != token)) {
            Logs.i(TAG, "resume rejected: token"); return null;
        }
        if (!origin.equals(Config.originOf(state))) {
            Logs.i(TAG, "resume rejected: origin " + origin + " vs " + Config.originOf(state)); return null;
        }
        if (!Config.allowed(service, origin)) {
            Logs.i(TAG, "resume rejected: disabled " + origin); return null;
        }
        long now = SystemClock.elapsedRealtime();
        // 同一请求重复投递不续期；不同序号的有效新动作立即替换旧任务。
        if (pending != null && pending.service == service && pending.token == token) return null;
        if (lastToken == token && (requested != 0L || now - lastStart < 1500L)) return null;
        Logs.refresh(service);
        cancelPending();
        pending = new ResumeTask(service, origin, token, now);
        lastToken = token;
        lastStart = now;
        return pending;
    }

    /** 在入口锁内同时失效身份、摘掉消息；已经出队的回调也无法再起播或续投。 */
    private void cancelPending() {
        ResumeTask task = pending;
        pending = null;
        if (task != null) task.handler.removeCallbacks(task);
    }

    /** 混淆版为 K(false)，未混淆版为 setPlayWhenReady(false) 或 pause()。 */
    private boolean hookPause(Method method, final boolean hasFlag) {
        if (method == null) return false;
        if (pauseHooks.contains(method)) return true;
        try {
            method.setAccessible(true);
            playerHooks.add(hook(method).setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("fkmedia-player-" + method.getName()).intercept(new Hooker() {
                        @Override
                        public Object intercept(Chain chain) throws Throwable {
                            if (!hasFlag || Boolean.FALSE.equals(chain.getArg(0))) {
                                synchronized (XposedEntry.this) {
                                    // 起播前（started=false）的 K(false) 是 MeiloX 冷启初始化的
                                    // playWhenReady=false，不是用户暂停；此时取消会让冷启任务
                                    // 刚建立就死掉，进程空等 40 秒被系统判 ANR。
                                    if (pending != null && pending.started
                                            && (pending.player == null
                                            || pending.player == chain.getThisObject())) cancelPending();
                                }
                            }
                            return chain.proceed();
                        }
                    }));
            pauseHooks.add(method);
            return true;
        } catch (Throwable t) {
            Logs.d(TAG, "hook " + method.getName() + " failed: " + t);
            return false;
        }
    }

    /** 一个请求只有一个 Runnable；等待和补播共用身份，计数与截止时间均为任务私有。 */
    private final class ResumeTask implements Runnable {
        final Context service;
        final String origin;
        final long token;
        final Handler handler = new Handler(Looper.getMainLooper());
        long deadline;
        Object player;
        Method play;
        boolean started;
        int remaining = REPLAYS;
        int readyStreak;

        ResumeTask(Context ctx, String source, long action, long now) {
            service = ctx;
            origin = source;
            token = action;
            deadline = now + WAIT_MS;
        }

        // 在入口锁内检查。即使主线程长时间卡住或设备休眠，也不补发过期操作。
        boolean current() {
            return !retired && pending == this && SystemClock.elapsedRealtime() < deadline;
        }

        /** 不等 s0() 为真：取到播放器就先装暂停检测。I0 在宿主初始化前可能暂不可用。 */
        Object observePlayer() {
            Object target;
            try { target = invokePlayer(service); } catch (Throwable ignored) { return null; }
            synchronized (XposedEntry.this) {
                if (!current() || target == null) return null;
                if (target != player) {
                    player = target;
                    Class<?> c = target.getClass();
                    Method k = findMethod(c, "K", boolean.class);
                    Method setter = findMethod(c, "setPlayWhenReady", boolean.class);
                    boolean kPause = hookPause(k, true);
                    boolean setterPause = hookPause(setter, true);
                    boolean explicitPause = hookPause(findMethod(c, "pause"), false);
                    // If no reliable pause detector could be installed, fail closed:
                    // do not auto-resume and risk overriding a user's pause/disable.
                    Method action = k != null && kPause ? k : (setter != null && setterPause ? setter : null);
                    play = (kPause || setterPause || explicitPause) ? action : null;
                    if (play != null) play.setAccessible(true);
                }
                return target;
            }
        }

        void afterStart(boolean completed) {
            synchronized (XposedEntry.this) {
                if (pending != this) return;
                if (completed && current()) {
                    try {
                        observePlayer();
                        if (current() && handler.post(this)) return;
                    } catch (Throwable t) {
                        Logs.d(TAG, "start resume: " + t);
                    }
                }
                if (pending == this) cancelPending();
            }
        }

        @Override
        public void run() {
            int delay = 0;
            try {
                synchronized (XposedEntry.this) {
                    if (!current()) return;
                }
                Object target = observePlayer();
                boolean ready = target != null && hasCurrentItem(target);
                if (started && remaining <= 8 && ready && isPlayWhenReady(target)) {
                    if (++readyStreak >= 3) return;
                } else {
                    readyStreak = 0;
                }
                // 查配置期间也允许其他线程取消。进锁后再确认身份和时限，才可写入。
                String state = Config.actionState(service);
                if (!Config.allowed(service, origin) || Config.tokenOf(state) != token
                        || !origin.equals(Config.originOf(state))) return;
                synchronized (XposedEntry.this) {
                    if (!current()) return;
                    if (!started && !ready) {
                        delay = POLL_MS;
                        return;
                    }
                    if (started) remaining--;
                    if (ready) {
                        if (play == null) return;
                        if (!started) {
                            // 仅首次起播时切换一次截止时间；留一拍调度余量，总时限仍为 13 秒。
                            deadline = Math.min(deadline + REPLAYS * REPLAY_MS,
                                    SystemClock.elapsedRealtime() + (REPLAYS + 1) * REPLAY_MS);
                            started = true;
                        }
                        play.invoke(target, true);
                    }
                    if (remaining > 0) delay = REPLAY_MS;
                }
            } catch (Throwable t) {
                Logs.d(TAG, "resume failed: " + t);
            } finally {
                synchronized (XposedEntry.this) {
                    if (pending == this && (delay == 0 || !current()
                            || !handler.postDelayed(this, delay))) cancelPending();
                }
            }
        }
    }

    private static boolean isPlayWhenReady(Object player) {
        try {
            Method m = findMethod(player.getClass(), "getPlayWhenReady");
            if (m == null) m = findMethod(player.getClass(), "i0");
            if (m == null) return false;
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(player));
        } catch (Throwable t) {
            return false;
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
            return false; // 初始化中暂不可读，不能当作队列已恢复。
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
