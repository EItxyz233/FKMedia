package fkmedia.coloros;

import android.content.Context;
import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * 统一日志出口：两个等级。
 *  - 普通（Normal）：i / w / e —— 始终输出
 *  - 调试（Debug） ：d —— 仅当配置里 debug = true（SharedPreferences）
 *
 * 用 LSPosed 的 XposedInterface.log 写[模块]日志（LSPosed 日志页面可见）。
 */
public final class Logs {
    private static volatile XposedInterface sink;
    private static volatile boolean debug;

    private Logs() {}

    /** 由入口在各作用域初始化（拿到 module 实例 + 读一次 debug 开关）。 */
    static void init(XposedInterface module, Context ctx) {
        sink = module;
        refresh(ctx);
    }

    /** 重新读 debug 开关（GUI 改了之后调用；hook 每次进入也顺手调一次）。 */
    public static void refresh(Context ctx) {
        if (ctx != null) debug = Config.debug(ctx);
    }

    public static boolean isDebug() {
        return debug;
    }

    static void d(String tag, String msg) {
        if (debug) out(Log.DEBUG, tag, msg);
    }

    static void i(String tag, String msg) {
        out(Log.INFO, tag, msg);
    }

    static void w(String tag, String msg) {
        out(Log.WARN, tag, msg);
    }

    static void e(String tag, String msg) {
        out(Log.ERROR, tag, msg);
    }

    private static void out(int level, String tag, String msg) {
        XposedInterface s = sink;
        if (s == null) return;
        try {
            s.log(level, tag, msg);
        } catch (Throwable ignored) { }
    }
}
