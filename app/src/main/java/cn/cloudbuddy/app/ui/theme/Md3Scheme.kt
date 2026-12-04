package cn.cloudbuddy.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.abs

/**
 * 从**一个**种子色生成整套 MD3 配色。
 *
 * MD3 的颜色不是一个个挑出来的，是一条链条：
 *
 * ```
 * 种子色 ──拆──▶ 色相 + 彩度
 *                  │
 *                  ├─ 5 个色调板（primary / secondary / tertiary / neutral / neutralVariant）
 *                  │     每个都是同色相的 0…100 明度阶
 *                  └─ 角色表：primary = P40、onPrimary = P100、surfaceVariant = NV90 …
 * ```
 *
 * 所以只要换种子色，全套 30 多个角色会一起变，且彼此关系保持不变（容器永远比主色浅、
 * 正文永远压在容器上读得清）。这就是「调色盘」比「挑几个颜色」强的地方。
 *
 * 角色 → tone 的对照表照抄 material-color-utilities 的 SchemeTonalSpot，没有自创。
 */
internal class Md3Palettes(seed: Color) {

    private val seedHct = Oklch.fromColor(seed)

    /** 无彩色种子没有可信的色相，兜到一个中性蓝，否则整块色板会朝随机方向偏。 */
    val hue: Double = if (seedHct.second < 0.006) Oklch.NEUTRAL_HUE else seedHct.third

    /** 种子彩度先夹一次：太灰的主色撑不起选中态，太艳的又会让大面积容器刺眼。 */
    val seedChroma: Double = seedHct.second.coerceIn(0.018, 0.24)

    val primary = TonalPalette(hue, seedChroma)

    /** 次要色：同色相、明显收彩度。MD3 里它是「同一家族的安静版本」，不换色相。 */
    val secondary = TonalPalette(hue, (seedChroma * 0.40).coerceIn(0.028, 0.11))

    /**
     * 第三色：色相转 60°。这是 MD3 里唯一换色相的角色，
     * 用来让「强调但不主导」的控件（标签、徽标）跟主色区分开。
     *
     * 转完落在黄绿区（70°–110°）时要再往前推 60°：橙、赭、金这类暖色种子正好会转到那里，
     * 而黄绿在低彩度下像军绿、高彩度下像酸黄，铺到容器上很脏。
     */
    val tertiary = TonalPalette(
        tertiaryHue(hue),
        (seedChroma * 0.85).coerceIn(0.03, 0.17)
    )

    /** 中性板：极低彩度，负责背景、表面、正文。带一点点色相，比纯灰更「同一套」。 */
    val neutral = TonalPalette(hue, 0.007)

    /** 中性变体：稍高彩度，负责描边与 surfaceVariant，让它跟表面分得开又不抢眼。 */
    val neutralVariant = TonalPalette(hue, 0.020)

    /** 错误色不跟种子走：错误必须是红的，否则「红色 = 出错」这个约定就没了。 */
    val error = TonalPalette(27.0, 0.19)

    companion object {
        fun of(seed: Color) = Md3Palettes(seed)
    }
}

/** 见 [Md3Palettes.tertiary] 的说明：避开黄绿那一段。 */
internal fun tertiaryHue(seedHue: Double): Double {
    val target = (seedHue + 60.0) % 360.0
    return if (target in 70.0..110.0) (target + 60.0) % 360.0 else target
}

/**
 * 浅色。tone 越大越亮，onXxx 永远跟 Xxx 差 80 个 tone——这不是审美，是对比度的算法保证。
 */
