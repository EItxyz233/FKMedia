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

    static final String CMD_PLAY = "play";
    static final String CMD_PAUSE = "pause";
    static final String CMD_NEXT = "next";
    static final String CMD_PREV = "prev";

    private Transport() {}

    /** 发一个动作请求（play/pause/next/prev）→ system_server → MediaController。 */
    static void ctrl(Context ctx, String cmd) {
        try {
            Intent i = new Intent(ACTION_CTRL);
            i.putExtra(EXTRA_CMD, cmd);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) { }
    }
}
