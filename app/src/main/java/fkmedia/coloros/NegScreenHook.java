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
import java.util.concurrent.ConcurrentHashMap;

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
 *   2. 在 f.e(int) 里，sid=99 时返回一个 r90.b 代理：next/pause/e(播放) 转给 system_server 的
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
        hookSourceList(mod, cl, handles);
        hookMusicDataManager(mod, cl, handles);
        hookActiveMusicSource(mod, cl, handles);
        hookSetSelectedSource(mod, cl, handles);
        hookComposeFactory(mod, cl, handles);
        hookSourceAdapter(mod, cl, handles);
        hookCardButtons(mod, cl, handles);
        hookEventUpdate(mod, cl, handles);
        hookCoverLoader(mod, cl, handles);
        hookPkgDiag(mod, cl, handles);
    }

    /** 诊断：看负一屏进程里有没有在按白名单音乐包名查「是否安装」。 */
    private static void hookPkgDiag(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> apm = Class.forName("android.app.ApplicationPackageManager", false, cl);
            Method m = apm.getDeclaredMethod("getPackageInfo", String.class, int.class);
            m.setAccessible(true);
            handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    try {
                        Object p = chain.getArg(0);
                        if (p instanceof String) {
                            String s0 = (String) p;
                            if (s0.contains("music") || s0.contains("heytap") || s0.contains("meilox")) {
                                Logs.d(TAG, "neg getPackageInfo(" + s0 + ")");
                            }
                        }
                    } catch (Throwable ignored) { }
                    return chain.proceed();
                }
            }));
            Logs.i(TAG, "neg screen: hooked getPackageInfo (diag)");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook getPackageInfo failed: " + t);
        }
    }

    /**
     * 负一屏的封面加载器 y90.c$a.call()：它会先按 md5(url) 找本地缓存，
     * 命中就 decodeFile → y90.c.b(ctx,bmp) 生成模糊背景 → 返回 Pair(coverUri, bgUri)。
     * 我们把封面 JPEG 预先写到它的缓存路径（coverFileFor），所以这里不需要干预，
     * 只要对我们的 url 打个日志、照常 proceed 即可（模糊交给原厂）。
     */
    private static void hookCoverLoader(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> c = Class.forName("y90.c$a", false, cl);
            // 诊断：看 q90.b 有没有真的去 new 这个 Callable（拿封面）
            try {
                java.lang.reflect.Constructor<?> ctor =
                        c.getDeclaredConstructor(Context.class, String.class);
                ctor.setAccessible(true);
                handles.add(mod.hook(ctor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        try {
                            Object u = chain.getArg(1);
                            if (u instanceof String && ((String) u).startsWith("fkmedia://cover")) {
                                String diag = "";
                                try {
                                    Class<?> yc = Class.forName("y90.c", false, cl);
                                    Field eh = yc.getDeclaredField("e");
                                    eh.setAccessible(true);
                                    Field ds = yc.getDeclaredField("d");
                                    ds.setAccessible(true);
                                    Object hdl = eh.get(null);
                                    Object set = ds.get(null);
                                    boolean inSet = false;
                                    try { inSet = (Boolean) set.getClass()
                                            .getMethod("contains", Object.class).invoke(set, u); }
                                    catch (Throwable ignored) { }
                                    Field hh = yc.getDeclaredField("h");
                                    hh.setAccessible(true);
                                    diag = " handler=" + (hdl != null) + " inSet=" + inSet
                                            + " hSame=" + String.valueOf(u).equals(hh.get(null));
                                } catch (Throwable t) {
                                    diag = " diagFailed=" + t;
                                }
                                Logs.d(TAG, "neg coverLoader ctor url=" + u + diag);
                            }
                        } catch (Throwable ignored) { }
                        return chain.proceed();
                    }
                }));
            } catch (Throwable t) {
                Logs.d(TAG, "neg coverLoader ctor hook failed: " + t);
            }
            for (Method m : c.getDeclaredMethods()) {
                if (!"call".equals(m.getName()) || m.getParameterCount() != 0) continue;
                Logs.d(TAG, "neg coverLoader hooking method " + m + " synth=" + m.isSynthetic());
                m.setAccessible(true);
                handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        boolean mine = false;
                        try {
                            Object self = chain.getThisObject();
                            Logs.d(TAG, "neg coverLoader call() entered url="
                                    + fieldByName(self, "b"));
                        } catch (Throwable ignored) { }
                        try {
                            Object self = chain.getThisObject();
                            Field uf = self.getClass().getDeclaredField("b");
                            uf.setAccessible(true);
                            Object url = uf.get(self);
                            mine = url instanceof String
                                    && ((String) url).startsWith("fkmedia://cover");
                        } catch (Throwable t) {
                            Logs.d(TAG, "neg coverLoader pre failed: " + t);
                        }
                        Object res = null;
                        try {
                            res = chain.proceed();
                        } catch (Throwable t) {
                            Logs.d(TAG, "neg coverLoader proceed threw: " + t
                                    + " cause=" + t.getCause());
                            throw t;
                        }
                        if (mine) {
                            Object a = null, b = null;
                            try {
                                a = res.getClass().getMethod("d").invoke(res);
                                b = res.getClass().getMethod("e").invoke(res);
                            } catch (Throwable ignored) { }
                            Logs.d(TAG, "neg coverLoader result -> first=" + a + " second=" + b
                                    + " resClass=" + (res == null ? "null" : res.getClass().getName()));
                        }
                        return res;
                    }
                }));
            }
            Logs.i(TAG, "neg screen: hooked cover loader y90.c$a.call");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook cover loader failed: " + t);
        }
    }

    /** File → content:// uri（负一屏 y90.c.g 用它的 FileProvider 生成，并给外部包授权）。 */
    private static Object toContentUri(ClassLoader cl, Object file) {
        try {
            Class<?> yc = Class.forName("y90.c", false, cl);
            Method g = null;
            for (Method m : yc.getDeclaredMethods()) {
                if ("g".equals(m.getName()) && m.getParameterCount() == 3) { g = m; break; }
            }
            if (g == null) return null;
            g.setAccessible(true);
            return g.invoke(null, file, sCtx, java.util.Collections.emptyList());
        } catch (Throwable t) {
            Logs.d(TAG, "neg toContentUri failed: " + t);
            return null;
        }
    }

    private static Object coverFile(String coverUrl) {
        try {
            java.io.File f = coverFileFor(coverUrl);
            if (f == null) return null;
            return f.exists() && f.length() > 0 ? f : null;
        } catch (Throwable t) {
            Logs.d(TAG, "neg coverFile failed: " + t);
            return null;
        }
    }

    /**
     * 构造 kotlin.Pair —— 不能用 Class.forName("kotlin.Pair")：负一屏里 Pair 被 R8 改名成 sy0 之类，
     * 所以从已有的 Pair 实例（y90.c 的静态缓存 i 字段里就有）拿它的运行时 Class。
     */
    private static Object kotlinPair(ClassLoader cl, Object a, Object b) throws Exception {
        Class<?> pc = null;
        try {
            Class<?> yc = Class.forName("y90.c", false, cl);
            for (Field fd : yc.getDeclaredFields()) {
                if ("i".equals(fd.getName())) {
                    fd.setAccessible(true);
                    Object ex = fd.get(null);
                    if (ex != null) pc = ex.getClass();
                    break;
                }
            }
        } catch (Throwable ignored) { }
        if (pc == null) pc = Class.forName("kotlin.Pair", false, cl);
        return pc.getConstructor(Object.class, Object.class).newInstance(a, b);
    }

    /** 诊断：MusicDataManager.onMusicEventUpdate(sid, ?, MusicEvent) 是否被调、sid 是否匹配。 */
    private static void hookEventUpdate(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> c = Class.forName(CLS_DATA_MGR, false, cl);
            for (Method m : c.getDeclaredMethods()) {
                if ("onMusicEventUpdate".equals(m.getName()) && m.getParameterCount() == 3) {
                    m.setAccessible(true);
                    handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                        @Override
                        public Object intercept(Chain chain) throws Throwable {
                            try {
                                Object a0 = chain.getArg(0);
                                Object a2 = chain.getArg(2);
                                Logs.d(TAG, "neg onMusicEventUpdate sid=" + a0 + " event="
                                        + (a2 == null ? null : a2.getClass().getSimpleName()));
                            } catch (Throwable ignored) { }
                            return chain.proceed();
                        }
                    }));
                    Logs.i(TAG, "neg screen: hooked onMusicEventUpdate");
                    return;
                }
            }
            Logs.w(TAG, "neg screen: onMusicEventUpdate not found");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook onMusicEventUpdate failed: " + t);
        }
    }

    /**
     * 负一屏进程：监听 system_server 回的 ACTION_INFO 广播（当前播放信息），
     * 用它构造 MusicEvent 分发给 compose.f 里 sid=99 的 observer。
     */
    private static void registerInfoReceiver(Context ctx) {
        try {
            if (ctx == null) ctx = appContext();
            if (ctx == null) { Logs.w(TAG, "neg screen: no ctx for info receiver"); return; }
            sCtx = ctx;
            if (sInfoRecv != null) return;
            android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent it) {
                    try {
                        onInfoReceived(it);
                    } catch (Throwable t) {
                        Logs.d(TAG, "neg onInfoReceived failed: " + t);
                    }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter(Transport.ACTION_INFO);
            try {
                ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            } catch (Throwable t) {
                ctx.registerReceiver(r, f);
            }
            sInfoRecv = r;
            Logs.i(TAG, "neg screen: info receiver registered");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: register info receiver failed: " + t);
        }
    }

    private static Object sInfoRecv;
    /** 负一屏进程的 Context（f.e(99)/setSelectedMusicSource 时记下，用于写封面文件）。 */
    private static volatile Context sCtx;
    /** 最近一次见过的 compose.f 实例（用于分发给 observer） */
    private static volatile Object sAdapterF;
    private static ClassLoader sCl;

    private static void onInfoReceived(Intent it) {
        if (it == null) return;
        Object f = sAdapterF;
        ClassLoader cl = sCl;
        if (f == null || cl == null) { Logs.d(TAG, "neg info: no adapter f"); return; }
        int st = it.getIntExtra(Transport.EXTRA_STATE, -1);
        String title = it.getStringExtra(Transport.EXTRA_TITLE);
        String artist = it.getStringExtra(Transport.EXTRA_ARTIST);
        long dur = it.getLongExtra(Transport.EXTRA_DURATION, 0);
        long pos = it.getLongExtra(Transport.EXTRA_POSITION, 0);
        Logs.d(TAG, "neg info: title=" + title + " artist=" + artist + " state=" + st);
        try {
            String cover = it.getStringExtra(Transport.EXTRA_COVER);
            byte[] art = it.getByteArrayExtra(Transport.EXTRA_ART);
            if (art != null && art.length > 0) saveCover(art, cover);
            // 原厂 y90.c$a.call() 会用 OkHttp 按 URL 下载封面（不是 http/https 直接抛异常），
            // 所以给它的 coverUrl 要是 http: 我们自己起个 127.0.0.1 的小服务把封面吐出去，
            // 下载/缓存/解码/模糊背景全部由原厂完成。
            String httpCover = coverToHttp(cover);
            Object song = buildSong(cl, title, artist, dur, pos, httpCover);
            if (song != null) {
                dispatchEvent(f, SID, EVENT_PLAY_SONG_CHANGED, newEvent(cl, "PlaySongChanged",
                        new Class<?>[]{song.getClass()}, new Object[]{song}));
            }
            dispatchEvent(f, SID, EVENT_PLAY_STATE_CHANGED, newEvent(cl, "PlayStateChanged",
                    new Class<?>[]{int.class}, new Object[]{mapPlayState(st)}));
            // 进度：data 观察者（f.c）收 MusicDataResult$SongTime(Pair<curTime, duration>)
            try {
                Object stRes = buildSongTime(cl, pos, dur);
                if (stRes != null) dispatchData(f, SID, DATA_SONG_TIME, stRes);
            } catch (Throwable t) {
                Logs.d(TAG, "neg songTime dispatch failed: " + t);
            }
        } catch (Throwable t) {
            Logs.d(TAG, "neg info dispatch failed: " + t);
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

    /**
     * 把封面 JPEG 写到负一屏自己的 files/image（同 uid，能写；FileProvider 也只放行 image/ 目录）。
     * 文件名按 coverUrl 的 md5 区分：换歌后 URI 跟着变，图片加载库才会重新加载
     * （固定文件名会被按 URI 缓存 → 封面不刷新）。
     */
    // ---------- 本地封面 HTTP 服务（只给原厂 OkHttp 下载用） ----------

    private static final java.util.Map<String, byte[]> sCovers =
            new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
    private static volatile int sHttpPort = -1;

    /** 把我们的 fkmedia://cover/... 换成 http://127.0.0.1:<port>/<md5>.jpg。 */
    private static String coverToHttp(String cover) {
        try {
            if (cover == null || !cover.startsWith("fkmedia://cover")) return cover;
            if (sHttpPort < 0) startCoverServer();
            if (sHttpPort <= 0) return cover;
            return "http://127.0.0.1:" + sHttpPort + "/" + md5(cover) + ".jpg";
        } catch (Throwable t) {
            Logs.d(TAG, "neg coverToHttp failed: " + t);
            return cover;
        }
    }

    private static synchronized void startCoverServer() {
        if (sHttpPort >= 0) return;
        try {
            // 固定端口：URL 稳定 → 原厂 OkHttp 的封面缓存（按 URL 的 md5 命名）重启后仍然命中，
            // 不用重新下载。绑不上（被占）再退回随机端口。
            java.net.ServerSocket ss = null;
            try {
                ss = new java.net.ServerSocket(48765, 8,
                        java.net.InetAddress.getByName("127.0.0.1"));
            } catch (Throwable ignored) { }
            if (ss == null) {
                ss = new java.net.ServerSocket(0, 8,
                        java.net.InetAddress.getByName("127.0.0.1"));
            }
            final java.net.ServerSocket ssF = ss;
            sHttpPort = ssF.getLocalPort();
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        java.net.Socket s = null;
                        try {
                            s = ssF.accept();
                            serve(s);
                        } catch (Throwable t) {
                            Logs.d(TAG, "neg cover http accept failed: " + t);
                        } finally {
                            try { if (s != null) s.close(); } catch (Throwable ignored) { }
                        }
                    }
                }
            }, "fkmedia-cover-http");
            th.setDaemon(true);
            th.start();
            Logs.i(TAG, "neg cover http server on 127.0.0.1:" + sHttpPort);
        } catch (Throwable t) {
            sHttpPort = -1;
            Logs.w(TAG, "neg cover http server failed: " + t);
        }
    }

    private static void serve(java.net.Socket s) throws Exception {
        s.setSoTimeout(2000);
        java.io.InputStream in = s.getInputStream();
        java.io.OutputStream out = s.getOutputStream();
        // 读请求行
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\n' && line.length() < 512) line.append((char) b);
        String request = line.toString().trim();
        String path = "/";
        String[] parts = request.split(" ");
        if (parts.length >= 2) path = parts[1];
        String key = path.startsWith("/") ? path.substring(1) : path;
        int dot = key.indexOf('.');
        if (dot > 0) key = key.substring(0, dot);
        byte[] body = sCovers.get(key);
        if (body == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .getBytes("US-ASCII"));
            out.flush();
            Logs.d(TAG, "neg cover http 404 " + key);
            return;
        }
        String head = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("US-ASCII"));
        out.write(body);
        out.flush();
        Logs.d(TAG, "neg cover http 200 " + key + " " + body.length + "B");
    }

    private static void saveCover(byte[] art, String coverUrl) {
        try {
            if (coverUrl != null && coverUrl.startsWith("fkmedia://cover")) {
                sCovers.put(md5(coverUrl), art);
            }
            java.io.File f = coverFileFor(coverUrl);
            if (f == null) { Logs.d(TAG, "neg saveCover: no ctx"); return; }
            java.io.FileOutputStream o = new java.io.FileOutputStream(f);
            o.write(art);
            o.close();
            Logs.d(TAG, "neg saveCover " + art.length + " bytes -> " + f.getName());
        } catch (Throwable t) {
            Logs.d(TAG, "neg saveCover failed: " + t);
        }
    }


    private static String md5(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                String h = Integer.toHexString(b & 0xff);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Throwable t) {
            return String.valueOf(s.hashCode());
        }
    }

    private static Object buildSong(ClassLoader cl, String title, String artist, long dur, long pos,
                                    String cover) {
        try {
            java.lang.reflect.Constructor<?> ctor = Class.forName(
                    "com.oplus.assistantscreen.card.supermusic.plugin.service.api.Song",
                    false, cl).getConstructor(
                    String.class, int.class, String.class, String.class, String.class,
                    int.class, long.class, long.class, java.util.List.class);
            String t = title == null ? "" : title;
            String a = artist == null ? "" : artist;
            return ctor.newInstance(String.valueOf(t.hashCode()), 0, t, a,
                    cover == null ? "" : cover, 0,
                    Math.max(dur, 0), Math.max(pos, 0), java.util.Collections.emptyList());
        } catch (Throwable t) {
            Logs.d(TAG, "neg buildSong failed: " + t);
            return null;
        }
    }

    /** 数据事件码：MusicDataType.DATA_SONG_TIME */
    private static final int DATA_SONG_TIME = 0x100;

    /** MusicDataResult$SongTime(kotlin.Pair(curTime:Long, duration:Long)) */
    private static Object buildSongTime(ClassLoader cl, long cur, long dur) {
        try {
            Object pair = kotlinPair(cl,
                    Long.valueOf(Math.max(cur, 0)), Long.valueOf(Math.max(dur, 0)));
            Class<?> sc = Class.forName(
                    "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicDataResult$SongTime",
                    false, cl);
            for (java.lang.reflect.Constructor<?> ctor : sc.getConstructors()) {
                if (ctor.getParameterCount() == 1) {
                    return ctor.newInstance(pair);
                }
            }
            return null;
        } catch (Throwable t) {
            Logs.d(TAG, "neg buildSongTime failed: " + t);
            return null;
        }
    }

    /** 只发给 data 观察者（f 的字段 c 这张 map）。 */
    private static void dispatchData(Object f, int sid, int dataCode, Object result) {
        try {
            if (f == null) return;
            Field fd = f.getClass().getDeclaredField("c");
            fd.setAccessible(true);
            Object map = fd.get(f);
            if (!(map instanceof java.util.Map)) return;
            Object vec = ((java.util.Map<?, ?>) map).get(sid);
            if (!(vec instanceof Iterable)) return;
            for (Object o : (Iterable<?>) vec) {
                try {
                    Method inv = o.getClass().getMethod("invoke", Object.class, Object.class);
                    inv.setAccessible(true);
                    inv.invoke(o, dataCode, result);
                } catch (Throwable t) {
                    Logs.d(TAG, "neg dispatchData invoke failed: " + t);
                }
            }
            Logs.d(TAG, "neg dispatchData code=" + dataCode + " -> result="
                    + result.getClass().getSimpleName());
        } catch (Throwable t) {
            Logs.d(TAG, "neg dispatchData failed: " + t);
        }
    }

    private static Object newEvent(ClassLoader cl, String simpleName, Class<?>[] types, Object[] args)
            throws Exception {
        Class<?> c = Class.forName(
                "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicEvent$" + simpleName,
                false, cl);
        return c.getConstructor(types).newInstance(args);
    }

    /**
     * 事件分发的两个参数是 (事件码, MusicEvent)，不是 (sid, MusicEvent)：
     * sid 在注册 observer 时已捕获进 lambda 里（f.b(l, sid) 时），
     * 这里只需要按 sid 取到 observer 再传事件码。
     */
    @SuppressWarnings("unchecked")
    private static void dispatchEvent(Object f, int sid, int eventCode, Object event) {
        try {
            if (f == null) return;
            for (Field fd : f.getClass().getDeclaredFields()) {
                if (fd.getType() != java.util.concurrent.ConcurrentHashMap.class) continue;
                fd.setAccessible(true);
                Object map = fd.get(f);
                if (!(map instanceof java.util.Map)) continue;
                Object vec = ((java.util.Map<?, ?>) map).get(sid);
                if (!(vec instanceof Iterable)) continue;
                int cnt = 0;
                for (Object o : (Iterable<?>) vec) {
                    cnt++;
                    Logs.d(TAG, "neg dispatch observer " + o.getClass().getName());
                    // 不能用 instanceof kotlin.jvm.functions.Function2：
                    // 模块的 classloader 与负一屏的 classloader 不同，同一个 Kotlin 接口会被看作不同类型。
                    // 直接反射找 invoke(Object, Object) 调，跨 classloader 也能通。
                    try {
                        Method inv = o.getClass().getMethod("invoke", Object.class, Object.class);
                        inv.setAccessible(true);
                        inv.invoke(o, eventCode, event);
                    } catch (Throwable t) {
                        Throwable c1 = t.getCause() != null ? t.getCause() : t;
                        Logs.d(TAG, "neg dispatch invoke failed: " + t + " cause=" + c1);
                    }
                }
                Logs.d(TAG, "neg dispatch " + event.getClass().getSimpleName()
                        + " map=" + fd.getName() + " observers=" + cnt);
            }
        } catch (Throwable t) {
            Logs.d(TAG, "neg dispatch failed: " + t);
        }
        // directEvent 是兜底：observer 分发已生效（日志 neg onMusicEventUpdate sid=99）就不再重复调，
        // 否则同一条事件会被消费两次，负一屏会重复刷新/循环。
    }

    /** 兜底：observer 分发没命中时，直接反射 MusicDataManager.onMusicEventUpdate(sid, eventCode, event)。 */
    private static void directEvent(int eventCode, Object event) {
        try {
            ClassLoader cl = sCl;
            if (cl == null) return;
            Class<?> mgrCls = Class.forName(CLS_DATA_MGR, false, cl);
            Field inst = mgrCls.getDeclaredField("instance");
            inst.setAccessible(true);
            Object mgr = inst.get(null);
            if (mgr == null) return;
            Method m = mgrCls.getDeclaredMethod("onMusicEventUpdate",
                    int.class, int.class, Class.forName(
                            "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicEvent",
                            false, cl));
            m.setAccessible(true);
            m.invoke(mgr, SID, eventCode, event);
            Logs.d(TAG, "neg direct onMusicEventUpdate code=" + eventCode
                    + " event=" + event.getClass().getSimpleName());
        } catch (Throwable t) {
            Logs.d(TAG, "neg direct failed: " + t);
        }
    }

    /** 诊断：负一屏卡片按钮 playNext/playPre 是否被按。 */
    private static void hookCardButtons(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> c = Class.forName(
                    "com.oplus.assistantscreen.card.supermusic.provider.MusicAggregateCardDelegate", false, cl);
            for (Method m : c.getDeclaredMethods()) {
                if (("playNext".equals(m.getName()) || "playPre".equals(m.getName()))
                        && m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    final String nm = m.getName();
                    handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                        @Override
                        public Object intercept(Chain chain) throws Throwable {
                            try {
                                Logs.i(TAG, "neg screen: card button " + nm);
                                Object self = chain.getThisObject();
                                Object data = fieldOfType(self, "com.oplus.assistantscreen.card.supermusic.data.MusicCardData");
                                if (data != null) {
                                    Object src = data.getClass().getMethod("getMusicSource").invoke(data);
                                    Logs.d(TAG, "neg screen: card source=" + pkgOf(src));
                                }
                            } catch (Throwable ignored) { }
                            return chain.proceed();
                        }
                    }));
                }
            }
            Logs.i(TAG, "neg screen: hooked card buttons");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook card buttons failed: " + t);
        }
    }

    private static Object fieldOfType(Object obj, String typeName) {
        try {
            for (Field f : obj.getClass().getDeclaredFields()) {
                if (typeName.equals(f.getType().getName())) {
                    f.setAccessible(true);
                    return f.get(obj);
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** src（bean MusicSource）是不是我们自己那个 FKMedia 源（appPackage 或 id）。 */
    private static boolean isSelf(Object src) {
        if (src == null) return false;
        try {
            Object id = src.getClass().getMethod("getId").invoke(src);
            if (id instanceof Number && ((Number) id).intValue() == SID) return true;
        } catch (Throwable ignored) { }
        return "com.neoruaa.meilox".equals(pkgOf(src));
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
                    Object src = null;
                    boolean me = false;
                    Context ctx = null;
                    try {
                        src = chain.getArg(0);
                        Logs.d(TAG, "neg screen: setSelectedMusicSource(" + pkgOf(src) + ")");
                        // 切到 FKMedia 时，负一屏未必会再去调 f.e(99)（取决于 UI 时机），
                        // 这里主动记住 compose.f 实例并要一次当前播放信息，保证卡片能刷新。
                        Object mgr = chain.getThisObject();
                        Object f = null;
                        for (Field fld : mgr.getClass().getDeclaredFields()) {
                            if ("musicProxy".equals(fld.getName())) {
                                fld.setAccessible(true);
                                f = fld.get(mgr);
                                break;
                            }
                        }
                        if (f != null) {
                            sAdapterF = f;
                            sCl = cl;
                            ctx = contextOf(f);
                            registerInfoReceiver(ctx);
                        }
                        me = isSelf(src);
                    } catch (Throwable ignored) { }
                    // proceed 只能调一次（异常路径里再调一次会让 setSelectedMusicSource 执行两遍）
                    Object r = chain.proceed();
                    try {
                        if (me && ctx != null) Transport.reqInfo(ctx, SID);
                    } catch (Throwable ignored) { }
                    return r;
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
                            if (enabled()) appendSelf(ret, cl);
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
                        Logs.d(TAG, "neg screen: getMusicSourceList -> " + (ret == null ? null : ret.getClass().getSimpleName()));
                        if (enabled()) appendSelf(ret, cl);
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

    /** 往返回的列表里追加 FKMedia 的 MusicSource（bean）；已有则跳过。 */
    private static void appendSelf(Object ret, ClassLoader cl) throws Exception {
        if (!(ret instanceof List)) return;
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) ret;
        for (Object o : list) {
            if (o == null) continue;
            try {
                Object pkg = o.getClass().getMethod("getAppPackage").invoke(o);
                if (Transport.PKG.equals(pkg)) return;
            } catch (Throwable ignored) { }
        }
        Class<?> bean = Class.forName(CLS_BEAN, false, cl);
        Constructor<?> ctor = bean.getConstructor(int.class, String.class, int.class, String.class,
                boolean.class, boolean.class, boolean.class, boolean.class, List.class);
        Object item = ctor.newInstance(SID, NAME, 0, Transport.PKG, true, true, true, true,
                java.util.Collections.emptyList());
        list.add(item);
        Logs.i(TAG, "neg screen: FKMedia source appended");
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
            final Class<?> mgrCls = mgr;
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Logs.d(TAG, "neg screen: getActiveMusicSource called");
                    Object ret = chain.proceed();
                    try {
                        if (!enabled()) return ret;
                        if (ret != null && Transport.PKG.equals(pkgOf(ret))) return ret;
                        // 只有「用户选中的音源就是 FKMedia」时才把活动源判成 FKMedia；
                        // 用户切到 OPPO 音乐等别的源时要尊重用户选择（否则会被强行切回去）。
                        Object cur = fieldByName(chain.getThisObject(), "mCurrentSelectedSource");
                        boolean curIsSelf = cur != null && Transport.PKG.equals(pkgOf(cur));
                        if (!curIsSelf) {
                            Logs.d(TAG, "neg screen: active source keep " + pkgOf(ret)
                                    + " (selected=" + pkgOf(cur) + ")");
                            return ret;
                        }
                        Object self = findSelf(mgrCls, chain.getThisObject(), cl);
                        if (self != null && hasMeiloxSession(chain.getThisObject(), cl)) {
                            Logs.d(TAG, "neg screen: active source -> FKMedia (was " + pkgOf(ret) + ")");
                            return self;
                        }
                        Logs.d(TAG, "neg screen: active source keep " + pkgOf(ret) + " self=" + (self != null));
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
            for (Field f : obj.getClass().getDeclaredFields()) {
                if (name.equals(f.getName())) {
                    f.setAccessible(true);
                    return f.get(obj);
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static String pkgOf(Object src) {
        try {
            Object v = src.getClass().getMethod("getAppPackage").invoke(src);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从 MusicDataManager 的音源列表里找到 FKMedia 的 MusicSource 对象。 */
    private static Object findSelf(Class<?> mgrCls, Object mgr, ClassLoader cl) {
        try {
            Method getter = mgrCls.getDeclaredMethod("getMusicSourceList");
            getter.setAccessible(true);
            Object list = getter.invoke(mgr);
            if (list instanceof List) {
                for (Object o : (List<?>) list) {
                    if (o != null && Transport.PKG.equals(pkgOf(o))) return o;
                }
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> bean = Class.forName(CLS_BEAN, false, cl);
            Constructor<?> ctor = bean.getConstructor(int.class, String.class, int.class, String.class,
                    boolean.class, boolean.class, boolean.class, boolean.class, List.class);
            return ctor.newInstance(SID, NAME, 0, Transport.PKG, true, true, true, true,
                    java.util.Collections.emptyList());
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
            int n = 0;
            boolean found = false;
            for (Object mc : (List<?>) list) {
                if (mc == null) continue;
                n++;
                try {
                    Object pkg = mc.getClass().getMethod("getPackageName").invoke(mc);
                    if (Transport.PKG.equals(pkg)) found = true;
                } catch (Throwable ignored) { }
            }
            Logs.d(TAG, "neg screen: hasMeiloxSession n=" + n + " found=" + found);
            return found;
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
            Object list = data.getClass().getMethod("getMusicSourceList").invoke(data);
            if (!(list instanceof List)) return false;
            List<?> l = (List<?>) list;
            if (pos < 0 || pos >= l.size()) return false;
            return Transport.PKG.equals(pkgOf(l.get(pos)));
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
        try {
            return ctx.getPackageManager().getApplicationIcon("FKMedia.coloros");
        } catch (Throwable t) {
            try {
                android.content.Context c2 = ctx.createPackageContext("FKMedia.coloros",
                        android.content.Context.CONTEXT_IGNORE_SECURITY);
                return c2.getPackageManager().getApplicationIcon(c2.getApplicationInfo());
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    // ---------- 2) f.e(sid)：sid=99 → 返回代理控制器 ----------

    private static void hookComposeFactory(XposedEntry mod, final ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> f = Class.forName(CLS_COMPOSE, false, cl);
            for (Method m : f.getDeclaredMethods()) {
                if (!"e".equals(m.getName()) || m.getParameterCount() != 1
                        || m.getParameterTypes()[0] != int.class) {
                    continue;
                }
                m.setAccessible(true);
                handles.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                    @Override
                    public Object intercept(Chain chain) throws Throwable {
                        int sid = ((Number) chain.getArg(0)).intValue();
                        if (sid != SID) return chain.proceed();
                        try {
                            Logs.d(TAG, "neg screen: f.e(99) called");
                            sAdapterF = chain.getThisObject();
                            sCl = cl;
                            Context ctx = contextOf(chain.getThisObject());
                            registerInfoReceiver(ctx);
                            if (!enabled(ctx)) return chain.proceed();
                            return proxy(cl, ctx, chain.getThisObject());
                        } catch (Throwable t) {
                            Logs.w(TAG, "neg screen: proxy failed: " + t);
                            return chain.proceed();
                        }
                    }
                }));
                Logs.i(TAG, "neg screen: hooked f.e(int) for sid=" + SID);
                return;
            }
            Logs.w(TAG, "neg screen: f.e(int) not found");
        } catch (Throwable t) {
            Logs.w(TAG, "neg screen: hook f.e failed: " + t);
        }
    }

    // ---------- r90.b 代理 ----------

    private static volatile Object sProxy;
    private static volatile Object sProxyFor;

    /** 缓存代理（r90.b 是无状态接口，每次 new Proxy 没必要）。 */
    private static Object proxy(ClassLoader cl, Context ctx, Object f) throws Exception {
        Object c = sProxy;
        if (c != null && sProxyFor == ctx) return c;
        synchronized (NegScreenHook.class) {
            if (sProxy != null && sProxyFor == ctx) return sProxy;
            Class<?> ib = Class.forName(CLS_R90B, false, cl);
            sProxy = Proxy.newProxyInstance(ib.getClassLoader(), new Class<?>[]{ib},
                    new Handler(ctx, f, cl));
            sProxyFor = ctx;
            return sProxy;
        }
    }

    private static final class Handler implements InvocationHandler {
        private volatile long lastE;
        private final Context ctx;
        private final Object f;
        private final ClassLoader cl;

        Handler(Context ctx, Object f, ClassLoader cl) {
            this.ctx = ctx;
            this.f = f;
            this.cl = cl;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("toString".equals(name)) return "FKMediaNegController";
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("equals".equals(name)) return args != null && args.length > 0 && proxy == args[0];
            Logs.d(TAG, "neg proxy call " + name + " (" + (args == null ? 0 : args.length) + ")");

            try {
                switch (name) {
                    case "next":
                        act(Transport.CMD_NEXT);
                        return null;
                    case "pause":
                        act(Transport.CMD_PAUSE);
                        return null;
                    case "d":   // 上一首（playPre 走 compose.b(f, sid, 1) → d()）
                        act(Transport.CMD_PREV);
                        return null;
                    case "g":   // playOrNot：负一屏的播放/暂停切换
                        act(Transport.CMD_TOGGLE);
                        return null;
                    case "b":   // favorOrNot：爱心/收藏
                        act(Transport.CMD_FAVOR);
                        return null;
                    case "e":   // reqCurrentPlayTime：每 ~950ms 的进度刷新，不是“播放”！
                        // 回 INFO 会 dispatch PlayStateChanged → 负一屏再调 e() → 循环；
                        // 所以这里限频，只做进度刷新用。
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastE > 1200) {
                            lastE = now;
                            pushPlayInfo(args);
                        }
                        return null;
                    case "h":   // reqPlayInfo：负一屏要当前播放信息 → 用 MediaController 通用数据回喂
                        pushPlayInfo(args);
                        return null;
                    default:
                        break;
                }
            } catch (Throwable t) {
                Logs.d(TAG, "neg proxy " + name + " failed: " + t);
            }
            Class<?> rt = method.getReturnType();
            if (rt == boolean.class) return Boolean.FALSE;
            if (rt == int.class) return 0;
            if (rt == long.class) return 0L;
            return null;
        }

        private void act(String cmd) {
            if (ctx == null) return;
            Transport.ctrl(ctx, cmd);
            Logs.i(TAG, "neg screen(proxy) -> " + cmd);
        }

        /** 负一屏请求当前播放信息：经 system_server 的 MediaController 读 metadata/state（跨进程，见 SystemHook.sendPlayInfo） */
        private void pushPlayInfo(Object[] args) {
            try {
                if (ctx == null) return;
                Transport.reqInfo(ctx, SID);
                Logs.d(TAG, "neg reqPlayInfo -> REQ_INFO sent");
            } catch (Throwable t) {
                Logs.d(TAG, "neg reqPlayInfo failed: " + t);
            }
        }

        /** 找 FKMedia 的活跃 MediaController（MediaSession 通用接口）。 */
        private android.media.session.MediaController findMeiloxController(Context ctx, ClassLoader cl) {
            try {
                if (ctx == null) return null;
                android.media.session.MediaSessionManager msm =
                        (android.media.session.MediaSessionManager) ctx.getSystemService("media_session");
                if (msm == null) return null;
                Object svc = Class.forName(CLS_LISTENER_SVC, false, cl);
                java.util.List<android.media.session.MediaController> list =
                        msm.getActiveSessions(componentName(ctx, svc));
                if (list == null) return null;
                for (android.media.session.MediaController mc : list) {
                    if (mc != null && Transport.PKG.equals(mc.getPackageName())) return mc;
                }
            } catch (Throwable t) {
                Logs.d(TAG, "neg findMeiloxController failed: " + t
                        + " ctx=" + (ctx == null ? null : ctx.getPackageName())
                        + " uid=" + (ctx == null ? -1 : ctx.getApplicationInfo().uid));
            }
            return null;
        }

        private android.content.ComponentName componentName(Context c, Object svcClass) {
            return new android.content.ComponentName(c, (Class<?>) svcClass);
        }

        /** 用 MediaController 的 metadata 构造负一屏的 api.Song。 */
        private Object buildSong(android.media.session.MediaController mc, ClassLoader cl) {
            try {
                android.media.MediaMetadata m = mc.getMetadata();
                if (m == null) return null;
                android.media.session.PlaybackState ps = mc.getPlaybackState();
                String title = m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                String artist = m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                String album = m.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM);
                long dur = m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION);
                long pos = ps != null ? ps.getPosition() : 0L;
                java.lang.reflect.Constructor<?> ctor = Class.forName(
                        "com.oplus.assistantscreen.card.supermusic.plugin.service.api.Song",
                        false, cl).getConstructor(
                        String.class, int.class, String.class, String.class, String.class,
                        int.class, long.class, long.class, java.util.List.class);
                return ctor.newInstance(
                        String.valueOf(title == null ? "" : title.hashCode()),
                        0,
                        title == null ? "" : title,
                        artist == null ? "" : artist,
                        "",
                        0,
                        dur > 0 ? dur : 0L,
                        pos > 0 ? pos : 0L,
                        java.util.Collections.emptyList());
            } catch (Throwable t) {
                Logs.d(TAG, "neg buildSong failed: " + t);
                return null;
            }
        }

        private int playState(android.media.session.MediaController mc) {
            try {
                android.media.session.PlaybackState ps = mc.getPlaybackState();
                int s = ps == null ? 0 : ps.getState();
                if (s == android.media.session.PlaybackState.STATE_PLAYING) return 1;   // MusicPlayState.STATE_PLAYING
                if (s == android.media.session.PlaybackState.STATE_PAUSED
                        || s == android.media.session.PlaybackState.STATE_STOPPED
                        || s == android.media.session.PlaybackState.STATE_BUFFERING
                        || s == android.media.session.PlaybackState.STATE_CONNECTING) return 2; // STATE_PAUSING
                return 0;  // STATE_IDLE
            } catch (Throwable t) {
                return 0;
            }
        }

        /** 构造 MusicEvent 子类。 */
        private Object newEvent(String simpleName, Class<?>[] types, Object[] args) throws Exception {
            Class<?> c = Class.forName(
                    "com.oplus.assistantscreen.card.supermusic.plugin.service.api.MusicEvent$" + simpleName,
                    false, cl);
            return c.getConstructor(types).newInstance(args);
        }

        /** 把 MusicEvent 分发给 compose.f 里 sid=99 的 observer（f.d 的 ConcurrentHashMap<sid, Vector<Function2>>）。 */
        @SuppressWarnings("unchecked")
        private void dispatch(int sid, Object event) {
            try {
                if (f == null) return;
                Field fd = f.getClass().getDeclaredField("d");
                fd.setAccessible(true);
                Object map = fd.get(f);
                if (!(map instanceof java.util.Map)) return;
                Object vec = ((java.util.Map<?, ?>) map).get(sid);
                if (vec == null) {
                    // 也可能注册的是别的 map（c）
                    for (Field ff : f.getClass().getDeclaredFields()) {
                        if (ff.getType() == java.util.concurrent.ConcurrentHashMap.class
                                && !ff.equals(fd)) {
                            ff.setAccessible(true);
                            Object m2 = ff.get(f);
                            if (m2 instanceof java.util.Map) {
                                Object v2 = ((java.util.Map<?, ?>) m2).get(sid);
                                if (v2 != null) { vec = v2; break; }
                            }
                        }
                    }
                }
                if (!(vec instanceof Iterable)) return;
                for (Object o : (Iterable<?>) vec) {
                    if (o instanceof kotlin.jvm.functions.Function2) {
                        ((kotlin.jvm.functions.Function2<Object, Object, Object>) o).invoke(sid, event);
                    }
                }
                Logs.d(TAG, "neg dispatch ok " + event.getClass().getSimpleName());
            } catch (Throwable t) {
                Logs.d(TAG, "neg dispatch failed: " + t);
            }
        }
    }

    // ---------- 工具 ----------

    /** f 实例里持有的 Context（字段名混淆过，这里按类型找一次并缓存）。 */
    private static Class<?> sCtxHolderClass;
    private static Field sCtxField;

    private static Context contextOf(Object f) {
        if (f == null) return null;
        try {
            if (sCtxHolderClass != f.getClass()) {
                Field found = null;
                for (Field fl : f.getClass().getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(fl.getType())) {
                        fl.setAccessible(true);
                        found = fl;
                        break;
                    }
                }
                sCtxField = found;
                sCtxHolderClass = f.getClass();
            }
            if (sCtxField != null) {
                Object v = sCtxField.get(f);
                if (v instanceof Context) return (Context) v;
            }
        } catch (Throwable ignored) { }
        return appContext();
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

    /** 总开关（传 null 时用 appContext 再试一次）。 */
    private static boolean enabled(Context ctx) {
        Context c = ctx != null ? ctx : appContext();
        if (c != null) Logs.refresh(c);
        return c == null || Config.enabled(c);
    }

    private static boolean enabled() {
        return enabled(null);
    }

    /**
     * 封面文件放到负一屏自己的「封面缓存」路径上，让原厂流程处理（含高斯模糊背景）：
     *   y90.c$a.call(): name = md5(url)+".tmp" → gc0.a.b(name) = dir/<md5(name)>.<ext(name)>
     *   缓存命中 → decodeFile → y90.c.b(ctx,bmp) 生成模糊背景 → 存 bg → 返回 Pair(coverUri, bgUri)
     * 我们只负责把封面图放到它要读的位置；模糊由原厂自己做。
     */
    private static java.io.File coverFileFor(String coverUrl) {
        Context ctx = sCtx;
        if (ctx == null) return null;
        java.io.File dir = new java.io.File(ctx.getFilesDir(), "image");
        if (!dir.exists()) dir.mkdirs();
        String name = md5(coverUrl == null ? "" : coverUrl) + ".tmp";   // v1.l(url) + ".tmp"
        return new java.io.File(dir, md5(name) + ".tmp");               // d(name) + "." + c(name)

    }
}
