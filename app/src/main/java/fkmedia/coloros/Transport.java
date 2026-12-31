package fkmedia.coloros;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * Broadcast protocol between FKMedia's scoped processes and system_server.
 * Submission != remote execution.  New receivers use explicit package delivery
 * and validate the sender; legacy senders remain accepted where required.
 */
final class Transport {
    static final String PKG = "com.neoruaa.meilox";
    static final String SVC = "com.ljyh.mei.playback.MusicService";
    static final String ACTION_RESUME = "com.ljyh.mei.action.MEILOXBTN_RESUME";
    static final String ACTION_CTRL = "fkmedia.coloros.CTRL";
    static final String ACTION_REQ_INFO = "fkmedia.coloros.REQ_INFO";
    static final String ACTION_INFO = "fkmedia.coloros.INFO";
    static final String ACTION_CONFIG = "fkmedia.coloros.CONFIG";
    static final String EXTRA_CONFIG = "config";
    static final String MODULE = "FKMedia.coloros";
    static final String EXTRA_CMD = "cmd";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_ARTIST = "artist";
    static final String EXTRA_DURATION = "duration";
    static final String EXTRA_POSITION = "position";
    static final String EXTRA_STATE = "state";
    static final String EXTRA_TAG = "tag";
    static final String EXTRA_ART = "art";
    static final String EXTRA_COVER = "cover";
    static final String EXTRA_WANT_ART = "want_art";
    static final String EXTRA_ORIGIN = "origin";
    static final String EXTRA_ACTION_AT = "action_at";
    static final String EXTRA_SEQ = "seq";
    static final String EXTRA_LIVE = "live";
    static final String EXTRA_TRACK = "track";
    /** Maximum accepted JPEG payload, well below Binder's transaction limit. */
    static final int MAX_ART = 384 * 1024;
    static final String SRC_CTRL = "ctrl";
    static final String SRC_XIAOBU = "xiaobu";
    static final String SRC_NEGSCREEN = "negscreen";
    static final String CMD_PLAY = "play";
    static final String CMD_PAUSE = "pause";
    static final String CMD_NEXT = "next";
    static final String CMD_PREV = "prev";
    static final String CMD_TOGGLE = "toggle";
    static final String CMD_FAVOR = "favor";

    private Transport() {}

    static boolean knownCommand(String cmd) {
        return CMD_PLAY.equals(cmd) || CMD_PAUSE.equals(cmd) || CMD_NEXT.equals(cmd)
                || CMD_PREV.equals(cmd) || CMD_TOGGLE.equals(cmd) || CMD_FAVOR.equals(cmd);
    }

    static boolean reqInfo(Context ctx, int tag) { return reqInfo(ctx, tag, false); }

    static boolean reqInfo(Context ctx, int tag, boolean wantArt) {
        return reqInfo(ctx, tag, wantArt, SRC_NEGSCREEN);
    }

    static boolean reqInfo(Context ctx, int tag, boolean wantArt, String origin) {
        if (ctx == null || !XposedEntry.NEGSCREEN.equals(origin)) return false;
        try {
            Intent i = new Intent(ACTION_REQ_INFO);
            i.setPackage("android"); // system process's registered receiver
            i.putExtra(EXTRA_TAG, tag);
            i.putExtra(EXTRA_ORIGIN, origin);
            if (wantArt) i.putExtra(EXTRA_WANT_ART, true);
            ctx.sendBroadcast(i);
            return true;
        } catch (Throwable t) { return false; }
    }

    static boolean ctrl(Context ctx, String cmd) { return ctrl(ctx, cmd, SRC_CTRL); }

    static boolean ctrl(Context ctx, String cmd, String origin) {
        if (ctx == null || !knownCommand(cmd)) return false;
        try {
            Intent i = new Intent(ACTION_CTRL);
            i.setPackage("android");
            i.putExtra(EXTRA_CMD, cmd);
            if (origin != null) i.putExtra(EXTRA_ORIGIN, origin);
            ctx.sendBroadcast(i);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** Validate by kernel-attested UID and package ownership, not an extra. */
    static String senderPackage(android.content.BroadcastReceiver receiver, Context context, String... allowed) {
        if (receiver == null || context == null || Build.VERSION.SDK_INT < 34) return null;
        try {
            int uid = receiver.getSentFromUid();
            String pkg = receiver.getSentFromPackage();
            if (uid < 0) return null;
            String[] owners;
            try { owners = context.getPackageManager().getPackagesForUid(uid); }
            catch (Throwable t) { return null; }
            if (owners == null) return null;
            boolean ownsClaimed = false;
            for (String owner : owners) if (owner != null && owner.equals(pkg)) ownsClaimed = true;
            if (pkg != null) {
                if (!ownsClaimed) return null;
                for (String a : allowed) if (a.equals(pkg)) return pkg;
            }
            // 有些注册（system context）的接收器拿不到 sender package —— 用 uid 反查包名兜底。
            for (String owner : owners) {
                if (owner == null) continue;
                for (String a : allowed) if (a.equals(owner)) return owner;
            }
            // Android's shared platform UID owns the android package; this is not a caller extra.
            if (uid == 1000) {
                if (pkg != null) return XposedEntry.SYSTEM.equals(pkg) ? XposedEntry.SYSTEM : null;
                for (String owner : owners) if ("android".equals(owner)) return XposedEntry.SYSTEM;
            }
            return null;
        } catch (Throwable t) { return null; }
    }

    static boolean fromSystem(android.content.BroadcastReceiver receiver, Context context) {
        return XposedEntry.SYSTEM.equals(senderPackage(receiver, context, XposedEntry.SYSTEM));
    }

    /** GUI publishes its committed local snapshot to system_server hook. */
    static boolean publishConfig(Context ctx, String encoded) {
        if (ctx == null || encoded == null) return false;
        try {
            Intent i = new Intent(ACTION_CONFIG);
            i.setPackage("android");
            i.putExtra(EXTRA_CONFIG, encoded);
            // The system_server hook, when installed, accepts this sender UID through AMS.
            // An explicit receiver permission would require a new manifest permission;
            // the receiver identifies caller by getSentFromUid and validates before use.
            ctx.sendBroadcast(i);
            return true;
        } catch (Throwable t) { return false; }
    }

    static long freshToken() {
        // Equality-only generation propagated by system_server; monotonic clock means
        // this never relies on wall time or survives a reboot as an action identifier.
        return SystemClock.elapsedRealtimeNanos();
    }
}
