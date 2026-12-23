package fkmedia.coloros;

import android.content.Context;
import android.provider.Settings;

/**
 * 配置：存在 Settings.Secure 的键里（各进程都能读，不依赖 SharedPreferences 的跨进程问题）。
 * GUI（Compose 设置页）修改；hook 需要时读一次（廉价：只读 settings，无常驻监听）。
 *
 * 键：
 *   fkmedia_enable       总开关（默认 1）
 *   fkmedia_ctrl_center  控制中心唤醒（默认 1）
 *   fkmedia_xiaobu       小布助手（默认 1）
 *   fkmedia_debug        调试日志：详细日志（默认 0）
 */
public final class Config {
    public static final String K_ENABLE = "fkmedia_enable";
    public static final String K_CTRL_CENTER = "fkmedia_ctrl_center";
    public static final String K_XIAOBU = "fkmedia_xiaobu";
    public static final String K_DEBUG = "fkmedia_debug";
    /** 用户动作时间戳（ms）：CTRL 收到 pause/next/prev/play 时写；播客端 reapplyPlay 读到比自己的开始时间新就停手。 */
    public static final String K_ACTION_AT = "fkmedia_action_at";
    /** 安静唤醒的时间戳：负一屏自己要信息时（REQ_INFO）触发的唤醒 —— 只拉起进程建会话，不补播。 */
    public static final String K_QUIET_AT = "fkmedia_quiet_at";

    private Config() {}

    public static boolean getBool(Context ctx, String key, boolean def) {
        try {
            int v = Settings.Secure.getInt(ctx.getContentResolver(), key, def ? 1 : 0);
            return v != 0;
        } catch (Throwable t) {
            return def;
        }
    }

    public static boolean putBool(Context ctx, String key, boolean v) {
        try {
            Settings.Secure.putInt(ctx.getContentResolver(), key, v ? 1 : 0);
            return true;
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

    public static long quietAt(Context ctx) {
        try {
            return Settings.Secure.getLong(ctx.getContentResolver(), K_QUIET_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static void markQuiet(Context ctx) {
        try {
            Settings.Secure.putLong(ctx.getContentResolver(), K_QUIET_AT, System.currentTimeMillis());
        } catch (Throwable ignored) { }
    }

    public static void markAction(Context ctx) {
        try {
            Settings.Secure.putLong(ctx.getContentResolver(), K_ACTION_AT, System.currentTimeMillis());
        } catch (Throwable ignored) { }
    }
}
