package cn.cloudbuddy.app.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * OKLab / OKLCH：把一个颜色拆成「亮度 / 彩度 / 色相」三个可以分别掰的量。
 *
 * 为什么不用 HSL：HSL 的「亮度」是假的。同一个 L 值下黄和蓝看上去亮差一大截，
 * 按 HSL 摆色阶，明暗差会全堆在中间几级，两头挤成一团。OKLab 是按人眼感知均匀校正过的，
 * 它的每一步亮度变化看起来都差不多——这正是色板要的性质，MD3 的 13 级色调板靠的就是这个。
 *
 * 和 MD3 规范的关系：material-color-utilities 用的是 HCT（色相/彩度取自 CAM16，亮度直接用
 * CIELAB 的 L*）。这里用 OKLab 顶替 CAM16 那一半：两者都是感知均匀空间，同色相的一族明度阶
 * 长得几乎一样；而 OKLab 的转换是闭式（无迭代、无白点适配参数），几十行就够，
 * 不必为了配色引一整个第三方库。**亮度口径保持一致**：tone 就是 CIELAB 的 L*，
 * 所以 MD3 那张「角色 → tone」的对照表可以原样照抄。
 */
internal object Oklch {

    /** 感知上无彩色（灰）时色相没有意义，用这个兜底，避免整块色板偏到随机的方向。 */
    const val NEUTRAL_HUE = 265.0

    /** CIELAB 的 L\*（0…100）转 OKLab 的 L（0…1）。灰轴上两者只差一个立方根。 */
    fun lstarToL(lstar: Double): Double {
        val y = if (lstar > 8.0) ((lstar + 16.0) / 116.0).pow(3) else lstar / 903.3
        return cbrt(y)
    }

    /** (L, C, H) 三元组。L 是 OKLab 的 L，C 是彩度（0.0…约 0.37），H 是色相角（0…360）。 */
    fun fromColor(color: Color): Triple<Double, Double, Double> {
        val r = srgbToLinear(color.red.toDouble())
        val g = srgbToLinear(color.green.toDouble())
        val b = srgbToLinear(color.blue.toDouble())

        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)

        val okL = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        val okA = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        val okB = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s

        val chroma = sqrt(okA * okA + okB * okB)
        var hue = Math.toDegrees(atan2(okB, okA))
        if (hue < 0) hue += 360.0
        return Triple(okL, chroma, hue)
    }

    /**
     * 取色。超出 sRGB 就二分收彩度——色相与亮度都要保住，能退的只有彩度。
     * MD3 里高明度色阶看起来发「淡」就是这个原因，不是另外调过。
     */
    fun toColor(l: Double, chroma: Double, hueDeg: Double): Color {
        val rad = Math.toRadians(hueDeg)
        val a = chroma * cos(rad)
        val b = chroma * sin(rad)

        if (inGamut(l, a, b)) return encode(l, a, b)
        var lo = 0.0
        var hi = chroma
        repeat(18) {
            val mid = (lo + hi) / 2
            if (inGamut(l, mid * cos(rad), mid * sin(rad))) lo = mid else hi = mid
        }
        return encode(l, lo * cos(rad), lo * sin(rad))
    }

    /** WCAG 对比度（1…21）。用来验证「onXxx 放在 Xxx 上读得清」，这是配色唯一不能靠感觉的地方。 */
    fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        val hi = maxOf(la, lb)
        val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun luminance(color: Color): Double =
        0.2126 * srgbToLinear(color.red.toDouble()) +
            0.7152 * srgbToLinear(color.green.toDouble()) +
            0.0722 * srgbToLinear(color.blue.toDouble())

    private fun srgbToLinear(v: Double): Double =
        if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun linearToSrgb(v: Double): Double =
        if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055

    private fun inGamut(l: Double, a: Double, b: Double): Boolean {
        val rgb = linearRgb(l, a, b)
        // 留一点余量：边界上的颜色量化到 8 位会掉出去。
        return rgb.all { it >= -0.0005 && it <= 1.0005 }
    }

    private fun linearRgb(l: Double, a: Double, b: Double): DoubleArray {
        val lp = l + 0.3963377774 * a + 0.2158037573 * b
        val mp = l - 0.1055613458 * a - 0.0638541728 * b
        val sp = l - 0.0894841775 * a - 1.2914855480 * b

        val lc = lp * lp * lp
        val mc = mp * mp * mp
        val sc = sp * sp * sp

        return doubleArrayOf(
            4.0767416621 * lc - 3.3077115913 * mc + 0.2309699292 * sc,
            -1.2684380046 * lc + 2.6097574011 * mc - 0.3413193965 * sc,
            -0.0041960863 * lc - 0.7034186147 * mc + 1.7076147010 * sc
        )
    }

    private fun encode(l: Double, a: Double, b: Double): Color {
        val rgb = linearRgb(l, a, b)
        fun channel(v: Double): Float = linearToSrgb(v.coerceIn(0.0, 1.0)).toFloat()
        return Color(channel(rgb[0]), channel(rgb[1]), channel(rgb[2]), 1f)
    }
}

/**
 * 一个色相 + 一个彩度，就是一族 0…100 的明度阶（MD3 叫 tonal palette）。
 * 同一个色板取不同的 tone，得到一个色的「深一点 / 浅一点」，色相不会跑。
 */
internal class TonalPalette(val hue: Double, val chroma: Double) {

    fun tone(tone: Double): Color = Oklch.toColor(Oklch.lstarToL(tone), chroma, hue)

    fun tone(tone: Int): Color = tone(tone.toDouble())
}
