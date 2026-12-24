package fkmedia.coloros;

import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * ColorOS 卡片平台 UMS（com.oplus.pantanal.ums）侧的 hook。
 *
 * 「音乐聚合卡」在卡片列表里出不出现，由 UMS 的 CloudCardConfig.appLimit 决定：
 * 条件里是 5 个音乐 App（QQ/网易云/酷狗/酷我/音乐）的「localApp 已安装」，任一满足才行。
 * 我们的 FKMedia 不在那个名单里 —— 所以白名单的 App 全删了卡就没了。
 *
 * 这里 hook AppLimitUtil 的 Limit 判断：当条件是 localApp 且 ext 属于那几个音乐包时，
 * 直接算满足（当作"装了"）。不改数据库，也不去动 App 包名。
 *   - d(Limit)      —— 老路径（CloudCardConfigStore）
 *   - e(Limit,int)  —— 带版本 int 的路径
 */
final class UmsHook {
    private static final String TAG = "FKMedia";

    /** appLimit 里 localApp 条件的音乐包名（同 CloudCardConfig.appLimit）。 */
    private static final String[] MUSIC_PKGS = {
            "com.kugou.android", "com.tencent.qqmusic", "com.netease.cloudmusic",
            "cn.kuwo.player", "cn.kuwo.playe", "com.heytap.music"
    };

    private UmsHook() {}

    static void install(XposedEntry mod, ClassLoader cl, List<HookHandle> handles) {
        hookLimit(mod, cl, handles, "d", 1);
        hookLimit(mod, cl, handles, "e", 2);
        Logs.i(TAG, "ums: hooks installed (" + handles.size() + ")");
    }

    private static boolean isMusicPkg(String s) {
        if (s == null) return false;
        for (String m : MUSIC_PKGS) if (s.equals(m)) return true;
        return false;
    }

    private static android.content.Context appCtx() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object th = at.getMethod("currentActivityThread").invoke(null);
            if (th != null) {
                Object app = at.getMethod("getApplication").invoke(th);
                if (app instanceof android.content.Context) return (android.content.Context) app;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static void hookLimit(final XposedEntry mod, final ClassLoader cl,
                                  List<HookHandle> handles, String name, int argc) {
        try {
            Class<?> util = Class.forName(
                    "com.oplus.ums.card.configuration.repository.local.impl.AppLimitUtil", false, cl);
            Method target = null;
            for (Method m : util.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterCount() == argc
                        && m.getParameterTypes()[0].getName()
                                .equals("com.oplus.ums.card.configuration.data.entity.Limit")) {
                    target = m; break;
                }
            }
            if (target == null) { Logs.w(TAG, "ums: AppLimitUtil." + name + " not found"); return; }
            target.setAccessible(true);
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    try {
                        if (!Config.cardVisible(appCtx())) return chain.proceed();
                        Object limit = chain.getArg(0);
                        String key = (String) limit.getClass().getMethod("getKey").invoke(limit);
                        String ext = (String) limit.getClass().getMethod("getExt").invoke(limit);
                        if ("localApp".equals(key) && isMusicPkg(ext)) {
                            Logs.d(TAG, "ums: appLimit localApp(" + ext + ") -> true");
                            return Boolean.TRUE;
                        }
                    } catch (Throwable ignored) { }
                    return chain.proceed();
                }
            }));
            Logs.i(TAG, "ums: hooked AppLimitUtil." + name);
        } catch (Throwable t) {
            Logs.w(TAG, "ums: hook AppLimitUtil." + name + " failed: " + t);
        }
    }
}
