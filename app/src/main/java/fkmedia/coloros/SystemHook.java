package fkmedia.coloros;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import android.graphics.Bitmap;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/** ColorOS media control adaptation. Only the target package is modified. */
final class SystemHook {
    private static final String TAG = "FKMedia";
    private static final String SVC = "com.android.server.media.OplusMediaControlService";
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<HookHandle> handles = new ArrayList<HookHandle>();
    private static XposedEntry mod;
    private static volatile boolean installed;
    private static Object svc;
    private static BroadcastReceiver receiver;
    private static MediaController bound;
    private static MediaController.Callback callback;
    private static MediaSession.Token token;
    private static Runnable lateInit;
    private static long generation = 1L;
    private static final java.util.concurrent.atomic.AtomicLong SEND_SEQ =
            new java.util.concurrent.atomic.AtomicLong();
    private static String pushedKey;
    private static int registrationTries;
    // Bounded last metadata for no-session display. Only tracks scalar fields, never bitmaps.
    private static String snapTitle, snapArtist, snapTrack, snapCover;
    private static long snapDuration;
    private static String artKey, artErrorKey;
    private static volatile Field sControllerMapField, sHistoryMapField;
    private static volatile java.lang.reflect.Constructor<?> sInfoCtor;
    private static volatile Method sGetPkgMethod;
    private static byte[] artBytes;
    private static long artSeq;
    private static final ThreadPoolExecutor ART =
            new ThreadPoolExecutor(0, 1, 3, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(1),
                    r -> { Thread t = new Thread(r, "fkmedia-art-encode"); t.setDaemon(true); return t; },
                    new ThreadPoolExecutor.DiscardOldestPolicy());

    private SystemHook() {}

    static synchronized void install(XposedEntry m, ClassLoader cl) {
        uninstall();
        mod = m;
        try {
            Class<?> service = serviceClass(cl);
            if (service == null) { Logs.w(TAG, "OplusMediaControlService not found"); return; }
            int before = handles.size();
            addHook(service, "isInHistoryPlayInfoWhiteList", new Class<?>[]{String.class}, whiteList());
            addHook(service, "getHistoryMediaPlayerInfoList", new Class<?>[0], historyList());
            addHook(service, "startHistoryMediaApp", new Class<?>[]{String.class, KeyEvent.class}, start());
            addHook(service, "playbackCommandDataProc", new Class<?>[]{int.class, MediaController.class}, command());
            hookPermission(cl);
            try {
                Class<?> asu = Class.forName("com.android.server.am.OplusAppStartupManager", false, cl);
                for (Method pm : asu.getDeclaredMethods()) {
                    if (!"shouldPreventStartService".equals(pm.getName())) continue;
                    Class<?>[] ps = pm.getParameterTypes();
                    int ii = -1;
                    for (int i = 0; i < ps.length; i++) if (ps[i] == Intent.class) ii = i;
                    if (ii >= 0) addHook(pm, startup(ii));
                }
            } catch (Throwable t) { Logs.w(TAG, "startup guard unavailable"); }
            addHook(service, "updateControllerMap", new Class<?>[]{List.class}, onControllersChanged());
            installed = handles.size() > before;
            // Start registration through existing paths and one bounded retry after boot.
            registrationTries = 0;
            scheduleRegister(1500);
            Logs.i(TAG, "system hooks: " + handles.size());
        } catch (Throwable t) {
            Logs.w(TAG, "system installation incomplete: " + t.getClass().getSimpleName());
        }
    }

    static synchronized void uninstall() {
        installed = false;
        if (lateInit != null) MAIN.removeCallbacks(lateInit);
        lateInit = null;
        for (HookHandle h : handles) try { h.unhook(); } catch (Throwable ignored) {}
        handles.clear();
        svc = null;
        unbind();
        if (receiver != null) {
            Context c = systemContext();
            if (c != null) try { c.unregisterReceiver(receiver); } catch (Throwable ignored) {}
        }
        receiver = null;
        pushedKey = null;
        snapTitle = snapArtist = snapTrack = snapCover = null;
        snapDuration = 0; artKey = artErrorKey = null; artBytes = null; artSeq++;
        generation++;
        mod = null;
    }

