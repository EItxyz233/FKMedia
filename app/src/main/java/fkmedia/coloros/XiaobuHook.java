package fkmedia.coloros;

import android.content.Context;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.List;

import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/** Native XiaoBu controller first; proxy only when no usable native controller exists. */
final class XiaobuHook implements Hooker {
    private static volatile XiaobuHook active;
    private final ClassLoader loader;
    private final Class<?> api;
    private final Method select, validate, context;
    private final Field controller, kind;
    private long selection;
    private Controller attached;

    private XiaobuHook(ClassLoader cl) throws ReflectiveOperationException {
        loader = cl;
        Class<?> mgr = Class.forName("n80.b", false, cl);
        api = Class.forName("i90.b", false, cl);
        select = mgr.getDeclaredMethod("m");
        select.setAccessible(true);
        validate = method(mgr, "b", api);
        context = method(mgr, "h");
        controller = mgr.getDeclaredField("a");
        kind = mgr.getDeclaredField("b");
        int flags = controller.getModifiers() | kind.getModifiers();
        if (!api.isInterface() || select.getReturnType() != api || !isBoolean(validate)
                || !isBoolean(api.getMethod("j")) || !controller.getType().isAssignableFrom(api)
                || kind.getType() != int.class || Modifier.isStatic(flags) || Modifier.isFinal(flags)) {
            throw new NoSuchMethodException("incompatible n80.b/i90.b");
        }
        controller.setAccessible(true);
        kind.setAccessible(true);
    }

    static synchronized void install(XposedEntry mod, ClassLoader cl, List<HookHandle> out) {
        uninstall();
        try {
            XiaobuHook hook = new XiaobuHook(cl);
            out.add(mod.hook(hook.select).setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("fkmedia-xiaobu-select").intercept(hook));
            active = hook;
            Logs.i("FKMedia", "xiaobu hooked");
        } catch (Throwable t) {
            Logs.w("FKMedia", "xiaobu native only: " + t);
        }
    }

    static synchronized void uninstall() {
        if (active != null) active.detach();
        active = null;
    }

    @Override public Object intercept(Chain chain) throws Throwable {
        long ticket = 0;
        synchronized (XiaobuHook.class) {
            if (active == this) {
                ticket = ++selection;
                detach(); // don't let native m() read back our previous proxy
            }
        }
        Object original = chain.proceed(); // must execute once, even if validated below
        if (ticket == 0) return original;
        try {
            Object mgr = chain.getThisObject();
            Context ctx = (Context) context.invoke(mgr);
            boolean cfg = ctx != null && Config.xiaobu(ctx);
            boolean valid = original != null && Boolean.TRUE.equals(validate.invoke(mgr, original));
            Logs.i("FKMedia", "xiaobu m(): orig=" + (original == null ? "null" : original.getClass().getName())
                    + " valid=" + valid + " cfg=" + cfg);
            if (ctx == null || !cfg) return original;
            if (valid) return original;
            synchronized (XiaobuHook.class) {
                if (active != this || ticket != selection) return original;
                Controller next = new Controller(mgr, ctx);
                if (next.previous != null && next.previous != original) return original;
                attached = next;
                try {
                    controller.set(mgr, next.proxy);
                    kind.setInt(mgr, 1);
                    return next.proxy;
                } catch (Throwable t) {
                    detach();
                    throw t;
                }
            }
        } catch (Throwable t) {
            Logs.d("FKMedia", "xiaobu native fallback: " + t);
            return original;
        }
    }

    private void detach() {
        Controller old = attached;
        attached = null;
        if (old == null) return;
        try {
            if (controller.get(old.mgr) == old.proxy) {
                controller.set(old.mgr, old.previous);
                if (kind.getInt(old.mgr) == 1) kind.setInt(old.mgr, old.previousKind);
            }
        } catch (Throwable t) { Logs.d("FKMedia", "xiaobu restore failed: " + t); }
    }

    private final class Controller implements InvocationHandler {
        final Object mgr, previous, proxy;
        final int previousKind;
        final Context ctx;

