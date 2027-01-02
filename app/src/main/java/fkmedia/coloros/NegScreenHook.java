package fkmedia.coloros;

import android.content.Context;
import android.os.SystemClock;
import android.content.Intent;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Objects;
import java.util.Vector;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * 负一屏（com.coloros.assistantscreen）的「超音乐」卡片。
 *
 * 负一屏的音源白名单写死在 r90.c.a（QQ/网易云/酷狗/酷我/音乐），
 * 经 MusicSourceKt.getMusicSourceListFromPluginData(ArrayList) 转成展示用的 MusicSource 列表；
 * 控制动作则通过 f.e(sid) 取每个音源的插件实现（r90.b）来执行。
 *
 * 这里做两件事，让 FKMedia 成为一个「合法音源」：
 *   1. 在 getMusicSourceListFromPluginData 的返回值里追加一个 MusicSource（id=99、
 *      name=FKMedia、appPackage=com.neoruaa.meilox）。id 不在 1..4，所以图标走默认分支
 *      ——「音乐」APP 的图标（supermusic_ic_music_source_round / supermusic_ic_music_source）。
 *   2. 在 f.e(int) 里，sid=99 时返回一个 r90.b 代理：next/pause/g(切换) 转给 system_server 的
 *      CTRL 广播（与系统媒体键同一条路，复用 Transport）。
 */
final class NegScreenHook {
    private static final String TAG = "FKMedia";

    /** FKMedia 在负一屏音源里的 sid（1..5 是内置音源，避开） */
    static final int SID = 99;
    static final String NAME = "FKMedia";

    /** 负一屏 MusicEventType 里的事件码 */
    private static final int EVENT_PLAY_SONG_CHANGED = 0xa;
    private static final int EVENT_PLAY_STATE_CHANGED = 0xc;

    private static final String CLS_KT =
            "com.oplus.assistantscreen.card.supermusic.bean.MusicSourceKt";
    private static final String CLS_COMPOSE =
            "com.oplus.assistantscreen.card.supermusic.plugin.service.compose.f";
    private static final String CLS_BEAN =
            "com.oplus.assistantscreen.card.supermusic.bean.MusicSource";
    private static final String CLS_R90B = "r90.b";
    private static final String CLS_DATA_MGR =
            "com.oplus.assistantscreen.card.supermusic.data.MusicDataManager";
    private static final String CLS_LISTENER_SVC =
            "com.oplus.assistantscreen.card.supermusic.service.ListenerMusicSourceService";
    private static final String CLS_ADAPTER = "v90.e";
    private static final String CLS_PANEL_DATA =
            "com.oplus.assistantscreen.card.supermusic.data.MusicSourcePanelData";

    private NegScreenHook() {}

    static void install(XposedEntry mod, ClassLoader cl, List<HookHandle> handles) {
        if (!hookComposeFactory(mod, cl, handles)) return;
        hookSourceList(mod, cl, handles);
        hookMusicDataManager(mod, cl, handles);
        hookActiveMusicSource(mod, cl, handles);
        hookSetSelectedSource(mod, cl, handles);
        hookSourceAdapter(mod, cl, handles);
    }

    private static final Object LOCK = new Object();
    private static final java.util.concurrent.ConcurrentHashMap<String, Field> FIELD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Method> INVOKE_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Constructor<?>> EVENT_CTOR_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Method sPkgMethod, sMusicListMethod;
    private static volatile Class<?> sPkgClass, sMusicListClass;
    private static volatile Constructor<?> sSongCtor;
    private static volatile android.graphics.drawable.Drawable sAppIcon;
    private static volatile Binding active;
    private static volatile int generation;
    private static volatile boolean nativeSource, otherSelected;
    private static final List<WeakReference<List<?>>> injected = new ArrayList<>();
    private static final List<WeakReference<Object>> owned = new ArrayList<>();
    private static final AtomicInteger nextTag = new AtomicInteger();
    private static final int FULL = 0, TIME = 1, ART = 2, DATA_SONG_TIME = 0x100;

    static void uninstall() {
        synchronized (LOCK) {
            detachLocked();
            for (WeakReference<List<?>> ref : injected) removeSelf(ref.get());
            injected.clear();
            owned.clear();
            nativeSource = otherSelected = false;
            sApp = null;
        }
    }

    private static void detachLocked() {
        generation++;
        Binding old = active;
        active = null;
        if (old == null) return;
        try { old.context.unregisterReceiver(old); } catch (Throwable ignored) { }
        old.replay.removeCallbacksAndMessages(null);
        old.detachDirect();
        old.covers.close();
    }

    private static Binding bind(Object adapter, ClassLoader cl) throws Exception {
        int epoch = generation;
        if (adapter == null || nativeSource || otherSelected || !CLS_COMPOSE.equals(adapter.getClass().getName())) return null;
        Binding current = active;
        if (current != null && current.adapter.get() == adapter)
            return current.enabledNow() ? current : null;
        Context ctx = contextOf(adapter);
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        if (app != null) ctx = app;
        if (!enabled(ctx)) return null;
        Binding fresh;
        synchronized (LOCK) {
            current = active;
            if (current != null && current.adapter.get() == adapter) return current;
            if (generation != epoch || nativeSource || otherSelected) return null;
            fresh = new Binding(ctx, adapter, cl);
            ctx.registerReceiver(fresh, new android.content.IntentFilter(Transport.ACTION_INFO),
                    Context.RECEIVER_EXPORTED);
            detachLocked();
            active = fresh;
        }
        fresh.ensureDirect();
        fresh.request(FULL);
        return fresh;
    }

