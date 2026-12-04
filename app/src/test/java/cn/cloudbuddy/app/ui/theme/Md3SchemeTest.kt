package cn.cloudbuddy.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

/**
 * 配色不是审美问题，是约束问题：谁压在谁上面必须读得清。
 * 这里把「读得清」写成可执行的判据（WCAG 对比度），跑一遍所有预设的深浅两套。
 */
class Md3SchemeTest {

    private fun pairs(s: ColorScheme) = listOf(
        Triple("onSurface/surface", s.onSurface, s.surface),
        Triple("onBackground/background", s.onBackground, s.background),
        Triple("onPrimary/primary", s.onPrimary, s.primary),
        Triple("onPrimaryContainer/primaryContainer", s.onPrimaryContainer, s.primaryContainer),
        Triple("onSecondary/onSecondary", s.onSecondary, s.secondary),
        Triple("onSecondaryContainer/secondaryContainer", s.onSecondaryContainer, s.secondaryContainer),
        Triple("onTertiary/tertiary", s.onTertiary, s.tertiary),
        Triple("onTertiaryContainer/tertiaryContainer", s.onTertiaryContainer, s.tertiaryContainer),
        Triple("onError/error", s.onError, s.error),
        Triple("onErrorContainer/errorContainer", s.onErrorContainer, s.errorContainer),
        Triple("onSurfaceVariant/surfaceVariant", s.onSurfaceVariant, s.surfaceVariant)
    )

    @Test
    fun `每个预设的深浅两套都过 WCAG AA 正文对比度`() {
        ThemePreset.entries.forEach { preset ->
            listOf("浅色" to md3LightScheme(preset.seed), "深色" to md3DarkScheme(preset.seed))
                .forEach { (mode, scheme) ->
                    pairs(scheme).forEach { (name, fg, bg) ->
                        val ratio = Oklch.contrast(fg, bg)
                        assertTrue(
                            "${preset.key} $mode $name 只有 %.2f:1".format(ratio),
                            ratio >= 4.5
                        )
                    }
                }
        }
    }

    @Test
    fun `主色容器比主色浅，深色主题下反过来`() {
        ThemePreset.entries.forEach { preset ->
            val light = md3LightScheme(preset.seed)
            val dark = md3DarkScheme(preset.seed)
            assertTrue(
                "${preset.key} 浅色下 primaryContainer 应比 primary 亮",
                Oklch.contrast(light.primaryContainer, Color.Black) >
                    Oklch.contrast(light.primary, Color.Black)
            )
            assertTrue(
                "${preset.key} 深色下 primaryContainer 应比 primary 暗",
                Oklch.contrast(dark.primaryContainer, Color.Black) <
                    Oklch.contrast(dark.primary, Color.Black)
            )
        }
    }

    @Test
    fun `深色主题的主色更亮，背景更暗`() {
        ThemePreset.entries.forEach { preset ->
            val light = md3LightScheme(preset.seed)
            val dark = md3DarkScheme(preset.seed)
            assertTrue(
                "${preset.key} 深色的 primary 应该更亮",
                Oklch.contrast(dark.primary, Color.Black) > Oklch.contrast(light.primary, Color.Black)
            )
            assertTrue(
                "${preset.key} 深色的背景应该更暗",
                Oklch.contrast(dark.background, Color.Black) < Oklch.contrast(light.background, Color.Black)
            )
        }
    }

    /** 换种子只该换色相家族，不该把角色表搞串（比如主色跑到第三色上去）。 */
    @Test
    fun `主色色相跟着种子走`() {
        ThemePreset.entries.forEach { preset ->
            val seedHue = Oklch.fromColor(preset.seed)
            if (seedHue.second < 0.03) return@forEach
            val primaryHue = Oklch.fromColor(md3LightScheme(preset.seed).primary)
            val diff = abs(seedHue.third - primaryHue.third).let { min(it, 360 - it) }
            assertTrue("${preset.key} 主色色相偏了 %.1f°".format(diff), diff < 8.0)
        }
    }