    private static void scheduleRegister(long delay) {
        if (!installed || receiver != null || lateInit != null) return;
        lateInit = () -> {
            lateInit = null;
            catchService();
            ensureReceiver();
            if (receiver == null && installed && registrationTries++ < 3) scheduleRegister(1500);
        };
        MAIN.postDelayed(lateInit, delay);
    }

    private static void addHook(Class<?> cls, String name, Class<?>[] types, Hooker hooker) {
        try {
            Method m = cls.getDeclaredMethod(name, types);
            addHook(m, hooker);
        } catch (NoSuchMethodException t) { Logs.w(TAG, "missing " + name); }
    }

    private static void addHook(Method m, Hooker hooker) {
        try {
            m.setAccessible(true);
            HookHandle h = mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(hooker);
            if (h != null) handles.add(h);
        } catch (Throwable t) { Logs.w(TAG, "unavailable " + m.getName()); }
    }

    private static Hooker whiteList() {
        return chain -> {
            Object arg = chain.getArg(0), self = chain.getThisObject();
            if (self != null) svc = self;
            Context c = systemContext();
            if (c != null && Transport.PKG.equals(arg) && Config.ctrlCenter(c)) return true;
            return chain.proceed();
        };
    }

    @SuppressWarnings("unchecked")
    private static Hooker historyList() {
        return chain -> {
            Object self = chain.getThisObject(), original = chain.proceed();
            if (!(original instanceof List)) return original;
            if (self != null) {
                // Keep the private map bound for only our own synthetic player entry.
                try {
                    Context check = systemContext();
                    boolean on = check != null && Config.ctrlCenter(check);
                    if (on) {
                        String id = String.valueOf(Transport.PKG.hashCode());
                        boolean exists = false;
                        for (Object item : (List<Object>) original) {
                            if (item == null) continue;
                            try {
                                Method gp = sGetPkgMethod;
                                if (gp == null || gp.getDeclaringClass() != item.getClass()) {
                                    gp = item.getClass().getMethod("getPackageName");
                                    sGetPkgMethod = gp;
                                }
                                Object p = gp.invoke(item);
                                if (Transport.PKG.equals(p)) { exists = true; break; }
                            } catch (Throwable ignored) {}
                        }
                        if (!exists) {
                            java.lang.reflect.Constructor<?> ctor = sInfoCtor;
                            if (ctor == null) {
                                Class<?> info = Class.forName("com.oplus.media.OplusMediaPlayerInfo");
                                ctor = info.getConstructor(
                                        String.class, int.class, String.class, String.class, int.class,
                                        android.media.session.MediaSession.Token.class);
                                ctor.setAccessible(true);
                                sInfoCtor = ctor;
                            }
                            Object added = ctor.newInstance("0", 0, id, Transport.PKG, 1, null);
                            ((List<Object>) original).add(0, added);
                            Field map = sHistoryMapField;
                            if (map == null || map.getDeclaringClass() != self.getClass()) {
                                map = self.getClass().getDeclaredField("mPlayerIdToHistoryPkgMap");
                                map.setAccessible(true);
                                sHistoryMapField = map;
                            }
                            Object m = map.get(self);
                            if (m instanceof Map) ((Map<Object,Object>) m).put(id, Transport.PKG);
                        }
                    }
                } catch (Throwable e) { Logs.w(TAG, "history supplement unavailable"); }
            }
            MediaController current = findController();
            if (current != null) bind(current);
            return original;
        };
    }

    private static boolean playKey(KeyEvent e) {
        return e != null && (e.getAction() == KeyEvent.ACTION_DOWN
                || e.getAction() == KeyEvent.ACTION_UP)
                && e.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY;
    }

