package fkmedia.coloros;

import android.content.Context;
import android.content.Intent;

/**
 * 播放器动作的传输层（唯一入口）。
 *
 * 两类请求：
 *  1) 唤醒/起播：给 MeiloX 的 MusicService 发 ACTION_RESUME（startForegroundService）
 *     —— ColorOS 无会话时，系统只会走"历史白名单"去拉起应用，所以这一段是 MeiloX 专属的。
 *  2) 具体动作（play/pause/next/prev）：发广播 CTRL 给 system_server 的接收器，
 *     由它用标准 android.media.session.MediaController.TransportControls 执行
 *     —— 和系统媒体按键/控制中心同一条路，对任何播放器通用。
 */
final class Transport {
    /** 目前的目标播放器（换播放器主要改这里 + SystemHook 的 controller 选择） */
    static final String PKG = "com.neoruaa.meilox";
    static final String SVC = "com.ljyh.mei.playback.MusicService";
    /** 唤醒/起播（MeiloX 专属） */
    static final String ACTION_RESUME = "com.ljyh.mei.action.MEILOXBTN_RESUME";
    /** system_server 侧的统一动作广播 */
    static final String ACTION_CTRL = "fkmedia.coloros.CTRL";
    /** CTRL 的 extra 键：cmd = play|pause|next|prev */
    static final String EXTRA_CMD = "cmd";

    /** 请求当前播放信息（负一屏 → system_server）：system_server 读 MediaController 后回 INFO 广播 */
    static final String ACTION_REQ_INFO = "fkmedia.coloros.REQ_INFO";
    /** 当前播放信息（system_server → 负一屏） */
    static final String ACTION_INFO = "fkmedia.coloros.INFO";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_ARTIST = "artist";
    static final String EXTRA_DURATION = "duration";
    static final String EXTRA_POSITION = "position";
    static final String EXTRA_STATE = "state";
    /** 请求方（负一屏）的进程内标识，原样带回 */
    static final String EXTRA_TAG = "tag";
    /** 封面：JPEG 字节（MediaMetadata 的 ART Bitmap 压缩后） */
    static final String EXTRA_ART = "art";
    /** 封面 URL（负一屏 Song.coverUrl 用，稳定值，名字里带歌曲标题以便换歌后刷新） */
    static final String EXTRA_COVER = "cover";
    /** 请求方没拿到封面（比如负一屏进程刚重启、内存里的封面表是空的）→ 让 system_server 这次强制带 art */
    static final String EXTRA_WANT_ART = "want_art";

    static final String CMD_PLAY = "play";
    static final String CMD_PAUSE = "pause";
    static final String CMD_NEXT = "next";
    static final String CMD_PREV = "prev";
    static final String CMD_TOGGLE = "toggle";
    static final String CMD_FAVOR = "favor";

    private Transport() {}

    /** 请求当前播放信息（负一屏 → system_server；system_server 读 MediaController 后回 INFO）。 */
    static void reqInfo(Context ctx, int tag) {
        reqInfo(ctx, tag, false);
    }

    /** wantArt=true：请求方没缓存到封面，要求这次 INFO 一定带封面字节。 */
    static void reqInfo(Context ctx, int tag, boolean wantArt) {
        try {
            Intent i = new Intent(ACTION_REQ_INFO);
            i.putExtra(EXTRA_TAG, tag);
            if (wantArt) i.putExtra(EXTRA_WANT_ART, true);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) { }
    }

    /** 发一个动作请求（play/pause/next/prev）→ system_server → MediaController。 */
    static void ctrl(Context ctx, String cmd) {
        try {
            Intent i = new Intent(ACTION_CTRL);
            i.putExtra(EXTRA_CMD, cmd);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) { }
    }
}