    private static final class Frame {
        final String title, artist, track, cover;
        final long duration, position;
        final boolean live;
        final int state;
        String url;

        Frame(Intent i, Frame previous) {
            title = i.getStringExtra(Transport.EXTRA_TITLE);
            artist = i.getStringExtra(Transport.EXTRA_ARTIST);
            duration = Math.max(0, i.getLongExtra(Transport.EXTRA_DURATION, 0));
            position = Math.max(0, i.getLongExtra(Transport.EXTRA_POSITION, 0));
            live = i.getBooleanExtra(Transport.EXTRA_LIVE, true);
            state = live ? mapPlayState(i.getIntExtra(Transport.EXTRA_STATE, -1)) : 2;
            String id = i.getStringExtra(Transport.EXTRA_TRACK);
            track = id == null || id.isEmpty() ? title + "\n" + artist + "\n" + duration : id;
            String raw = i.getStringExtra(Transport.EXTRA_COVER);
            if (raw == null && !i.hasExtra(Transport.EXTRA_COVER) && previous != null
                    && track.equals(previous.track)) raw = previous.cover;
            cover = raw != null && raw.startsWith("fkmedia://cover/") && raw.length() > 16
                    && raw.length() <= 4096 ? raw : null;
            if (previous != null && cover != null && cover.equals(previous.cover)) url = previous.url;
        }

