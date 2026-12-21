package fkmedia.coloros;

import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/**
 * 小布助手（com.heytap.speechassist）音乐控制：把 MeiloX 做成小布的“原生播放器控制器”。
 *
 * 小布的音乐指令链路：
 *   CommonControlOperation.process() → n80.b.l().e(action, reply)
 *     → m() 选出当前控制器（i90.b 接口的实现：QQ/网易云/酷狗/音乐/内置）
 *     → b(ctrl) 检查 ctrl.j() 是否“可用”
 *     → 可以 → 调 ctrl.f(next)/i(prev)/h(play)/e(pause)/stop
 *     → s(FALSE) → n80.e.l(false) → setStatus(SUCCESS)
 *   控制不好时走 n80.e.q()/p() → 回“不支持”。
 *
 * 我们 hook 控制器选择入口 n80.b.m()：
 *   原生选出的控制器“不可用”（b(ctrl)==false）时，改返回一个实现 i90.b 的代理控制器，
 *   把 next/prev/play/pause 转发给 MeiloX，并在动作后调 n80.e.n(文案,true,true) 回复，
 *   —— 之后小布照它自己的成功路径（s(FALSE) → setStatus(SUCCESS)）走完。
 *
 * 注意：n80.b.e() 里 b(v0) 用的是 ctrl.j()；j() 返回 true 才会走 switch。
 */
final class XiaobuHook {
    private static final String TAG = "FKMedia";
    /** 小布 AIChat 播放器管理器：单例 n80.b.l()；e(String,boolean)=执行动作；m()=选控制器 */
    private static final String CTRL_MGR = "n80.b";
    /** 成功收尾 helper：n80.e (INSTANCE) */
    private static final String HELPER = "n80.e";
    /** 控制器接口 i90.b */
    private static final String CLASS_IB = "i90.b";

    private XiaobuHook() {}

    static void install(XposedEntry mod, ClassLoader cl, List<HookHandle> out) {
        try {
            Class<?> mgr = Class.forName(CTRL_MGR, false, cl);
            Class<?> ib = Class.forName(CLASS_IB, false, cl);
            final Method m = mgr.getDeclaredMethod("m");
            m.setAccessible(true);
            final Method b = findMethod(mgr, "b", ib);
            if (b != null) b.setAccessible(true);

            out.add(mod.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(new Hooker() {
                @Override
                public Object intercept(Chain chain) throws Throwable {
                    Object orig = chain.proceed();
                    try {
                        Context c0 = context(chain.getThisObject());
                        if (c0 != null) Logs.refresh(c0);
                        if (c0 != null && !Config.xiaobu(c0)) return orig;
                        Object mgrObj = chain.getThisObject();
                        boolean ok = orig != null && b != null
                                && Boolean.TRUE.equals(b.invoke(mgrObj, orig));
                        Logs.i(TAG, "m(): orig=" + (orig == null ? "null" : orig.getClass().getName())
                                + " ok=" + ok);
                        // 原生控制器可用 → 走原生
                        if (ok) {
                            return orig;
                        }
                        // 原生不可用 → 我们的代理控制器（转发给 MeiloX）
                        Object p = MeiloxController.get(mod, cl, ib, mgrObj);
                        try {
                            // 同步 manager 的 a 字段（n80.b.j() 直接返回 a）
                            Field fa = mgrObj.getClass().getDeclaredField("a");
                            fa.setAccessible(true);
                            fa.set(mgrObj, p);
                            Field fb = mgrObj.getClass().getDeclaredField("b");
                            fb.setAccessible(true);
                            fb.setInt(mgrObj, 1);   // 1 = 音乐控制器类型
                        } catch (Throwable ignored) {}
                        return p;
                    } catch (Throwable t) {
                        Logs.w(TAG, "m() hook failed: " + t);
                        return orig;
                    }
                }
            }));
            Logs.i(TAG, "xiaobu hooks installed: " + CTRL_MGR + ".m (proxy i90.b)");
        } catch (Throwable t) {
            Logs.w(TAG, "xiaobu hook failed: " + t);
        }
    }