internal fun md3LightScheme(seed: Color): ColorScheme {
    val p = Md3Palettes(seed)
    return lightColorScheme(
        primary = p.primary.tone(40),
        onPrimary = p.primary.tone(100),
        primaryContainer = p.primary.tone(90),
        onPrimaryContainer = p.primary.tone(10),

        inversePrimary = p.primary.tone(80),

        secondary = p.secondary.tone(40),
        onSecondary = p.secondary.tone(100),
        secondaryContainer = p.secondary.tone(90),
        onSecondaryContainer = p.secondary.tone(10),

        tertiary = p.tertiary.tone(40),
        onTertiary = p.tertiary.tone(100),
        tertiaryContainer = p.tertiary.tone(90),
        onTertiaryContainer = p.tertiary.tone(10),

        error = p.error.tone(40),
        onError = p.error.tone(100),
        errorContainer = p.error.tone(90),
        onErrorContainer = p.error.tone(10),

        // 背景比表面暗一级：MD3 规范里两者同 tone，但那样卡片就浮不起来了，
        // 这个 app 全靠色差分层（不用阴影），所以留一档。
        background = p.neutral.tone(97),
        onBackground = p.neutral.tone(10),
        surface = p.neutral.tone(99),
        onSurface = p.neutral.tone(10),
        surfaceVariant = p.neutralVariant.tone(90),
        onSurfaceVariant = p.neutralVariant.tone(30),

        outline = p.neutralVariant.tone(50),
        outlineVariant = p.neutralVariant.tone(80),

        scrim = p.neutral.tone(0),
        surfaceTint = p.primary.tone(40),
        inverseSurface = p.neutral.tone(20),
        inverseOnSurface = p.neutral.tone(95),

        surfaceDim = p.neutral.tone(87),
        surfaceBright = p.neutral.tone(99),
        surfaceContainerLowest = p.neutral.tone(100),
        surfaceContainerLow = p.neutral.tone(96),
        surfaceContainer = p.neutral.tone(94),
        surfaceContainerHigh = p.neutral.tone(92),
        surfaceContainerHighest = p.neutral.tone(90)
    )
}

/** 深色。同一张角色表，tone 整体镜像：容器变深、正文变浅。 */
internal fun md3DarkScheme(seed: Color): ColorScheme {
    val p = Md3Palettes(seed)
    return darkColorScheme(
        primary = p.primary.tone(80),
        onPrimary = p.primary.tone(20),
        primaryContainer = p.primary.tone(30),
        onPrimaryContainer = p.primary.tone(90),

        inversePrimary = p.primary.tone(40),

        secondary = p.secondary.tone(80),
        onSecondary = p.secondary.tone(20),
        secondaryContainer = p.secondary.tone(30),
        onSecondaryContainer = p.secondary.tone(90),

        tertiary = p.tertiary.tone(80),
        onTertiary = p.tertiary.tone(20),
        tertiaryContainer = p.tertiary.tone(30),
        onTertiaryContainer = p.tertiary.tone(90),

        error = p.error.tone(80),
        onError = p.error.tone(20),
        errorContainer = p.error.tone(30),
        onErrorContainer = p.error.tone(90),

        background = p.neutral.tone(6),
        onBackground = p.neutral.tone(90),
        surface = p.neutral.tone(10),
        onSurface = p.neutral.tone(90),
        surfaceVariant = p.neutralVariant.tone(30),
        onSurfaceVariant = p.neutralVariant.tone(80),

        outline = p.neutralVariant.tone(60),
        outlineVariant = p.neutralVariant.tone(30),

        scrim = p.neutral.tone(0),
        surfaceTint = p.primary.tone(80),
        inverseSurface = p.neutral.tone(90),
        inverseOnSurface = p.neutral.tone(20),

        surfaceDim = p.neutral.tone(6),
        surfaceBright = p.neutral.tone(24),
        surfaceContainerLowest = p.neutral.tone(4),
        surfaceContainerLow = p.neutral.tone(10),
        surfaceContainer = p.neutral.tone(12),
        surfaceContainerHigh = p.neutral.tone(17),
        surfaceContainerHighest = p.neutral.tone(22)
    )
}

/** 这一个色相在给定 tone 上能拿到多少彩度——界面上的色板预览用得到。 */
internal fun Md3Palettes.swatchForPreview(tone: Int = 40): Color = primary.tone(tone)

/** 两个颜色是不是「看着一样」。换主题时用来判断要不要真的重建配色对象。 */
internal fun Color.nearlyEqual(other: Color): Boolean =
    abs(red - other.red) < 0.004f &&
        abs(green - other.green) < 0.004f &&
        abs(blue - other.blue) < 0.004f
