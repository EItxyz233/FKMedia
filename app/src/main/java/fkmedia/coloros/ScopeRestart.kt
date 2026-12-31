package fkmedia.coloros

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
        /** 各作用域已发送停止请求（不代表模块重新加载成功） */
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

    /** Stop each scope separately, with bounded time. Not proof of a completed module reload. */
    fun restart(): Result {
        val su = suPath() ?: return Result.NoSu
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        val failed = StringBuilder()
        for (pkg in PACKAGES) {
            val left = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime())
            if (left <= 0) { failed.append(if (failed.isEmpty()) "" else "; ").append(pkg).append(": 超时"); continue }
            // One package per invocation: ColorOS am force-stop accepts one PACKAGE.
            val proc = try {
                ProcessBuilder(su, "-c", "am force-stop " + pkg).redirectErrorStream(true).start()
            } catch (t: Throwable) { failed.append(if (failed.isEmpty()) "" else "; ").append(pkg).append(": ").append(t.message ?: "失败"); continue }
            try {
                val out = StringBuilder()
                val reader = Thread {
                    try { proc.inputStream.bufferedReader().use { r ->
                        var line: String?; while (r.readLine().also { line = it } != null) out.append(line).append('\n')
                    } } catch (_: Throwable) {}
                }.apply { isDaemon = true; start() }
                if (!proc.waitFor(left, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    failed.append(if (failed.isEmpty()) "" else "; ").append(pkg).append(": 超时")
                } else {
                    reader.join(300)
                    if (proc.exitValue() != 0) {
                        val msg = out.toString().trim().ifEmpty { if (proc.exitValue() == 1) "无su权限" else "退出码 ${proc.exitValue()}" }
                        failed.append(if (failed.isEmpty()) "" else "; ").append(pkg).append(": ").append(msg)
                    }
                }
            } catch (t: Throwable) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                failed.append(if (failed.isEmpty()) "" else "; ").append(pkg).append(": ").append(t.message ?: "失败")
            }
        }
        return if (failed.isEmpty()) Result.Ok else Result.Failed(failed.toString())
    }
}