    private static Context context(Object mgr) {
        try {
            Method h = findMethod(mgr.getClass(), "h");
            if (h != null) {
                h.setAccessible(true);
                Object c = h.invoke(mgr);
                if (c instanceof Context) return (Context) c;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    // ===================== 代理控制器 =====================

    /** 实现 i90.b 的代理控制器：所有动作转给 MeiloX。 */
    static final class MeiloxController implements InvocationHandler {
        private static MeiloxController inst;

        private final XposedEntry mod;
        private final ClassLoader cl;
        private final Object proxy;
        private Context ctx;

        private MeiloxController(XposedEntry mod, ClassLoader cl, Class<?> ib) {
            this.mod = mod;
            this.cl = cl;
            this.proxy = Proxy.newProxyInstance(ib.getClassLoader(), new Class<?>[]{ib}, this);
        }

        static synchronized Object get(XposedEntry mod, ClassLoader cl, Class<?> ib, Object mgr) {
            if (inst == null) inst = new MeiloxController(mod, cl, ib);
            inst.attach(mgr);
            return inst.proxy;
        }

        private void attach(Object mgr) {
            if (ctx != null) return;
            try {
                Method h = findMethod(mgr.getClass(), "h");
                if (h != null) {
                    h.setAccessible(true);
                    Object c = h.invoke(mgr);
                    if (c instanceof Context) ctx = (Context) c;
                }
            } catch (Throwable ignored) {}
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            // Object 自带方法
            if ("toString".equals(name)) return "MeiloxController";
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("equals".equals(name)) return proxy == args[0];

            try {
                switch (name) {
                    case "j":           // 控制器是否可用
                    case "isPlaying":
                        return Boolean.TRUE;
                    case "f":           // next
                        return act(Transport.CMD_NEXT);
                    case "i":           // previous
                        return act(Transport.CMD_PREV);
                    case "h":           // play
                    case "m":           // resume
                        return act(Transport.CMD_PLAY);
                    case "e":           // pause
                        return act(Transport.CMD_PAUSE);
                    case "stop":
                        return act(Transport.CMD_PAUSE);
                    case "g":           // addToFavorite
                        return Boolean.FALSE;
                    case "n":           // 一些文本回调
                        return null;
                    default:
                        break;
                }
            } catch (Throwable t) {
                Logs.d(TAG, "proxy " + name + " failed: " + t);
            }
            // 未知方法给默认值（boolean 型返回 false，对象型返回 null）
            Class<?> rt = method.getReturnType();
            if (rt == boolean.class) return Boolean.FALSE;
            if (rt == int.class) return 0;
            if (rt == long.class) return 0L;
            return null;
        }

        /** 转发动作（走 system 的 MediaController，通用），并按原生控制器那样回复“好的”。 */
        private boolean act(String cmd) {
            if (ctx == null || !XposedEntry.enabled(ctx)) return false;
            Transport.ctrl(ctx, cmd);
            Logs.i(TAG, "xiaobu(proxy) -> " + cmd);
            // 和原生控制器一致：动作后发一条成功回复（否则界面会停在“正在执行中”）
            try {
                Class<?> helper = Class.forName(HELPER, false, cl);
                Field f = helper.getDeclaredField("INSTANCE");
                f.setAccessible(true);
                Object h = f.get(null);
                // l(false) = setStatus(SUCCESS) —— 原生成功路径
                Method l = findMethod(helper, "l", boolean.class);
                if (l != null) { l.setAccessible(true); l.invoke(h, Boolean.FALSE); }
                // n(文案,true,true) = 回复卡片 + 播报
                Method n = findMethod(helper, "n", String.class, boolean.class, boolean.class);
                if (n != null) { n.setAccessible(true); n.invoke(h, "好的", Boolean.TRUE, Boolean.TRUE); }
            } catch (Throwable t) {
                Logs.w(TAG, "proxy reply failed: " + t);
            }
            return true;
        }
    }
}
