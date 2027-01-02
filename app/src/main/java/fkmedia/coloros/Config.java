package fkmedia.coloros;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import java.util.HashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * One configuration owner: module's local SharedPreferences. Scoped processes
 * receive a coherent snapshot from system_server hook in Settings.Secure.
 * There is no fallback to a host's private prefs or a stale remote cache.
 * Missing initial config uses documented defaults; unreadable/malformed config
 * fails closed for enabled actions.
 */
public final class Config {
    public static final String PREFS = "fkmedia_prefs";
    public static final String K_ENABLE = "enable";
    public static final String K_CTRL_CENTER = "ctrl_center";
    public static final String K_XIAOBU = "xiaobu";
    public static final String K_NEGSCREEN = "negscreen";
    public static final String K_CARD_VISIBLE = "card_visible";
    public static final String K_DEBUG = "debug";
    public static final String K_ACTION_AT = "fkmedia_action_at";
    static final String[] KEYS = {K_ENABLE, K_CTRL_CENTER, K_XIAOBU,
            K_NEGSCREEN, K_CARD_VISIBLE, K_DEBUG};
    static final String SECURE_CONFIG = "fkmedia_config_v2";
    static final String SECURE_ACTION = "fkmedia_action_state_v2";

    private static volatile SharedPreferences testRemote;
    private static volatile Context hostContext;
    private static volatile boolean hookProcess;

    private Config() {}

    static void attach(XposedInterface i, Context host) {
        hostContext = host;
        testRemote = null;
        hookProcess = true;
        cache = null;
        registerObserver(host);
    }

    static void detach() {
        hookProcess = false;
        testRemote = null;
        hostContext = null;
        cache = null;
        unregisterObserver();
    }

    /** Snapshot cache: hot paths (onBindViewHolder / system_server hooks) must not
     *  hit SettingsProvider every call. Invalidated by the resolver observer;
     *  the TTL is only a safety net if the observer was not registered. */
    private static final long CACHE_TTL_MS = 5000;
    private static volatile Bundle cache;
    private static volatile long cacheAt;
    private static volatile android.database.ContentObserver observer;
    private static volatile Context observerContext;

