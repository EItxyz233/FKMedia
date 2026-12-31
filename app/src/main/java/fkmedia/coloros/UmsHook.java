package fkmedia.coloros;

import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/** 仅替代 UMS 音乐聚合卡白名单的 localApp 判断，不改数据库或安装包。 */
final class UmsHook {
    private static final String TAG = "FKMedia";
    private static final String[] MUSIC_PKGS = {
            "com.kugou.android", "com.tencent.qqmusic", "com.netease.cloudmusic",
            "cn.kuwo.player", "cn.kuwo.playe", "com.heytap.music"
    };

    private UmsHook() {}

    static void install(XposedEntry mod, ClassLoader cl, List<HookHandle> handles) {
        try {
            Class<?> util = Class.forName(
                    "com.oplus.ums.card.configuration.repository.local.impl.AppLimitUtil", false, cl);
            Class<?> limit = Class.forName(
                    "com.oplus.ums.card.configuration.data.entity.Limit", false, cl);
            Method key = limit.getMethod("getKey");
            Method ext = limit.getMethod("getExt");
            Hooker check = new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    boolean on;
                    try { on = Config.cardVisible(null); } catch (Throwable t) { on = false; }
                    if (on) {
                        try {
                            // hook 进程只读模块配置；不可读、关闭或规则不匹配均交回 UMS。
                            Object rule = chain.getArg(0);
                            if (rule != null && "localApp".equals(key.invoke(rule))) {
                                Object pkg = ext.invoke(rule);
                                for (String music : MUSIC_PKGS) {
                                    if (music.equals(pkg)) return Boolean.TRUE;
                                }
                            }
                        } catch (Throwable ignored) { }
                    }
                    // chain.proceed stays outside module judgment; host error is thrown once.
                    return chain.proceed();
                }
            };
            int before = handles.size();
            hookLimit(mod, handles, check, util, "d", limit);
            hookLimit(mod, handles, check, util, "e", limit, int.class);
            int count = handles.size() - before;
            if (count > 0) Logs.i(TAG, "ums: hooked " + count + " AppLimitUtil method(s)");
            else Logs.w(TAG, "ums: no compatible AppLimitUtil method");
        } catch (Throwable t) {
            Logs.w(TAG, "ums: incompatible AppLimitUtil/Limit: " + t);
        }
    }

    private static void hookLimit(XposedEntry mod, List<HookHandle> handles, Hooker check,
                                  Class<?> util, String name, Class<?>... params) {
        try {
            Method target = util.getDeclaredMethod(name, params);
            Class<?> result = target.getReturnType();
            if (result != boolean.class && result != Boolean.class) return;
            target.setAccessible(true);
            handles.add(mod.hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(check));
        } catch (NoSuchMethodException ignored) {
            // 不同版本可能只存在其中一条路径。
        } catch (Throwable t) {
            Logs.w(TAG, "ums: hook AppLimitUtil." + name + " failed: " + t);
        }
    }
}
