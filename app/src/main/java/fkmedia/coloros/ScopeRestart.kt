package fkmedia.coloros

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * 一键重启作用域：用 root 把本模块作用域里的应用进程 force-stop 掉，让它们下次启动时
 * 重新加载模块（hook 生效）。system_server 不用动 —— 模块安装/LSPosed 热重载会处理它。
 */
object ScopeRestart {
    private val PACKAGES = listOf(
        "com.neoruaa.meilox",
        "com.heytap.speechassist",
        "com.coloros.assistantscreen",
        "com.oplus.pantanal.ums",
    )

    sealed class Result {
        /** 成功全部重启 */
        object Ok : Result()
        /** 没有 su（设备没 root / 没授权） */
        object NoSu : Result()
        /** 其他失败，附带原因 */
        data class Failed(val reason: String) : Result()
    }

    /** 判断设备是否有可用的 su（只看文件存在，不弹授权框）。 */
    private fun suPath(): String? {
        val candidates = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
            "/debug_ramdisk/su",
        )
        for (c in candidates) {
            try {
                if (java.io.File(c).canExecute()) return c
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 返回结果。会阻塞：请在后台线程调用。 */
    fun restart(): Result {
        val su = suPath() ?: return Result.NoSu
        val cmd = StringBuilder("am force-stop")
        for (p in PACKAGES) cmd.append(' ').append(p)
        return runRoot(su, cmd.toString())
    }

    private fun runRoot(su: String, shell: String): Result {
        var proc: Process? = null
        try {
            proc = ProcessBuilder(su, "-c", shell)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            // 授权框/命令输出：后台读，避免管道堵死
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                        var line: String?
                        while (r.readLine().also { line = it } != null) out.append(line).append('\n')
                    }
                } catch (_: Throwable) {}
            }
            reader.isDaemon = true
            reader.start()
            // 等 root 授权（用户可能要点弹框）：最多 30 秒
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                try { proc.destroy() } catch (_: Throwable) {}
                return Result.Failed("等待 root 授权超时")
            }
            reader.join(500)
            val code = proc.exitValue()
            if (code != 0) {
                val msg = out.toString().trim()
                // KSU/Magisk 拒绝授权时 su 会以非 0 退出且无输出
                return if (msg.isEmpty()) Result.NoSu else Result.Failed(msg)
            }
            return Result.Ok
        } catch (t: Throwable) {
            return Result.Failed(t.message ?: t.javaClass.simpleName)
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }
}