        /** Direct path: build the same frame as SystemHook.buildInfo would. */
        Frame(android.media.MediaMetadata m, android.media.session.PlaybackState ps, Frame previous) {
            String rt = m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
            String ra = m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
            title = rt == null || rt.length() <= 512 ? rt : rt.substring(0, 512);
            artist = ra == null || ra.length() <= 512 ? ra : ra.substring(0, 512);
            duration = Math.max(0, m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION));
            position = Math.max(0, ps.getPosition());
            live = true;
            state = mapPlayState(ps.getState());
            String id = m.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID);
            if (id == null || id.isEmpty()) id = rt + "\n" + ra + "\n" + duration;
            track = id.length() <= 1024 ? id : id.substring(0, 1024);
            String raw = "fkmedia://cover/" + title + "/" + artist;
            cover = raw.length() > 16 && raw.length() <= 4096 ? raw : null;
            if (previous != null && cover != null && cover.equals(previous.cover)) url = previous.url;
        }

        /** Cheap tick: only position/state from PlaybackState (no metadata/bitmap read). */
        Frame(Frame prev, android.media.session.PlaybackState ps) {
            title = prev.title; artist = prev.artist; track = prev.track; cover = prev.cover;
            duration = prev.duration; live = prev.live; url = prev.url;
            position = Math.max(0, ps.getPosition());
            state = mapPlayState(ps.getState());
        }

        boolean sameSong(Frame other) {
            return other != null && track.equals(other.track) && duration == other.duration
                    && Objects.equals(title, other.title) && Objects.equals(artist, other.artist)
                    && Objects.equals(url, other.url);
        }
    }

    /** Receiver callbacks and cover completions run on the main looper; hooks may run anywhere. */
    private static final class Binding extends android.content.BroadcastReceiver {
        final Context context;
        final WeakReference<Object> adapter;
        final ClassLoader cl;
        final Object proxy;
        final CoverCache covers;
        final android.os.Handler replay = new android.os.Handler(android.os.Looper.getMainLooper());
        final Field events, data;
        final int[] pending = new int[3];
        final long[] requested = new long[3];
        volatile boolean dispatching;
        volatile long lastEvent;
        volatile WeakReference<?>[] previousEvents, previousData;
        long sequence, lastArt;
        int artAttempts, coverVersion;
        boolean loading;
        Frame last;
        Constructor<?> timeCtor, pairCtor;
        volatile android.media.session.MediaController direct;
        volatile android.media.session.MediaController.Callback directCb;
        long lastDirectTry;
        boolean directLogged;

        Binding(Context ctx, Object f, ClassLoader cl) throws Exception {
            this.cl = cl;
            context = ctx;
            adapter = new WeakReference<>(f);
            events = observerField(f, "d");
            data = observerField(f, "c");
            proxy = controller(cl, f);
            covers = new CoverCache(ctx);
        }

        boolean enabledNow() {
            if (active != this || !enabled(context)) return false;
            if (adapter.get() != null) return active == this;
            synchronized (LOCK) { if (active == this) detachLocked(); }
            return false;
        }

        private static Field observerField(Object f, String name) throws Exception {
            Field field = f.getClass().getDeclaredField(name);
            field.setAccessible(true);
            if (!(field.get(f) instanceof Map)) throw new IllegalStateException("compose." + name);
            return field;
        }

        private Object[] observers(Field field) throws Exception {
            Object f = adapter.get();
            if (f == null) return new Object[0];
            Object vector = ((Map<?, ?>) field.get(f)).get(SID);
            return vector instanceof Vector ? ((Vector<?>) vector).toArray() : new Object[0];
        }

        private static boolean changed(WeakReference<?>[] prev, Object[] now) {
            if (prev == null || prev.length != now.length) return true;
            for (int i = 0; i < now.length; i++) if (prev[i].get() != now[i]) return true;
            return false;
        }

        private static WeakReference<?>[] remember(Object[] items) {
            WeakReference<?>[] refs = new WeakReference<?>[items.length];
            for (int i = 0; i < items.length; i++) refs[i] = new WeakReference<>(items[i]);
            return refs;
        }

        // A registration can race the first broadcast or arrive during the request cooldown.
        // Replay only to vectors whose membership changed, without another broadcast round trip.
        private final Runnable replayObservers = () -> {
            try {
                if (!enabledNow()) return;
                if (last != null) dispatch(last, false, false, false);
                else request(FULL);
            } catch (Throwable t) { Logs.d(TAG, "neg replay failed: " + t); }
        };

        void observerAdded() {
            if (dispatching || active != this) return;
            replay.removeCallbacks(replayObservers);
            replay.post(replayObservers);
        }

        boolean request(int kind) {
            if (dispatching || !enabledNow()) return false;
            if (direct != null && !directAlive()) detachDirect();
            if (direct == null) ensureDirect();
            if (direct != null) {
                // 直连模式：本地读 MediaController，不再经 system_server 广播往返。
                if (kind == TIME) onDirectTick(); else onDirectEvent();
                return true;
            }
            int tag;
            synchronized (this) {
                long now = SystemClock.elapsedRealtime();
                if (kind != ART && lastEvent != 0 && now - lastEvent < 450) return true;
                if (kind == TIME && pending[FULL] != 0 && now - requested[FULL] < 1800) return true;
                long interval = pending[kind] != 0 ? 2000 : kind == TIME ? 800 : 400;
                if (requested[kind] != 0 && now - requested[kind] < interval) return true;
                do { tag = nextTag.incrementAndGet() & Integer.MAX_VALUE; } while (tag == 0);
                pending[kind] = tag;
                requested[kind] = now;
            }
            if (active == this && Transport.reqInfo(context, tag, kind == ART, Transport.SRC_NEGSCREEN)) return true;
            synchronized (this) { if (pending[kind] == tag) pending[kind] = 0; }
            return false;
        }

        private synchronized int consume(int tag) {
            // system_server 的主动推送（schedulePush）用 tag=-1，旧版用 0 表示“主动推送”：
            // 两者都按 unsolicited 处理，否则推送全被当成“过期请求”丢掉。
            if (tag <= 0) return -1; // unsolicited push
            for (int k = 0; k < pending.length; k++) {
                if (pending[k] == tag) { pending[k] = 0; return k; }
            }
            return -2; // expired request or another binding
        }

        @Override public void onReceive(Context c, Intent i) {
            try {
                if (i == null || !Transport.ACTION_INFO.equals(i.getAction())) return;
                if (direct != null) return; // 直连已接管
                // ColorOS 的 app 进程 receiver 读不到发送方（getSentFromUid()=-1），
                // 只有拿得到 uid 且不是 system 才拒收；拿不到就按旧版放行。
                int uid = -1;
                try { uid = getSentFromUid(); } catch (Throwable ignored) { }
                if (uid >= 0 && !Transport.fromSystem(this, context)) {
                    Logs.w(TAG, "neg recv rejected sender uid=" + uid);
                    return;
                }
                if (!enabledNow()) return;
                int kind = consume(i.getIntExtra(Transport.EXTRA_TAG, 0));
                long seq = i.getLongExtra(Transport.EXTRA_SEQ, 0);
                if (kind == -2 || (seq > 0 && seq < sequence)) return;
                if (seq > 0) sequence = seq;
                applyFrame(new Frame(i, last), kind, i.getByteArrayExtra(Transport.EXTRA_ART), null);
                if (direct == null) ensureDirect();
            } catch (Throwable t) { Logs.w(TAG, "neg info failed: " + t); }
        }

        private static final int DIRECT = -3;

        private void applyFrame(Frame frame, int kind, byte[] jpeg, android.graphics.Bitmap bmp) throws Exception {
            boolean newKey = last == null || !frame.track.equals(last.track)
                    || !Objects.equals(frame.cover, last.cover);
            if (newKey) {
                coverVersion++;
                loading = false;
                if (last == null || !frame.track.equals(last.track)) {
                    artAttempts = 0;
                    lastArt = 0;
                }
            }
            boolean hasJpeg = CoverCache.valid(jpeg);
            if (frame.cover != null && frame.url == null && (newKey || hasJpeg || bmp != null)) {
                loading = true;
                final int version = ++coverVersion;
                if (bmp != null) covers.loadBitmap(frame.cover, bmp, url -> coverReady(version, url));
                else covers.load(frame.cover, hasJpeg ? jpeg : null, url -> coverReady(version, url));
            }
            boolean initial = last == null || kind == FULL || frame.live != last.live;
            boolean song = initial || !frame.sameSong(last);
            boolean state = initial || frame.state != last.state;
            last = frame;
            dispatch(frame, song, state, true);
            if (kind != ART && kind != DIRECT) requestMissingArt();
        }

        void detachDirect() {
            android.media.session.MediaController mc = direct;
            android.media.session.MediaController.Callback cb = directCb;
            direct = null;
            directCb = null;
            if (mc != null && cb != null) {
                try { mc.unregisterCallback(cb); } catch (Throwable ignored) { }
            }
        }

        /** 负一屏进程内直接拿 MeiloX 的 MediaController（不再靠 system_server 广播中转）。 */
        boolean ensureDirect() {
            if (direct != null) return true;
            long now = SystemClock.elapsedRealtime();
            if (lastDirectTry != 0 && now - lastDirectTry < 800) return false;
            lastDirectTry = now;
            if (!enabledNow()) return false;
            try {
                Object msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm == null) return false;
                Class<?> svc = Class.forName(CLS_LISTENER_SVC, false, cl);
                android.content.ComponentName cn = new android.content.ComponentName(context, svc);
                Object list = msm.getClass().getMethod("getActiveSessions",
                        android.content.ComponentName.class).invoke(msm, cn);
                if (!(list instanceof List)) return false;
                android.media.session.MediaController found = null;
                for (Object o : (List<?>) list) {
                    if (!(o instanceof android.media.session.MediaController)) continue;
                    android.media.session.MediaController mc = (android.media.session.MediaController) o;
                    if (Transport.PKG.equals(mc.getPackageName())) { found = mc; break; }
                }
                if (found == null) return false;
                final android.media.session.MediaController mc = found;
                android.media.session.MediaController.Callback cb = new android.media.session.MediaController.Callback() {
                    @Override public void onPlaybackStateChanged(android.media.session.PlaybackState st) { onDirectEvent(); }
                    @Override public void onMetadataChanged(android.media.MediaMetadata md) { onDirectEvent(); }
                    @Override public void onSessionDestroyed() { if (direct == mc) detachDirect(); }
                };
                mc.registerCallback(cb, new android.os.Handler(android.os.Looper.getMainLooper()));
                boolean ok;
                synchronized (LOCK) {
                    ok = active == this && enabled(context);
                    if (ok) { direct = mc; directCb = cb; }
                }
                if (!ok) { try { mc.unregisterCallback(cb); } catch (Throwable ignored) { } return false; }
                if (!directLogged) { directLogged = true; Logs.i(TAG, "neg direct attached"); }
                onDirectEvent();
                return true;
            } catch (Throwable t) { Logs.w(TAG, "neg direct unavailable: " + t); return false; }
        }

        private void onDirectEvent() {
            try {
                android.media.session.MediaController mc = direct;
                if (mc == null || !enabledNow()) return;
                android.media.MediaMetadata m = mc.getMetadata();
                android.media.session.PlaybackState ps = mc.getPlaybackState();
                if (m == null || ps == null) return;
                android.graphics.Bitmap bmp = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART);
                if (bmp == null) bmp = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bmp == null) bmp = m.getBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                applyFrame(new Frame(m, ps, last), DIRECT, null, bmp);
            } catch (Throwable t) { Logs.w(TAG, "neg direct event failed: " + t); }
        }

        private void onDirectTick() {
            try {
                android.media.session.MediaController mc = direct;
                if (mc == null || !enabledNow()) return;
                Frame prev = last;
                android.media.session.PlaybackState ps = mc.getPlaybackState();
                if (ps == null) {
                    // 会话已死（比如 MeiloX 刚被冷启后旧 controller 失效）：摘掉，等下次重连。
                    detachDirect();
                    return;
                }
                if (prev == null) { onDirectEvent(); return; }
                Frame f = new Frame(prev, ps);
                boolean st = f.state != prev.state;
                last = f;
                dispatch(f, false, st, true);
            } catch (Throwable t) { Logs.w(TAG, "neg direct tick failed: " + t); }
        }

        boolean directAlive() {
            android.media.session.MediaController mc = direct;
            if (mc == null) return false;
            try { return mc.getSessionToken() != null; } catch (Throwable t) { return false; }
        }

        /** 发过"可能唤醒播放器"的指令后，旧 controller 已死：尽快重连到新会话。 */
        void reconnect() {
            try {
                if (!enabledNow()) return;
                detachDirect();
                lastDirectTry = 0;
                if (ensureDirect()) onDirectEvent();
            } catch (Throwable t) { Logs.w(TAG, "neg direct reconnect failed: " + t); }
        }

        void release() {
            synchronized (LOCK) { if (active == this) detachLocked(); }
        }

        private void requestMissingArt() {
            Frame frame = last;
            if (frame == null || !frame.live || loading || frame.url != null || artAttempts >= 3
                    || (frame.cover == null && (frame.title == null || frame.title.isEmpty()))) return;
            long now = SystemClock.elapsedRealtime();
            if (artAttempts > 0 && now - lastArt < 1200) return;
            artAttempts++;
            lastArt = now;
            request(ART);
        }

        private void coverReady(int version, String url) {
            try {
                if (version != coverVersion || !enabledNow() || last == null) return;
                loading = false;
                if (url == null) { requestMissingArt(); return; }
                last.url = url;
                dispatch(last, true, false, false);
            } catch (Throwable t) { Logs.d(TAG, "neg cover update failed: " + t); }
        }

        private void dispatch(Frame frame, boolean song, boolean state, boolean time) throws Exception {
            if (dispatching || active != this) return;
            Object[] eventTargets = observers(events), dataTargets = observers(data);
            if (changed(previousEvents, eventTargets)) {
                previousEvents = remember(eventTargets);
                song = state = true;
            }
            if (changed(previousData, dataTargets)) {
                previousData = remember(dataTargets);
                time = true;
            }
            dispatching = true;
            try {
                if (song && eventTargets.length != 0) {
                    Object item = buildSong(cl, frame.track, frame.title, frame.artist, frame.duration,
                            frame.position, frame.url);
                    if (item != null) send(eventTargets, EVENT_PLAY_SONG_CHANGED,
                            newEvent(cl, "PlaySongChanged", new Class<?>[]{item.getClass()}, new Object[]{item}));
                }
                if (state && eventTargets.length != 0) send(eventTargets, EVENT_PLAY_STATE_CHANGED,
                        newEvent(cl, "PlayStateChanged", new Class<?>[]{int.class}, new Object[]{frame.state}));
                if (time && dataTargets.length != 0) send(dataTargets, DATA_SONG_TIME, songTime(frame));
            } finally {
                if ((song || state) && eventTargets.length != 0) lastEvent = SystemClock.elapsedRealtime();
                dispatching = false;
            }
        }

        private Object songTime(Frame frame) throws Exception {
            // Resolve the obfuscated Pair class from SongTime, not a cover-loader singleton.
            if (pairCtor == null) {
                Class<?> sc = Class.forName(
                        "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicDataResult$SongTime",
                        false, cl);
                Constructor<?> found = null;
                for (Constructor<?> ctor : sc.getConstructors()) {
                    if (ctor.getParameterCount() != 1) continue;
                    if (found != null) throw new NoSuchMethodException("ambiguous SongTime(Pair)");
                    found = ctor;
                }
                if (found != null) {
                    timeCtor = found;
                    pairCtor = found.getParameterTypes()[0].getConstructor(Object.class, Object.class);
                }
                if (pairCtor == null) throw new NoSuchMethodException("SongTime(Pair)");
            }
            return timeCtor.newInstance(pairCtor.newInstance(frame.position, frame.duration));
        }

        private void send(Object[] observers, int code, Object payload) {
            for (Object o : observers) {
                if (active != this) return;
                try {
                    Class<?> oc = o.getClass();
                    Method inv = INVOKE_CACHE.get(oc.getName());
                    if (inv == null) {
                        inv = oc.getMethod("invoke", Object.class, Object.class);
                        inv.setAccessible(true);
                        INVOKE_CACHE.put(oc.getName(), inv);
                    }
                    inv.invoke(o, code, payload);
                } catch (Throwable t) { Logs.d(TAG, "neg observer failed: " + t); }
            }
        }
    }

    private static int mapPlayState(int androidState) {
        if (androidState == android.media.session.PlaybackState.STATE_PLAYING) return 1;
        if (androidState == android.media.session.PlaybackState.STATE_PAUSED
                || androidState == android.media.session.PlaybackState.STATE_STOPPED
                || androidState == android.media.session.PlaybackState.STATE_BUFFERING
                || androidState == 0) return 2;
        return 0;
    }

    private static Object buildSong(ClassLoader cl, String track, String title, String artist, long dur, long pos,
                                    String cover) {
        try {
            java.lang.reflect.Constructor<?> ctor = sSongCtor;
            if (ctor == null) {
                ctor = Class.forName(
                        "com.oplus.assistantscreen.card.supermusic.plugin.service.api.Song",
                        false, cl).getConstructor(
                        String.class, int.class, String.class, String.class, String.class,
                        int.class, long.class, long.class, java.util.List.class);
                sSongCtor = ctor;
            }
            String t = title == null ? "" : title;
            String a = artist == null ? "" : artist;
            return ctor.newInstance(track, 0, t, a,
                    cover == null ? "" : cover, 0,
                    Math.max(dur, 0), Math.max(pos, 0), java.util.Collections.emptyList());
        } catch (Throwable t) {
            Logs.d(TAG, "neg buildSong failed: " + t);
            return null;
        }
    }

    private static Object newEvent(ClassLoader cl, String simpleName, Class<?>[] types, Object[] args)
            throws Exception {
        Constructor<?> ctor = EVENT_CTOR_CACHE.get(simpleName);
        if (ctor == null) {
            Class<?> c = Class.forName(
                    "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicEvent$" + simpleName,
                    false, cl);
            ctor = c.getConstructor(types);
            EVENT_CTOR_CACHE.put(simpleName, ctor);
        }
        return ctor.newInstance(args);
    }

    private static boolean isSelf(Object src) {
        return src != null && Transport.PKG.equals(pkgOf(src));
    }

    /** 用户切音源时 setSelectedMusicSource(source, p2, p3)：切到 FKMedia 时主动拉一次播放信息。 */
    private static void hookSetSelectedSource(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> mgr = Class.forName(CLS_DATA_MGR, false, cl);
            Method target = null;
            for (Method m : mgr.getDeclaredMethods()) {
                if ("setSelectedMusicSource".equals(m.getName()) && m.getParameterCount() == 3) {
                    target = m;
                    break;
                }
            }
            if (target == null) return;
            target.setAccessible(true);
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        Object source = chain.getArg(0);
                        if (isSelf(source) && enabled()) {
                            otherSelected = false;
                            Object f = fieldByName(chain.getThisObject(), "musicProxy");
                            Binding b = f == null ? active : bind(f, cl);
                            if (b != null) b.request(FULL);
                        } else {
                            synchronized (LOCK) {
                                otherSelected = source != null && !isSelf(source);
                                if (active != null) detachLocked();
                            }
                        }
                    } catch (Throwable t) { Logs.d(TAG, "neg source selection failed: " + t); }
                    return result;
                }
            }));
            Logs.i(TAG, "neg screen: hooked setSelectedMusicSource");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook setSelectedMusicSource failed: " + t);
        }
    }

    // ---------- 1) 音源列表里加一项 FKMedia ----------

    private static void hookSourceList(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> kt = Class.forName(CLS_KT, false, cl);
            for (Method m : kt.getDeclaredMethods()) {
                if (!"getMusicSourceListFromPluginData".equals(m.getName())
                        || m.getParameterCount() != 1
                        || m.getParameterTypes()[0] != ArrayList.class) {
                    continue;
                }
                m.setAccessible(true);
                handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        try {
                            appendSelf(ret, cl);
                        } catch (Throwable t) {
                            Logs.w(TAG, "neg screen: append source failed: " + t);
                        }
                        return ret;
                    }
                }));
                Logs.i(TAG, "neg screen: hooked getMusicSourceListFromPluginData");
                return;
            }
            Logs.w(TAG, "neg screen: getMusicSourceListFromPluginData not found");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook source list failed: " + t);
        }
    }

    /**
     * 兜底：MusicDataManager 的 musicSourceList 是 lazy 缓存，可能在模块装入前已求值。
     * hook 私有的 getMusicSourceList()，每次读取都保证列表里有 FKMedia（幂等）。
     */
    private static void hookMusicDataManager(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> mgr = Class.forName(CLS_DATA_MGR, false, cl);
            Method target = null;
            for (Method m : mgr.getDeclaredMethods()) {
                if ("getMusicSourceList".equals(m.getName())
                        && m.getParameterCount() == 0
                        && m.getReturnType() == List.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                Logs.w(TAG, "neg screen: MusicDataManager.getMusicSourceList not found");
                return;
            }
            target.setAccessible(true);
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    try {
                        appendSelf(ret, cl);
                    } catch (Throwable t) {
                        Logs.w(TAG, "neg screen: append source failed: " + t);
                    }
                    return ret;
                }
            }));
            Logs.i(TAG, "neg screen: hooked MusicDataManager.getMusicSourceList");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook MusicDataManager failed: " + t);
        }
    }

    private static void removeSelf(Object ret) {
        if (!(ret instanceof List)) return;
        synchronized (LOCK) {
            try {
                @SuppressWarnings("unchecked") List<Object> list = (List<Object>) ret;
                for (int i = list.size() - 1; i >= 0; --i) {
                    if (owns(list.get(i))) list.remove(i);
                }
            } catch (Throwable ignored) {}
        }
    }

    // Identity-based ownership: remove only instances this module synthetically inserted,
    // never a native source that also has id 99 or the target package name.
    private static boolean owns(Object item) {
        for (int n = owned.size() - 1; n >= 0; --n) {
            Object ref = owned.get(n).get();
            if (ref == null) owned.remove(n);
            else if (ref == item) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static void appendSelf(Object ret, ClassLoader cl) throws Exception {
        if (!(ret instanceof List)) return;
        List<Object> list = (List<Object>) ret;
        int epoch = generation;
        if (!enabled()) { removeSelf(list); return; }
        synchronized (LOCK) {
            if (epoch != generation) return;
            boolean present = false;
            for (Object o : list) {
                if (o == null) continue;
                if (owns(o)) { present = true; continue; }
                if (isSelf(o) || Transport.PKG.equals(pkgOf(o))) {
                    // Host already supplies this source or package: do not inject/remove it.
                    nativeSource = true;
                    if (active != null) detachLocked();
                    return;
                }
            }
            nativeSource = false;
            if (!present) {
                Constructor<?> ctor = Class.forName(CLS_BEAN, false, cl).getConstructor(int.class,
                        String.class, int.class, String.class, boolean.class, boolean.class,
                        boolean.class, boolean.class, List.class);
                Object bean = ctor.newInstance(SID, NAME, 0, Transport.PKG, true, true, true, true,
                        java.util.Collections.emptyList());
                list.add(bean);
                while (owned.size() >= 8) owned.remove(0);
                owned.add(new WeakReference<>(bean));
            }
            for (int n = injected.size() - 1; n >= 0; n--) {
                List<?> cached = injected.get(n).get();
                if (cached == list) return;
                if (cached == null) injected.remove(n);
            }
            if (injected.size() >= 8) injected.remove(0);
            injected.add(new WeakReference<>(list));
        }
    }

    /**
     * 兜底：getActiveMusicSource() 只认 state=PLAYING(3)/BUFFERING(6) 的会话。
     * MeiloX 暂停(2) 时它返回别的源（或 null），负一屏就显示上一个源。
     * 这里在它返回后检查：只要 MeiloX 还有 active 会话（任意 state），就返回我们的 MusicSource。
     */
    private static void hookActiveMusicSource(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> mgr = Class.forName(CLS_DATA_MGR, false, cl);
            Method target = null;
            for (Method m : mgr.getDeclaredMethods()) {
                if ("getActiveMusicSource".equals(m.getName()) && m.getParameterCount() == 0
                        && m.getReturnType() != void.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                Logs.w(TAG, "neg screen: getActiveMusicSource not found");
                return;
            }
            target.setAccessible(true);
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    try {
                        if (!enabled() || nativeSource || isSelf(ret)) return ret;
                        Object mgr = chain.getThisObject();
                        Object selected = fieldByName(mgr, "mCurrentSelectedSource");
                        if (isSelf(selected) && hasMeiloxSession(mgr, cl)) return selected;
                    } catch (Throwable t) {
                        Logs.d(TAG, "neg screen: active source failed: " + t);
                    }
                    return ret;
                }
            }));
            Logs.i(TAG, "neg screen: hooked getActiveMusicSource");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook getActiveMusicSource failed: " + t);
        }
    }

    private static Object fieldByName(Object obj, String name) {
        try {
            Class<?> cls = obj.getClass();
            String key = cls.getName() + "#" + name;
            Field f = FIELD_CACHE.get(key);
            if (f == null) {
                for (Field x : cls.getDeclaredFields()) {
                    if (name.equals(x.getName())) { f = x; break; }
                }
                if (f == null) return null;
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
            }
            return f.get(obj);
        } catch (Throwable ignored) { return null; }
    }

    private static String pkgOf(Object src) {
        try {
            Class<?> cls = src.getClass();
            Method m = sPkgMethod;
            if (m == null || sPkgClass != cls) {
                m = cls.getMethod("getAppPackage");
                m.setAccessible(true);
                sPkgMethod = m; sPkgClass = cls;
            }
            Object v = m.invoke(src);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 负一屏的 MediaSession 列表里是否还有 MeiloX 的会话（任何 state）。 */
    private static boolean hasMeiloxSession(Object mgr, ClassLoader cl) {
        try {
            Context ctx = contextOf(mgr);
            if (ctx == null) { Logs.d(TAG, "neg screen: hasMeiloxSession ctx=null"); return false; }
            Object msm = ctx.getSystemService("media_session");
            if (msm == null) return false;
            Class<?> svc = Class.forName(CLS_LISTENER_SVC, false, cl);
            android.content.ComponentName cn = new android.content.ComponentName(ctx, svc);
            Class<?> msmCls = msm.getClass();
            Method g = msmCls.getMethod("getActiveSessions", android.content.ComponentName.class);
            Object list = g.invoke(msm, cn);
            if (!(list instanceof List)) return false;
            for (Object mc : (List<?>) list) {
                if (mc == null) continue;
                try {
                    Object pkg = mc.getClass().getMethod("getPackageName").invoke(mc);
                    if (Transport.PKG.equals(pkg)) return true;
                } catch (Throwable ignored) { }
            }
            return false;
        } catch (Throwable t) {
            Logs.d(TAG, "neg screen: hasMeiloxSession failed: " + t);
            return false;
        }
    }

    /**
     * 负一屏音源列表的图标：列表项走 getMusicSourceIconId() 的默认分支（OPPO 音乐图标）。
     * 这里在 onBindViewHolder 之后，把 FKMedia 那一行的图标换成 FKMedia 自己的应用图标。
     */
    private static void hookSourceAdapter(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> adapter = Class.forName(CLS_ADAPTER, false, cl);
            Method onBind = null;
            for (Method m : adapter.getDeclaredMethods()) {
                if ("onBindViewHolder".equals(m.getName()) && m.getParameterCount() == 2) {
                    onBind = m;
                    break;
                }
            }
            if (onBind == null) {
                Logs.w(TAG, "neg screen: adapter.onBindViewHolder not found");
                return;
            }
            onBind.setAccessible(true);
            final Class<?> adapterCls = adapter;
            handles.add(mod.hook(onBind).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        if (!enabled()) return r;
                        int pos = ((Number) chain.getArg(1)).intValue();
                        Object holder = chain.getArg(0);
                        Object mgr = chain.getThisObject();
                        if (isSelfAt(adapterCls, mgr, pos, cl)) {
                            setHolderIcon(holder, cl);
                        }
                    } catch (Throwable t) {
                        Logs.d(TAG, "neg screen: adapter icon failed: " + t);
                    }
                    return r;
                }
            }));
            Logs.i(TAG, "neg screen: hooked v90.e.onBindViewHolder (icon)");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook adapter failed: " + t);
        }
    }

    /** 该 position 对应的是不是 FKMedia 音源。 */
    private static boolean isSelfAt(Class<?> adapterCls, Object adapter, int pos, ClassLoader cl) {
        try {
            Object data = null;
            for (Field f : adapterCls.getDeclaredFields()) {
                if (CLS_PANEL_DATA.equals(f.getType().getName())) {
                    f.setAccessible(true);
                    data = f.get(adapter);
                    break;
                }
            }
            if (data == null) return false;
            Class<?> dc = data.getClass();
            Method gl = sMusicListMethod;
            if (gl == null || sMusicListClass != dc) {
                gl = dc.getMethod("getMusicSourceList");
                gl.setAccessible(true);
                sMusicListMethod = gl; sMusicListClass = dc;
            }
            Object list = gl.invoke(data);
            if (!(list instanceof List)) return false;
            List<?> l = (List<?>) list;
            if (pos < 0 || pos >= l.size()) return false;
            return isSelf(l.get(pos));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把 holder 里的 ImageView 换成 FKMedia 的应用图标。 */
    private static void setHolderIcon(Object holder, ClassLoader cl) {
        try {
            android.widget.ImageView iv = null;
            for (Field f : holder.getClass().getDeclaredFields()) {
                if (android.widget.ImageView.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object v = f.get(holder);
                    if (v instanceof android.widget.ImageView) {
                        iv = (android.widget.ImageView) v;
                        break;
                    }
                }
            }
            if (iv == null) return;
            android.content.Context ctx = iv.getContext();
            android.graphics.drawable.Drawable icon = appIcon(ctx);
            if (icon == null) return;
            iv.setImageDrawable(icon);
        } catch (Throwable t) {
            Logs.d(TAG, "neg screen: set icon failed: " + t);
        }
    }

    /** FKMedia 的应用图标（通过 PackageManager；拿不到返回 null）。 */
    private static android.graphics.drawable.Drawable appIcon(android.content.Context ctx) {
        android.graphics.drawable.Drawable d = sAppIcon;
        if (d != null) return d;
        try {
            d = ctx.getPackageManager().getApplicationIcon("FKMedia.coloros");
        } catch (Throwable t) {
            try {
                android.content.Context c2 = ctx.createPackageContext("FKMedia.coloros",
                        android.content.Context.CONTEXT_IGNORE_SECURITY);
                d = c2.getPackageManager().getApplicationIcon(c2.getApplicationInfo());
            } catch (Throwable t2) {
                d = null;
            }
        }
        if (d != null) sAppIcon = d;
        return d;
    }

    private static Object controller(ClassLoader cl, Object f) throws Exception {
        Class<?> ib = Class.forName(CLS_R90B, false, cl);
        return Proxy.newProxyInstance(ib.getClassLoader(), new Class<?>[]{ib}, new Controller(f));
    }

    private static boolean hookComposeFactory(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> f = Class.forName(CLS_COMPOSE, false, cl);
            Method factory = f.getDeclaredMethod("e", int.class);
            if (!CLS_R90B.equals(factory.getReturnType().getName())) return false;
            f.getDeclaredField("c");
            f.getDeclaredField("d");
            factory.setAccessible(true);
            handles.add(mod.hook(factory).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override public Object intercept(Chain chain) throws Throwable {
                    if (!Integer.valueOf(SID).equals(chain.getArg(0))) return chain.proceed();
                    try {
                        Object adapter = chain.getThisObject();
                        // Selection may fetch its plugin before setSelectedMusicSource returns.
                        // Supply an inert proxy in that window, not a receiver for a native source.
                        if (adapter != null && otherSelected && !nativeSource && enabled())
                            return controller(cl, adapter);
                        Binding b = bind(adapter, cl);
                        if (b != null && b.enabledNow()) return b.proxy;
                    } catch (Throwable t) { Logs.d(TAG, "neg proxy failed: " + t); }
                    return chain.proceed(); // host exception propagates once, outside module catch
                }
            }));
            // f.b(observer, sid) can run after the first INFO. Check actual vector contents.
            for (Method m : f.getDeclaredMethods()) {
                if (!"b".equals(m.getName()) || m.getParameterCount() != 2
                        || m.getParameterTypes()[1] != int.class || m.getParameterTypes()[0].isPrimitive()) continue;
                try {
                    m.setAccessible(true);
                    handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                        @Override public Object intercept(Chain chain) throws Throwable {
                            Object result = chain.proceed();
                            try {
                                if (Integer.valueOf(SID).equals(chain.getArg(1))) {
                                    Binding b = bind(chain.getThisObject(), cl);
                                    if (b != null) b.observerAdded();
                                }
                            } catch (Throwable ignored) { }
                            return result;
                        }
                    }));
                } catch (Throwable ignored) { }
            }
            return true;
        } catch (Throwable t) {
            Logs.w(TAG, "neg compose unavailable: " + t);
            return false;
        }
    }

    // The host can retain a proxy. Do not pin a receiver, context, adapter or cover service.
    private static final class Controller implements InvocationHandler {
        private final WeakReference<Object> adapter;
        Controller(Object f) { adapter = new WeakReference<>(f); }

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                if (method.getName().equals("toString")) return "FKMediaNegController";
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("equals")) return args != null && args.length > 0 && proxy == args[0];
            }
            Binding b = active;
            try {
                Object f = adapter.get();
                if (f != null && b == null && !otherSelected && enabled())
                    b = bind(f, f.getClass().getClassLoader());
                if (f != null && b != null && b.adapter.get() == f && b.enabledNow()) {
                    String name = method.getName();
                    if ("next".equals(name) && method.getParameterCount() == 0) {
                        Transport.ctrl(b.context, Transport.CMD_NEXT, Transport.SRC_NEGSCREEN);
                        b.replay.postDelayed(b::reconnect, 1200);
                    } else if ("pause".equals(name) && method.getParameterCount() == 0)
                        Transport.ctrl(b.context, Transport.CMD_PAUSE, Transport.SRC_NEGSCREEN);
                    else if ("d".equals(name) && method.getParameterCount() == 0)
                        Transport.ctrl(b.context, Transport.CMD_PREV, Transport.SRC_NEGSCREEN);
                    else if ("g".equals(name) && method.getParameterCount() == 1) {
                        Transport.ctrl(b.context, Transport.CMD_TOGGLE, Transport.SRC_NEGSCREEN);
                        // 负一屏的播放键在无会话时会冷启 MeiloX：立刻在 600ms/1500ms 后重连新会话拿数据。
                        b.replay.postDelayed(b::reconnect, 600);
                        b.replay.postDelayed(b::reconnect, 1500);
                        b.replay.postDelayed(b::reconnect, 2600);
                    }
                    else if ("b".equals(name) && method.getParameterCount() == 1
                            && args != null && args[0] instanceof String)
                        Transport.ctrl(b.context, Transport.CMD_FAVOR, Transport.SRC_NEGSCREEN);
                    else if ("h".equals(name) && method.getParameterCount() == 1) b.request(FULL);
                    else if ("e".equals(name) && method.getParameterCount() == 0) b.request(TIME);
                    else if ("release".equals(name) && method.getParameterCount() == 0) b.release();
                    // l(String) is lyrics; f/i/k register callbacks; a/j/c are page or playlist
                    // actions this proxy cannot faithfully implement and therefore must not guess.
                }
            } catch (Throwable t) { Logs.d(TAG, "neg proxy failed: " + t); }
            if (!method.getReturnType().isPrimitive()) return null;
            if (method.getReturnType() == boolean.class) return false;
            if (method.getReturnType() == int.class) return 0;
            if (method.getReturnType() == long.class) return 0L;
            if (method.getReturnType() == float.class) return 0f;
            if (method.getReturnType() == double.class) return 0d;
            if (method.getReturnType() == byte.class) return (byte) 0;
            if (method.getReturnType() == short.class) return (short) 0;
            if (method.getReturnType() == char.class) return (char) 0;
            return null;
        }
    }

    private static Context contextOf(Object f) {
        Context app = appContext();
        if (app != null || f == null) return app;
        try {
            for (Field field : f.getClass().getDeclaredFields()) {
                if (!Context.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                Object value = field.get(f);
                if (value instanceof Context) return (Context) value;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static volatile Context sApp;

    private static Context appContext() {
        Context c = sApp;
        if (c != null) return c;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object app = at.getMethod("getApplication").invoke(th);
                if (app instanceof Context) {
                    sApp = (Context) app;
                    return sApp;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean enabled(Context ctx) {
        Context c = ctx == null ? appContext() : ctx;
        boolean on = c != null && Config.negscreen(c);
        if (!on) {
            synchronized (LOCK) { detachLocked(); otherSelected = false; nativeSource = false; }
        }
        return on;
    }

    private static boolean enabled() { return enabled(null); }
}