    private static void registerObserver(Context host) {
        if (host == null || observer != null) return;
        try {
            final Context app = host.getApplicationContext() != null ? host.getApplicationContext() : host;
            android.database.ContentObserver o = new android.database.ContentObserver(
                    new android.os.Handler(android.os.Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) { cache = null; }
            };
            app.getContentResolver().registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SECURE_CONFIG), false, o);
            observerContext = app;
            observer = o;
        } catch (Throwable t) { /* TTL still bounds staleness */ }
    }

    private static void unregisterObserver() {
        android.database.ContentObserver o = observer;
        Context c = observerContext;
        observer = null;
        observerContext = null;
        if (o == null || c == null) return;
        try { c.getContentResolver().unregisterContentObserver(o); } catch (Throwable ignored) { }
    }

    /** Isolated unit tests only. No production remote preference authority is used. */
    static void attachForTest(SharedPreferences prefs) {
        hookProcess = true;
        hostContext = null;
        testRemote = prefs;
    }

    /** Module GUI only. Reads and writes the actual local owner. */
    public static SharedPreferences local(Context ctx) {
        if (ctx == null) return null;
        try { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
        catch (Throwable t) { return null; }
    }

    /** One coherent snapshot; null means unavailable or malformed, never "all enabled". */
    private static Bundle snapshot(Context ctx) {
        if (!hookProcess) return null;
        SharedPreferences test = testRemote;
        if (test != null) {
            try {
                Bundle b = new Bundle();
                Map<String, ?> all = test.getAll();
                if (all == null) return null;
                for (String k : KEYS) {
                    if (all.containsKey(k)) {
                        Object v = all.get(k);
                        b.putBoolean(k, v instanceof Boolean && (Boolean) v);
                    }
                }
                return b;
            } catch (Throwable t) { return null; }
        }
        Context c = ctx != null ? ctx : hostContext;
        if (c == null) return null;
        long now = android.os.SystemClock.elapsedRealtime();
        Bundle hit = cache;
        if (hit != null && now - cacheAt < CACHE_TTL_MS) return hit;
        try {
            String raw = android.provider.Settings.Secure.getString(c.getContentResolver(), SECURE_CONFIG);
            Bundle parsed = raw == null ? new Bundle() : parse(raw); // null raw: documented defaults
            if (parsed != null) { cache = parsed; cacheAt = now; }
            return parsed;
        } catch (Throwable t) { return null; }
    }

    private static Bundle parse(String raw) {
        if (raw == null || raw.length() > 512) return null;
        Map<String, Boolean> values = new HashMap<>();
        for (String part : raw.split(",", -1)) {
            String[] kv = part.split("=", -1);
            if (kv.length != 2 || !("1".equals(kv[1]) || "0".equals(kv[1]))) return null;
            boolean known = false;
            for (String k : KEYS) if (k.equals(kv[0])) { known = true; break; }
            if (!known || values.put(kv[0], "1".equals(kv[1])) != null) return null;
        }
        if (values.size() != KEYS.length) return null;
        Bundle b = new Bundle();
        for (String k : KEYS) b.putBoolean(k, values.get(k));
        return b;
    }

    public static String encode(Context localContext) {
        StringBuilder out = new StringBuilder();
        for (String k : KEYS) {
            if (out.length() > 0) out.append(',');
            out.append(k).append('=').append(storedBool(localContext, k, defaultOf(k)) ? '1' : '0');
        }
        return out.toString();
    }

    private static boolean defaultOf(String key) {
        return !K_DEBUG.equals(key);
    }

    private static boolean from(Bundle b, String key, boolean def) {
        if (b == null || key == null) return false;
        if (!b.containsKey(key)) return def;
        return b.getBoolean(key, false);
    }

    private static boolean fromLocal(Context ctx, String key, boolean def) {
        SharedPreferences sp = local(ctx);
        if (sp == null || key == null) return false;
        try {
            if (!sp.contains(key)) return def;
            Object v = sp.getAll().get(key);
            return v instanceof Boolean ? (Boolean) v : false;
        } catch (Throwable t) { return false; }
    }

    public static boolean getBool(Context ctx, String key, boolean def) {
        if (!hookProcess) return fromLocal(ctx, key, def);
        Bundle b = snapshot(ctx);
        return b != null && from(b, key, def);
    }

    /** GUI write. Commit is checked; callers verify/restore UI on false. */
    public static boolean putBool(Context ctx, String key, boolean v) {
        if (key == null) return false;
        SharedPreferences sp = local(ctx);
        if (sp == null) return false;
        try { return sp.edit().putBoolean(key, v).commit(); }
        catch (Throwable t) { return false; }
    }

    public static boolean storedBool(Context ctx, String key, boolean def) {
        if (hookProcess) {
            Bundle b = snapshot(ctx);
            return b != null && from(b, key, def);
        }
        return fromLocal(ctx, key, def);
    }

    private static boolean feature(Context ctx, String key, boolean def) {
        if (!hookProcess) return fromLocal(ctx, K_ENABLE, true) && fromLocal(ctx, key, def);
        Bundle b = snapshot(ctx);
        return b != null && from(b, K_ENABLE, true) && from(b, key, def);
    }

    public static boolean enabled(Context ctx) {
        if (!hookProcess) return fromLocal(ctx, K_ENABLE, true);
        Bundle b = snapshot(ctx);
        return b != null && from(b, K_ENABLE, true);
    }
    public static boolean ctrlCenter(Context ctx) {
        if (!hookProcess) return fromLocal(ctx, K_ENABLE, true) && fromLocal(ctx, K_CTRL_CENTER, true);
        Bundle b = snapshot(ctx);
        return b != null && from(b, K_ENABLE, true) && from(b, K_CTRL_CENTER, true);
    }
    public static boolean xiaobu(Context ctx) { return feature(ctx, K_XIAOBU, true); }
    public static boolean negscreen(Context ctx) { return feature(ctx, K_NEGSCREEN, true); }
    public static boolean cardVisible(Context ctx) { return feature(ctx, K_CARD_VISIBLE, true); }
    public static boolean debug(Context ctx) { return feature(ctx, K_DEBUG, false); }

    /** Eligibility for a control source, including total and feature switches. */
    public static boolean allowed(Context ctx, String origin) {
        if (origin == null || "ctrl".equals(origin) || "control".equals(origin) || "ctrl_center".equals(origin))
            return ctrlCenter(ctx);
        if ("xiaobu".equals(origin)) return xiaobu(ctx);
        if ("negscreen".equals(origin)) return negscreen(ctx);
        return false;
    }

    /** Single atomic value. Do not compare wall-clock values or legacy timestamps. */
    static String actionState(Context ctx) {
        if (!hookProcess) return null;
        try {
            Context c = ctx != null ? ctx : hostContext;
            if (c == null) return null;
            return android.provider.Settings.Secure.getString(c.getContentResolver(), SECURE_ACTION);
        } catch (Throwable t) { return null; }
    }

    static long tokenOf(String state) {
        if (state == null) return 0L;
        int p = state.indexOf('|');
        if (p <= 0) return 0L;
        try { return Long.parseLong(state.substring(0, p)); }
        catch (Throwable t) { return 0L; }
    }

    static String originOf(String state) {
        if (state == null) return null;
        int p = state.indexOf('|');
        return p <= 0 ? null : state.substring(p + 1);
    }

    public static long actionAt(Context ctx) { return tokenOf(actionState(ctx)); }

    /** Writer runs in system_server. One store prevents taking token from another action. */
    static synchronized boolean markAction(Context ctx, long token, String origin) {
        if (ctx == null || token == 0L || origin == null) return false;
        // 该方法被 system_server 内的 hook 调用（如 startHistoryMediaApp），
        // 此时线程的调用方身份是 SystemUI 等调用者，没有 WRITE_SECURE_SETTINGS。
        // 写系统设置前清掉调用身份（与 wakeTarget 里 startForegroundService 同理）。
        long id = android.os.Binder.clearCallingIdentity();
        try {
            return android.provider.Settings.Secure.putString(ctx.getContentResolver(),
                    SECURE_ACTION, token + "|" + origin);
        } catch (Throwable t) { return false; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }

    /** Module GUI only: send the local committed snapshot without exposing Transport. */
    public static boolean sendToSystem(Context ctx, String encoded) {
        return Transport.publishConfig(ctx, encoded);
    }

    /** System_server only: publish the exact owner snapshot given by the module GUI. */
    static boolean publish(Context ctx, String raw) {
        if (ctx == null || parse(raw) == null) return false;
        long id = android.os.Binder.clearCallingIdentity();
        try {
            return android.provider.Settings.Secure.putString(ctx.getContentResolver(), SECURE_CONFIG, raw);
        } catch (Throwable t) { return false; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }
}
