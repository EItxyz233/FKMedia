package fkmedia.coloros

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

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

    /** 返回 null 表示成功，否则是错误信息。会阻塞：请在后台线程调用。 */
    fun restart(): String? {
        val cmd = StringBuilder("am force-stop")
        for (p in PACKAGES) cmd.append(' ').append(p)
        return runRoot(cmd.toString())
    }

    private fun runRoot(shell: String): String? {
        var proc: Process? = null
        try {
            proc = ProcessBuilder("su", "-c", shell)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                var line: String?
                while (r.readLine().also { line = it } != null) out.append(line).append('\n')
            }
            val code = proc.waitFor()
            if (code != 0) return "su 失败($code) ${out.toString().trim()}".trim()
            return null
        } catch (t: Throwable) {
            return "执行失败: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }
}
