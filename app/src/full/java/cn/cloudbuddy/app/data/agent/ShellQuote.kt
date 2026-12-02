package cn.cloudbuddy.app.data.agent

/**
 * POSIX shell 单引号转义。
 *
 * 单引号字符串里除 `'` 本身外所有字符都按字面处理，所以只需把 `'` 换成
 * `'\''`（结束引号 + 转义单引号 + 重新开始引号）。这样路径里的空格、`$`、
 * 反引号、换行都不会被解释。
 *
 * 所有工具参数进 shell 前**必须**过这里：模型给的路径可能带空格或中文，
 * 不过一层转义就是一条能被任意构造的命令注入。
 */
object ShellQuote {

    fun quote(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('\'')
        for (c in raw) {
            if (c == '\'') sb.append("'\\''") else sb.append(c)
        }
        sb.append('\'')
        return sb.toString()
    }
}