        Controller(Object mgr, Context ctx) throws IllegalAccessException {
            this.mgr = mgr; this.ctx = ctx;
            proxy = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, this);
            previous = controller.get(mgr);
            previousKind = kind.getInt(mgr);
        }

        private boolean usable() {
            synchronized (XiaobuHook.class) {
                if (attached != this || active != XiaobuHook.this) return false;
                try { if (controller.get(mgr) == proxy && Config.xiaobu(ctx)) return true; }
                catch (Throwable ignored) {}
                detach();
                return false;
            }
        }

        @Override public Object invoke(Object p, Method m, Object[] args) {
            String name = m.getName();
            if (m.getDeclaringClass() == Object.class) {
                if ("toString".equals(name)) return "MeiloxController";
                if ("hashCode".equals(name)) return System.identityHashCode(p);
                if ("equals".equals(name)) return p == args[0];
            }
            Class<?> result = m.getReturnType();
            try {
                if (usable() && (isBoolean(m) || result == void.class)) {
                    switch (name) {
                        case "j": return m.getParameterCount() == 0;
                        case "f": return submit(Transport.CMD_NEXT);
                        case "i": return submit(Transport.CMD_PREV);
                        case "h":
                        case "m": return submit(Transport.CMD_PLAY);
                        case "e": case "stop": return submit(Transport.CMD_PAUSE);
                    }
                }
            } catch (Throwable t) { Logs.d("FKMedia", "xiaobu proxy " + name + " failed"); }
            // No observed playback evidence: never claim isPlaying by manager availability.
            if (isBoolean(m)) return false;
            if (!result.isPrimitive() || result == void.class) return null;
            return Array.get(Array.newInstance(result, 1), 0);
        }

        private boolean submit(String cmd) {
            boolean sent;
            synchronized (XiaobuHook.class) {
                sent = attached == this && Transport.ctrl(ctx, cmd, Transport.SRC_XIAOBU);
            }
            Logs.i("FKMedia", "xiaobu submit " + cmd + " sent=" + sent);
            if (sent) replySuccess();
            return sent;
        }
    }

    /** 原生成功收尾：n80.e.l(false)=SUCCESS、n80.e.n("好的",true,true)=回复并播报。
     *  不调用的话小布会一直停在“正在操作”。解析失败时静默跳过，不影响控制。 */
    private static volatile boolean sHelperResolved;
    private static volatile Object sHelper;
    private static volatile Method sSetStatus, sReply;

    private void replySuccess() {
        try {
            if (!sHelperResolved) {
                synchronized (XiaobuHook.class) {
                    if (!sHelperResolved) {
                        Class<?> helper = Class.forName("n80.e", false, loader);
                        Method l = null, n = null;
                        try { l = method(helper, "l", boolean.class); } catch (Throwable ignored) { }
                        try { n = method(helper, "n", String.class, boolean.class, boolean.class); } catch (Throwable ignored) { }
                        Object h = null;
                        try {
                            Field f = helper.getDeclaredField("INSTANCE");
                            f.setAccessible(true);
                            h = f.get(null);
                        } catch (Throwable ignored) { }
                        if (h != null && (l != null || n != null)) {
                            sHelper = h; sSetStatus = l; sReply = n;
                        }
                        sHelperResolved = true;
                    }
                }
            }
            Object h = sHelper;
            if (h == null) return;
            Method l = sSetStatus;
            if (l != null) l.invoke(h, Boolean.FALSE);
            Method n = sReply;
            if (n != null) n.invoke(h, "好的", Boolean.TRUE, Boolean.TRUE);
        } catch (Throwable t) { Logs.w("FKMedia", "xiaobu reply failed: " + t); }
    }

    private static boolean isBoolean(Method m) {
        return m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class;
    }

    private static Method method(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try { Method m = c.getDeclaredMethod(name, params); m.setAccessible(true); return m; }
            catch (NoSuchMethodException ignored) {}
        }
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }
}
