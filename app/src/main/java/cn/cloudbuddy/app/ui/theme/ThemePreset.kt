package cn.cloudbuddy.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 预置的几个调色盘。每一项只是一个**种子色**，整套深浅配色由它算出来（见 [md3LightScheme]）。
 *
 * 挑这几个的原则：换一个种子，主色要肉眼可分（不是同一色相挪一格），
 * 同时明度和彩度都在「大面积铺开不刺眼」的区间里——纯红纯黄这类高彩度色不适合当种子，
 * 生成的 primaryContainer 会亮得看不清字。
 */
enum class ThemePreset(val key: String, val label: String, val seed: Color) {
    BLUE("blue", "云蓝", Color(0xFF0B63F6)),
    INDIGO("indigo", "靛青", Color(0xFF3949AB)),
    VIOLET("violet", "紫堇", Color(0xFF6A3DE8)),
    ROSE("rose", "玫红", Color(0xFFC2185B)),
    CLAY("clay", "赭石", Color(0xFF9A4622)),
    AMBER("amber", "琥珀", Color(0xFF9C6B00)),
    GREEN("green", "苔绿", Color(0xFF2E7D32)),
    TEAL("teal", "青碧", Color(0xFF00897B)),
    SLATE("slate", "石墨", Color(0xFF455A64));

    companion object {
        val default: ThemePreset = BLUE

        fun of(key: String): ThemePreset? = entries.firstOrNull { it.key == key }
    }
}

/**
 * 设置里存的是字符串：既可能是预设的 key（`"teal"`），也可能是自定义色的 `"#RRGGBB"`。
 * 存字符串而不是 Color 是为了「自定义」与「预设」共用同一个字段，
 * 升级时旧值（空串）自然落回默认，不需要迁移。
 */
object ThemeSeed {

    /** 认不出来的旧值 / 空值一律回到品牌蓝，不让配色取决于脏数据。 */
    fun resolve(raw: String): Color = parse(raw) ?: ThemePreset.of(raw)?.seed ?: ThemePreset.default.seed

    fun isCustom(raw: String): Boolean = parse(raw) != null

    /**
     * 解析 `#RGB` / `#RRGGBB` / `RRGGBB`。返回 null 表示「不是颜色」，交给预设分支处理。
     * 只认 RGB，带 alpha 的输入（`#AARRGGBB`）按 8 位十六进制拒绝：
     * 主题色带透明度没有意义，静默当成深色反而更糟。
     */
    fun parse(raw: String): Color? {
        val s = raw.trim().removePrefix("#")
        return when (s.length) {
            3 -> {
                val r = s[0].digit() ?: return null
                val g = s[1].digit() ?: return null
                val b = s[2].digit() ?: return null
                Color(0xFF000000.toInt() or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17))
            }
            6 -> {
                val v = s.toLongOrNull(16) ?: return null
                Color(0xFF000000.toInt() or v.toInt())
            }
            else -> null
        }
    }

    /** 存起来的形式：自定义色统一写成 `#RRGGBB`，便于设置页回显。 */
    fun encode(color: Color): String {
        fun part(v: Float): String {
            val n = (v * 255f).toInt().coerceIn(0, 255)
            return n.toString(16).padStart(2, '0')
        }
        return "#" + part(color.red) + part(color.green) + part(color.blue)
    }

    private fun Char.digit(): Int? = when (this) {
        in '0'..'9' -> this - '0'
        in 'a'..'f' -> this - 'a' + 10
        in 'A'..'F' -> this - 'A' + 10
        else -> null
    }
}