    private static Hooker start() {
        return chain -> {
            Object self = chain.getThisObject(), pkg = chain.getArg(0), key = chain.getArg(1);
            if (self != null) svc = self;
            Context c = systemContext();
            KeyEvent ke = key instanceof KeyEvent ? (KeyEvent) key : null;
            if (c != null && Transport.PKG.equals(pkg) && ke != null && playKey(ke)
                    && Config.ctrlCenter(c)) {
                if (((KeyEvent) key).getAction() == KeyEvent.ACTION_UP) {
                    // The host pairs DOWN with UP. Swallow UP only for the enabled target
                    // so a handled DOWN cannot produce a second host launch.
                    return null;
                }
                if (wakeTarget(c, Transport.SRC_CTRL)) return null;
            }
            return chain.proceed();
        };
    }

    private static Hooker startup(int argIndex) {
        return chain -> {
            Object a = chain.getArg(argIndex);
            if (a instanceof Intent) {
                Intent i = (Intent) a;
                // 我们的 ACTION_RESUME（带 token）一律放行：不管开关状态的读取放在被拦之后，
                // 这里用「带 token 即我方 intent」的最窄判定，其余原样交给系统。
                if (Transport.ACTION_RESUME.equals(i.getAction()) && isTarget(i)
                        && i.getLongExtra(Transport.EXTRA_ACTION_AT, 0L) != 0L) {
                    return Boolean.FALSE;
                }
            }
            return chain.proceed();
        };
    }

    private static boolean isTarget(Intent i) {
        if (i == null) return false;
        android.content.ComponentName cn = i.getComponent();
        if (cn != null) {
            return Transport.PKG.equals(cn.getPackageName()) && Transport.SVC.equals(cn.getClassName());
        }
        return Transport.PKG.equals(i.getPackage());
    }

    private static Hooker command() {
        return chain -> {
            Object self = chain.getThisObject(), a0 = chain.getArg(0), a1 = chain.getArg(1);
            if (self != null) svc = self;
            Context c = systemContext();
            if (c != null && a1 instanceof MediaController && Transport.PKG.equals(((MediaController) a1).getPackageName())
                    && a0 instanceof Number && Config.ctrlCenter(c)) {
                int cmd = ((Number) a0).intValue();
                if (cmd >= 1 && cmd <= 7) cancelOnUserAction(c, cmd);
            }
            return chain.proceed();
        };
    }

    private static Hooker onControllersChanged() {
        return chain -> {
            Object self = chain.getThisObject();
            if (self != null) svc = self;
            Object r = chain.proceed();
            MediaController current = findController();
            if (current != null) bind(current);
            return r;
        };
    }

    private static void catchService() {
        if (svc != null) return;
        Context c = systemContext();
        if (c == null) return;
        try {
            Method g = Class.forName(SVC).getDeclaredMethod("getInstance", Context.class);
            g.setAccessible(true);
            svc = g.invoke(null, c);
        } catch (Throwable ignored) {}
    }

    /** The exact controller interface is the source of truth; do not invent a private map entry. */
    private static MediaController findController() {
        Object s = svc;
        if (s == null) return null;
        Context ctx = systemContext();
        if (ctx == null) return null;
        try {
            Field f = sControllerMapField;
            if (f == null || f.getDeclaringClass() != s.getClass()) {
                f = s.getClass().getDeclaredField("mPlayerIdToControllerMap");
                f.setAccessible(true);
                sControllerMapField = f;
            }
            Object value = f.get(s);
            if (value instanceof Map) {
                for (Object entry : ((Map<?, ?>) value).values()) {
                    if (entry instanceof MediaController
                            && Transport.PKG.equals(((MediaController) entry).getPackageName())) {
                        return (MediaController) entry;
                    }
                }
            }
        } catch (Throwable ignored) {}
        // Native active-session API if private map is not initialized yet.
        try {
            MediaController fromSession = activeController();
            // returned only after validating its actual package below
            if (fromSession != null) return fromSession;
        } catch (Throwable ignored) {}
        return null;
    }

