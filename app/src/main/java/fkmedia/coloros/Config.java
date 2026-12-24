package fkmedia.coloros;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import io.github.libxposed.api.XposedInterface;

/**
 * 配置：模块自己的 SharedPreferences（名字 {@link #PREFS}）。
 *
 *  - 模块 app（设置页 GUI）用普通 getSharedPreferences 读写；
 *  - hook 进程（system_server / 播放器 / 小布 / 负一屏 / UMS）用 libxposed 的
 *    {@link XposedInterface#getRemotePreferences(String)} 读同一份 —— 这是 LSPosed 给模块的
 *    跨进程配置通道（不需要 WRITE_SECURE_SETTINGS 之类的权限）。
 *
 * 键：
 *   enable        总开关（默认 true）
 *   ctrl_center   控制中心唤醒（默认 true）
 *   xiaobu        小布助手（默认 true）
 *   negscreen     负一屏超音乐卡片（默认 true）
 *   card_visible  桌面音乐聚合卡显示条件（默认 true）
 *   debug         调试日志（默认 false）
 *
 * 另外「用户动作时间戳」是 system_server 写、播放器进程读的跨进程标记，仍放 Settings.Secure
 * （system_server 写它不需要额外权限，别的进程读也不需要）。
 */
public final class Config {
    public static final String PREFS = "fkmedia_prefs";
    public static final String K_ENABLE = "enable";
    public static final String K_CTRL_CENTER = "ctrl_center";
    public static final String K_XIAOBU = "xiaobu";
    public static final String K_NEGSCREEN = "negscreen";
    public static final String K_CARD_VISIBLE = "card_visible";
    public static final String K_DEBUG = "debug";

    /** 用户动作时间戳（ms）：CTRL 收到 pause/next/prev/play 时写；播放器侧 reapplyPlay 读到比自己的开始时间新就停手。 */
    public static final String K_ACTION_AT = "fkmedia_action_at";

    /** hook 进程里拿 remote prefs 用的入口（XposedEntry 初始化时设）。 */
    private static volatile XposedInterface ipc;
    /** getRemotePreferences 拿到的实例缓存（LSPosed 的实现每次读会自己 reload 文件）。 */
    private static volatile SharedPreferences remote;

    private Config() {}

    static void attach(XposedInterface i) {
        ipc = i;
        remote = null;
    }

    /** 读 hook 进程用的 SharedPreferences：优先 remote（LSPosed），没有则退回本地（模块 app 自己）。 */
    private static SharedPreferences prefs(Context ctx) {
        SharedPreferences r = remote;
        if (r != null) return r;
        XposedInterface i = ipc;
        if (i != null) {
            try {
                SharedPreferences sp = i.getRemotePreferences(PREFS);
                if (sp != null) {
                    remote = sp;
                    return sp;
                }
            } catch (Throwable ignored) { }
        }
        try {
            return ctx != null ? ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean getBool(Context ctx, String key, boolean def) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null) return def;
        try {
            return sp.getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 只在模块 app（设置页）里调用：写本地 SharedPreferences。 */
    public static boolean putBool(Context ctx, String key, boolean v) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return sp.edit().putBoolean(key, v).commit();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 总开关（没设过 → 开） */
    public static boolean enabled(Context ctx) {
        return getBool(ctx, K_ENABLE, true);
    }

    public static boolean ctrlCenter(Context ctx) {
        return enabled(ctx) && getBool(ctx, K_CTRL_CENTER, true);
    }

    public static boolean xiaobu(Context ctx) {
        return enabled(ctx) && getBool(ctx, K_XIAOBU, true);
    }

    /** 负一屏「超音乐」卡片：把 FKMedia 作为可选音源接进去。 */
    public static boolean negscreen(Context ctx) {
        return enabled(ctx) && getBool(ctx, K_NEGSCREEN, true);
    }

    /** 桌面/负一屏的「音乐聚合卡」：让 UMS 认为白名单音乐 App 已安装（删了也能显示）。 */
    public static boolean cardVisible(Context ctx) {
        return enabled(ctx) && getBool(ctx, K_CARD_VISIBLE, true);
    }

    public static boolean debug(Context ctx) {
        return getBool(ctx, K_DEBUG, false);
    }

    public static long actionAt(Context ctx) {
        try {
            return Settings.Secure.getLong(ctx.getContentResolver(), K_ACTION_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static void markAction(Context ctx) {
        try {
            Settings.Secure.putLong(ctx.getContentResolver(), K_ACTION_AT, System.currentTimeMillis());
        } catch (Throwable ignored) { }
    }
}