    /** 灰度种子（用户可能填 #808080）必须给出一套能用的配色，而不是一路退化成同一块灰。 */
    @Test
    fun `无彩度种子也能出一套分得开的配色`() {
        val gray = Color(0xFF808080)
        val light = md3LightScheme(gray)
        assertTrue(Oklch.contrast(light.primary, light.background) > 2.0)
        assertTrue(Oklch.contrast(light.background, light.surface) < 1.2)
    }

    @Test
    fun `色调板从 0 到 100 单调变亮`() {
        val palette = TonalPalette(Oklch.NEUTRAL_HUE, 0.08)
        val tones = (0..100 step 10).map { palette.tone(it) }
        tones.zipWithNext().forEach { (dark, light) ->
            assertTrue(
                "tone 阶应当单调变亮",
                Oklch.contrast(light, Color.Black) > Oklch.contrast(dark, Color.Black)
            )
        }
        // 两端的差距要够大，否则整套色板的深浅层次会挤在一起。
        assertTrue(Oklch.contrast(tones.first(), tones.last()) > 12.0)
    }

    @Test
    fun `超出色域的彩度会被收进色域而不是裁掉通道`() {
        // 极端彩度的青色在 sRGB 里不存在，取色时应当降彩度而不是把某个通道打到 0/1。
        val extreme = Oklch.toColor(Oklch.lstarToL(50.0), 0.6, 195.0)
        assertTrue(extreme.red in 0f..1f && extreme.green in 0f..1f && extreme.blue in 0f..1f)
        // 收进色域之后仍然是一块青，不是黑或白。
        val back = Oklch.fromColor(extreme)
        assertTrue("彩度应当被收小，实际 ${back.second}", back.second < 0.3)
        assertTrue("色相不该丢", abs(back.third - 195.0) < 12.0)
    }
}

class ThemeSeedTest {

    @Test
    fun `六位十六进制带不带井号都认`() {
        assertEquals(Color(0xFF0B63F6), ThemeSeed.parse("#0B63F6"))
        assertEquals(Color(0xFF0B63F6), ThemeSeed.parse("0b63f6"))
        assertEquals(Color(0xFF0B63F6), ThemeSeed.parse("  #0b63f6  "))
    }

    @Test
    fun `三位缩写按每位数翻倍展开`() {
        assertEquals(Color(0xFFFFFFFF), ThemeSeed.parse("#FFF"))
        assertEquals(Color(0xFF000000), ThemeSeed.parse("#000"))
        assertEquals(Color(0xFFAABBCC), ThemeSeed.parse("#ABC"))
    }

    @Test
    fun `带透明度的八位不当成主题色`() {
        // 主题色带 alpha 没有意义；静默取低 24 位会得到错误的颜色，不如拒绝。
        assertNull(ThemeSeed.parse("#80FF0000"))
    }

    @Test
    fun `预设 key 不会被当成颜色`() {
        assertNull(ThemeSeed.parse("teal"))
        assertNull(ThemeSeed.parse(""))
        assertNull(ThemeSeed.parse("#12345"))
        assertNull(ThemeSeed.parse("#GGGGGG"))
    }

    @Test
    fun `预设 key 解析到对应的种子色`() {
        ThemePreset.entries.forEach { preset ->
            assertEquals(preset.seed, ThemeSeed.resolve(preset.key))
        }
    }

    @Test
    fun `认不出来的值回到默认品牌色`() {
        assertEquals(ThemePreset.default.seed, ThemeSeed.resolve(""))
        assertEquals(ThemePreset.default.seed, ThemeSeed.resolve("nonsense"))
    }

    @Test
    fun `编码与解析往返一致`() {
        listOf(
            Color(0xFF0B63F6),
            Color(0xFF000000),
            Color(0xFFFFFFFF),
            Color(0xFF808080)
        ).forEach { color ->
            val encoded = ThemeSeed.encode(color)
            assertEquals(6, encoded.removePrefix("#").length)
            assertEquals(color, ThemeSeed.parse(encoded))
        }
    }

    @Test
    fun `自定义色能被识别出来`() {
        assertTrue(ThemeSeed.isCustom("#0B63F6"))
        assertTrue(!ThemeSeed.isCustom("teal"))
        assertNotNull(ThemePreset.of("teal"))
        assertNull(ThemePreset.of("nope"))
    }
}