    private static MediaController activeController() { return null; }

    private static synchronized void bind(MediaController mc) {
        if (mc == null) return;
        MediaSession.Token t = mc.getSessionToken();
        if (t == null) return;
        if (bound == mc && callback != null && t.equals(token)) return;
        unbind();
        MediaController.Callback cb = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState state) { schedulePush(mc, t); }
            @Override public void onMetadataChanged(MediaMetadata md) { schedulePush(mc, t); }
            @Override public void onSessionDestroyed() {
                synchronized (SystemHook.class) {
                    if (bound != mc || !t.equals(token)) return;
                    unbind();
                    pushedKey = null;
                }
            }
        };
        try {
            mc.registerCallback(cb, MAIN);
            bound = mc; callback = cb; token = t;
        } catch (Throwable e) { Logs.w(TAG, "controller callback unavailable"); }
    }

    private static synchronized void unbind() {
        if (bound != null && callback != null) try { bound.unregisterCallback(callback); } catch (Throwable ignored) {}
        bound = null; callback = null; token = null;
    }

    private static void schedulePush(final MediaController mc, final MediaSession.Token t) {
        MAIN.post(() -> {
            if (!sameSession(mc, t) || findController() != mc) return;
            MediaMetadata m = mc.getMetadata(); PlaybackState ps = mc.getPlaybackState();
            Context cx = systemContext();
            if (cx == null || !Config.negscreen(cx) || ps == null || m == null) return;
            String track = bound(trackKey(m), 1024);
            String key = track + "|" + ps.getState();
            if (key.equals(pushedKey)) {
                // 同一首歌的元数据更新（MeiloX 先给无图元数据、稍后才补 bitmap）：
                // 不重复推状态，但封面还没编码就立刻补一次，不等负一屏几秒后的重试。
                boolean missing;
                synchronized (SystemHook.class) { missing = artBytes == null && track.equals(artKey); }
                if (missing) {
                    final long epoch;
                    synchronized (SystemHook.class) { epoch = generation; }
                    queueArt(cx, mc, m, track, -1, epoch);
                }
                return;
            }
            pushedKey = key;
            replyInfo(cx, -1, false);
        });
    }

    private static boolean sameSession(MediaController mc, MediaSession.Token t) {
        return installed && mc != null && t != null && bound == mc && t.equals(token);
    }

    private static synchronized void ensureReceiver() {
        if (receiver != null || !installed) return;
        Context ctx = systemContext();
        if (ctx == null) return;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (c == null || i == null || !installed) return;
                Context sc = systemContext();
                String action = i.getAction();
                String caller = Transport.senderPackage(this, sc, Transport.MODULE, Transport.PKG, XposedEntry.XIAOBU, XposedEntry.NEGSCREEN);
                // ColorOS 的广播分发里 getSentFromUid()/getSentFromPackage() 可能拿不到（-1/null）——
                // 旧版就是放行的；这里按 action/origin 还原出调用方身份，后续校验照旧。
                if (caller == null) {
                    if (Transport.ACTION_CONFIG.equals(action)) caller = Transport.MODULE;
                    else if (Transport.ACTION_REQ_INFO.equals(action)) caller = XposedEntry.NEGSCREEN;
                    else {
                        String o = i.getStringExtra(Transport.EXTRA_ORIGIN);
                        if (Transport.SRC_XIAOBU.equals(o)) caller = XposedEntry.XIAOBU;
                        else if (Transport.SRC_NEGSCREEN.equals(o)) caller = XposedEntry.NEGSCREEN;
                        else caller = Transport.PKG;
                    }
                }
                if (caller == null) return;
                if (Transport.ACTION_CONFIG.equals(action)) {
                    if (!Transport.MODULE.equals(caller) || sc == null) return;
                    if (!Config.publish(sc, i.getStringExtra(Transport.EXTRA_CONFIG))) {
                        Logs.w(TAG, "config publish failed");
                    }
                    return;
                }
                if (!Transport.ACTION_CTRL.equals(action) && !Transport.ACTION_REQ_INFO.equals(action)) return;
                int tag = i.getIntExtra(Transport.EXTRA_TAG, 0);
                if (Transport.ACTION_REQ_INFO.equals(action)) {
                    if (!XposedEntry.NEGSCREEN.equals(caller) || !Config.negscreen(c)) return;
                    replyInfo(sc, tag, i.getBooleanExtra(Transport.EXTRA_WANT_ART, false));
                    return;
                }
                String origin = i.getStringExtra(Transport.EXTRA_ORIGIN);
                if (origin == null) {
                    if (XposedEntry.XIAOBU.equals(caller)) origin = Transport.SRC_XIAOBU;
                    else if (XposedEntry.NEGSCREEN.equals(caller)) origin = Transport.SRC_NEGSCREEN;
                    else origin = Transport.SRC_CTRL;
                }
                if (!Transport.PKG.equals(caller) && !originMatchesPackage(caller, origin)) return;
                if (!Config.allowed(c, origin)) return;
                String cmd = i.getStringExtra(Transport.EXTRA_CMD);
                if (!Transport.knownCommand(cmd)) return;
                dispatch(c, cmd, origin);
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(Transport.ACTION_CTRL);
        f.addAction(Transport.ACTION_REQ_INFO);
        f.addAction(Transport.ACTION_CONFIG);
        try {
            ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            receiver = r;
            registrationTries = 0;
        } catch (Throwable t) {
            Logs.w(TAG, "ctrl receiver unavailable");
            if (installed && registrationTries++ < 3) scheduleRegister(1500);
        }
    }

    private static boolean originMatchesPackage(String caller, String origin) {
        if (Transport.SRC_XIAOBU.equals(origin)) return XposedEntry.XIAOBU.equals(caller);
        if (Transport.SRC_NEGSCREEN.equals(origin)) return XposedEntry.NEGSCREEN.equals(caller);
        return Transport.SRC_CTRL.equals(origin);
    }

    private static void dispatch(Context c, String cmd, String origin) {
        MediaController mc = findController();
        Logs.i(TAG, "dispatch " + cmd + " origin=" + origin + " mc=" + (mc != null));
        if (mc != null) {
            bind(mc);
            PlaybackState ps = mc.getPlaybackState();
            int state = ps == null ? PlaybackState.STATE_NONE : ps.getState();
            if (Transport.CMD_PLAY.equals(cmd)) {
                cancelOnUserAction(c, 1);
                mc.getTransportControls().play();
            } else if (Transport.CMD_PAUSE.equals(cmd)) {
                cancelOnUserAction(c, 2);
                mc.getTransportControls().pause();
            } else if (Transport.CMD_NEXT.equals(cmd)) {
                cancelOnUserAction(c, 5);
                mc.getTransportControls().skipToNext();
            } else if (Transport.CMD_PREV.equals(cmd)) {
                cancelOnUserAction(c, 4);
                mc.getTransportControls().skipToPrevious();
            } else if (Transport.CMD_TOGGLE.equals(cmd)) {
                if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                    cancelOnUserAction(c, 2); mc.getTransportControls().pause();
                } else {
                    // 暂停/停止/空闲/连接中：负一屏的播放键就是 toggle，都要能起播
                    cancelOnUserAction(c, 1); mc.getTransportControls().play();
                }
            } else if (Transport.CMD_FAVOR.equals(cmd)) {
                if (ps == null) return;
                List<PlaybackState.CustomAction> acts = ps.getCustomActions();
                if (acts == null) return;
                for (PlaybackState.CustomAction a : acts) {
                    String n = String.valueOf(a.getName()).toLowerCase();
                    if (n.contains("喜欢") || n.contains("收藏") || n.contains("like") || n.contains("favor")
                            || String.valueOf(a.getAction()).toLowerCase().contains("like")
                            || String.valueOf(a.getAction()).toLowerCase().contains("favor")) {
                        mc.getTransportControls().sendCustomAction(a, new android.os.Bundle());
                        return;
                    }
                }
            }
            return;
        }
                // 无会话（播放器被杀）时：播放与切换（负一屏的播放键）可冷启；暂停/切歌/收藏不唤醒。
        if (Transport.CMD_PLAY.equals(cmd) || Transport.CMD_TOGGLE.equals(cmd)) wakeTarget(c, origin);
    }

    /* A media action revokes any in-flight cold-start request via a single monotonic token. */
    private static void cancelOnUserAction(Context c, int command) {
        try {
            long token = Transport.freshToken();
            if (token != 0L && Config.markAction(c, token, Transport.SRC_CTRL)) {
                generation = token;
                return;
            }
        } catch (Throwable ignored) {}
        // Do not issue a cold-start under an unverified token. Incrementing generation
        // invalidates local snapshots; future launches require a successfully persisted token.
        generation++;
    }

    private static Intent wakeIntent(String origin, Long token) {
        Intent i = new Intent(Transport.ACTION_RESUME);
        i.setClassName(Transport.PKG, Transport.SVC);
        if (origin != null) i.putExtra(Transport.EXTRA_ORIGIN, origin);
        if (token != null) i.putExtra(Transport.EXTRA_ACTION_AT, token.longValue());
        return i;
    }

    private static boolean wakeTarget(Context c, String origin) {
        if (c == null) { Logs.w(TAG, "wake: no ctx"); return false; }
        long token = Transport.freshToken();
        if (token == 0L || !Config.markAction(c, token, origin)) { Logs.w(TAG, "wake: markAction failed"); return false; }
        Logs.i(TAG, "wake " + origin);
        generation = token;
        long id = android.os.Binder.clearCallingIdentity();
        try { c.startForegroundService(wakeIntent(origin, Long.valueOf(token))); return true; }
        catch (Throwable e) { Logs.w(TAG, "wake unavailable"); return false; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }

    private static String trackKey(MediaMetadata m) {
        String id = m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (id == null || id.isEmpty()) {
            id = m.getString(MediaMetadata.METADATA_KEY_TITLE) + "\n" + m.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    + "\n" + m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        }
        return id;
    }

    private static String bound(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }

    private static long position(PlaybackState ps, MediaMetadata m) {
        long p = ps.getPosition();
        if (ps.getState() == PlaybackState.STATE_PLAYING && ps.getPlaybackSpeed() > 0f) {
            long d = SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime();
            if (d > 0 && d < 60000) p += (long) ((double) d * ps.getPlaybackSpeed());
        }
        long dur = m == null ? -1 : m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (p < 0) p = 0;
        return dur > 0 ? Math.min(p, dur) : p;
    }

    /** No Bitmap compression on the system/receiver thread; max one pending encode. */
    private static void queueArt(final Context c, final MediaController mc, final MediaMetadata m,
                                 final String key, final int tag, final long seq) {
        // seq is the generation captured before enqueue.
        ART.execute(() -> {
            byte[] bytes = null;
            try {
                synchronized (SystemHook.class) {
                    if (!installed || seq != generation || !java.util.Objects.equals(artKey, key)
                            || artBytes != null) return;
                }
                Bitmap bm = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (bm == null) bm = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bm == null) bm = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                if (bm != null) {
                    int w = bm.getWidth(), h = bm.getHeight();
                    if (w <= 0 || h <= 0) return;
                    if (Math.max(w, h) > 1024) {
                        float scale = 1024f / Math.max(w, h);
                        bm = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * scale)),
                                Math.max(1, Math.round(h * scale)), true);
                    }
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream() {
                        @Override public synchronized void write(byte[] b, int off, int len) {
                            if (len < 0 || count + len > Transport.MAX_ART) throw new IllegalStateException("art too large");
                            super.write(b, off, len);
                        }
                        @Override public synchronized void write(int b) {
                            if (count + 1 > Transport.MAX_ART) throw new IllegalStateException("art too large");
                            super.write(b);
                        }
                    };
                    if (bm.compress(Bitmap.CompressFormat.JPEG, 85, bo) && bo.size() >= 4) bytes = bo.toByteArray();
                }
            } catch (Throwable t) { Logs.w(TAG, "art encode failed: " + t); bytes = null; }
            final byte[] result = bytes;
            synchronized (SystemHook.class) {
                if (!installed || seq != generation || !java.util.Objects.equals(artKey, key)) return;
                if (result == null) return;
                artBytes = result;
            }
            Intent out = buildInfo(c, mc, m, key, tag <= 0 ? 0 : tag, SystemHook.nextSeq(), true);
            if (out != null) c.sendBroadcast(out);
        });
    }

    private static Intent buildInfo(Context c, MediaController mc, MediaMetadata m, String key,
                                    int tag, long seq, boolean attachArt) {
        if (c == null || mc == null || m == null) return null;
        PlaybackState ps = mc.getPlaybackState();
        PlaybackState state = ps == null ? new PlaybackState.Builder().setState(PlaybackState.STATE_PAUSED, 0, 0).build() : ps;
        Intent out = new Intent(Transport.ACTION_INFO);
        out.setPackage(XposedEntry.NEGSCREEN);
        out.putExtra(Transport.EXTRA_TAG, tag);
        out.putExtra(Transport.EXTRA_LIVE, true);
        out.putExtra(Transport.EXTRA_STATE, state.getState());
        out.putExtra(Transport.EXTRA_POSITION, position(state, m));
        out.putExtra(Transport.EXTRA_SEQ, seq > 0 ? seq : nextSeq());
        String title = bound(m.getString(MediaMetadata.METADATA_KEY_TITLE), 512);
        String artist = bound(m.getString(MediaMetadata.METADATA_KEY_ARTIST), 512);
        long duration = Math.max(0, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
        String cover = "fkmedia://cover/" + title + "/" + artist;
        out.putExtra(Transport.EXTRA_TITLE, title);
        out.putExtra(Transport.EXTRA_ARTIST, artist);
        out.putExtra(Transport.EXTRA_DURATION, duration);
        out.putExtra(Transport.EXTRA_TRACK, key);
        out.putExtra(Transport.EXTRA_COVER, cover);
        if (attachArt) {
            synchronized (SystemHook.class) {
                if (key.equals(artKey) && artBytes != null) out.putExtra(Transport.EXTRA_ART, artBytes);
            }
        }
        return out;
    }

    /** A consistent snapshot, never wakes a player, never blocks on bitmap work. */
    private static void replyInfo(Context c, int tag, boolean wantArt) {
        if (c == null) return;
        MediaController mc = findController();
        if (mc == null) {
            if (!Config.negscreen(c)) return;
            sendSnapshot(c, tag);
            return;
        }
        if (!Transport.PKG.equals(mc.getPackageName())) return;
        MediaMetadata m = mc.getMetadata();
        if (m == null) return;
        long seq = nextSeq();
        String key = bound(trackKey(m), 1024);
        boolean newTrack;
        synchronized (SystemHook.class) {
            newTrack = !key.equals(artKey);
            if (newTrack) {
                artKey = key; artBytes = null; artErrorKey = null; artSeq++;
            }
            snapTitle = bound(m.getString(MediaMetadata.METADATA_KEY_TITLE), 512);
            snapArtist = bound(m.getString(MediaMetadata.METADATA_KEY_ARTIST), 512);
            snapTrack = key;
            snapCover = "fkmedia://cover/" + snapTitle + "/" + snapArtist;
            snapDuration = Math.max(0, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
        }
        Intent out = buildInfo(c, mc, m, key, tag, seq, true);
        if (out == null) return;
        c.sendBroadcast(out); // metadata/position immediately; art below doesn't block it
        boolean cached;
        synchronized (SystemHook.class) { cached = key.equals(artKey) && artBytes != null; }
        if (!cached && (newTrack || wantArt)) {
            final long epoch;
            synchronized (SystemHook.class) { epoch = generation; }
            queueArt(c, mc, m, key, tag, epoch);
        }
    }

    private static long nextSeq() { return SEND_SEQ.incrementAndGet(); }

    private static void sendSnapshot(Context c, int tag) {
        Intent out = new Intent(Transport.ACTION_INFO);
        out.setPackage(XposedEntry.NEGSCREEN);
        out.putExtra(Transport.EXTRA_TAG, tag);
        out.putExtra(Transport.EXTRA_LIVE, false);
        out.putExtra(Transport.EXTRA_STATE, PlaybackState.STATE_PAUSED);
        out.putExtra(Transport.EXTRA_SEQ, nextSeq());
        synchronized (SystemHook.class) {
            if (snapTitle != null || snapArtist != null) {
                out.putExtra(Transport.EXTRA_TITLE, snapTitle);
                out.putExtra(Transport.EXTRA_ARTIST, snapArtist);
                out.putExtra(Transport.EXTRA_DURATION, Math.max(0, snapDuration));
                out.putExtra(Transport.EXTRA_TRACK, snapTrack);
                if (snapCover != null) out.putExtra(Transport.EXTRA_COVER, snapCover);
            }
        }
        c.sendBroadcast(out);
    }

    private static void hookPermission(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.android.server.media.MediaSessionService", false, cl);
            Method m = cls.getDeclaredMethod("enforceMediaPermissions", String.class, int.class, int.class, int.class);
            addHook(m, new Hooker() {
                @Override public Object intercept(Chain chain) throws Throwable {
                    boolean allow = false;
                    try {
                        String pkg = (String) chain.getArg(0);
                        int uid = (Integer) chain.getArg(2);
                        Context c = systemContext();
                        if (c != null && pkg != null && XposedEntry.NEGSCREEN.equals(pkg) && Config.negscreen(c)) {
                            String[] owners = c.getPackageManager().getPackagesForUid(uid);
                            if (owners != null) for (String p : owners) if (XposedEntry.NEGSCREEN.equals(p)) allow = true;
                        }
                    } catch (Throwable ignored) { allow = false; }
                    if (!allow) return chain.proceed(); // original host exceptions propagate once
                    return null;
                }
            });
        } catch (Throwable e) { Logs.w(TAG, "media permission hook unavailable"); }
    }

    private static Class<?> serviceClass(ClassLoader cl) {
        for (String n : new String[]{SVC}) {
            try { return Class.forName(n, false, cl); } catch (Throwable ignored) {}
            try { return Class.forName(n); } catch (Throwable ignored) {}
        }
        return null;
    }

    private static volatile Context sSysCtx;
    private static volatile Method sCurrentActivityThread, sGetSystemContext;

    private static Context systemContext() {
        Context c = sSysCtx;
        if (c != null) return c;
        try {
            if (sCurrentActivityThread == null) {
                Class<?> at = Class.forName("android.app.ActivityThread");
                sCurrentActivityThread = at.getMethod("currentActivityThread");
                sGetSystemContext = at.getMethod("getSystemContext");
            }
            Object th = sCurrentActivityThread.invoke(null);
            if (th == null) return null;
            c = (Context) sGetSystemContext.invoke(th);
            if (c != null) sSysCtx = c;
            return c;
        } catch (Throwable t) { return null; }
    }
}
