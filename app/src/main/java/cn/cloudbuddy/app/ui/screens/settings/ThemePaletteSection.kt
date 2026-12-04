package cn.cloudbuddy.app.ui.screens.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.cloudbuddy.app.ui.theme.Md3Palettes
import cn.cloudbuddy.app.ui.theme.ThemePreset
import cn.cloudbuddy.app.ui.theme.ThemeSeed
import cn.cloudbuddy.app.ui.theme.md3DarkScheme
import cn.cloudbuddy.app.ui.theme.md3LightScheme

/**
 * 调色盘：选一个种子色，整套 MD3 配色由它算出来。
 *
 * 界面上的信息层级是刻意这样排的：
 * 1. **色点**先给「换一下长什么样」——颜色是看出来的，不是读出来的；
 * 2. **预览**紧跟在下面，直接铺真实的角色（主色 / 容器 / 第三色 / 表面），
 *    让「这个色板在深色下会不会太扎眼」在选择当下就能判断，而不是选完退出去再看；
 * 3. **自定义输入框**放最后：多数人用预设，少数人有具体色值。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ThemePaletteCard(
    seedRaw: String,
    dynamic: Boolean,
    onPickWallpaper: () -> Unit,
    onPickSeed: (String) -> Unit
) {
    // 深色与否看当前主题本身：用户可能强制了浅色，问系统会答错。
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val custom = ThemeSeed.isCustom(seedRaw)
    val seed = ThemeSeed.resolve(seedRaw)
    var hex by remember(seedRaw) { mutableStateOf(if (custom) seedRaw else "") }

    SettingCard {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("调色盘", style = MaterialTheme.typography.titleMedium)
            Text(
                "选一个种子色，整套深浅配色由它按 MD3 规则算出来：同一色相分 13 级明度，" +
                    "主色、容器、描边各取一级。换色只需换这一颗。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 壁纸取色放第一位：它不是「另一种颜色」，而是「不由我决定」。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    WallpaperSwatch(selected = dynamic, onClick = onPickWallpaper)
                }
                ThemePreset.entries.forEach { preset ->
                    SeedSwatch(
                        seed = preset.seed,
                        label = preset.label,
                        dark = dark,
                        selected = !dynamic && !custom && seedRaw == preset.key
                    ) { onPickSeed(preset.key) }
                }
            }

            OutlinedTextField(
                value = hex,
                onValueChange = { input ->
                    hex = input
                    // 只对「六位」边打边生效：三位缩写（#abc）在敲到第三个字符时就合法了，
                    // 若也即时应用，用户想输 #abcdef 会在第三个字符处被规范化打断。
                    // 三位写法留到按完成键时再应用。
                    val body = input.trim().removePrefix("#")
                    if (body.length == 6) {
                        ThemeSeed.parse(input)?.let { onPickSeed(ThemeSeed.encode(it)) }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    ThemeSeed.parse(hex)?.let { onPickSeed(ThemeSeed.encode(it)) }
                }),
                label = { Text("自定义颜色") },
                placeholder = { Text("#0B63F6") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            ThemePreview(seed = seed, dark = dark)
        }
    }
}

@Composable
private fun SeedSwatch(
    seed: Color,
    label: String,
    dark: Boolean,
    selected: Boolean,
    onClick: () -> Unit
) {
    val palette = remember(seed) { Md3Palettes(seed) }
    // 用真实的角色色而不是种子本身：用户选的是「这个色板长什么样」，
    // 而种子色在浅色主题里根本不会直接出现在界面上（primary 是它的 tone 40）。
    val shown = remember(seed, dark) { palette.primary.tone(if (dark) 80 else 40) }
    val onShown = remember(seed, dark) { palette.primary.tone(if (dark) 20 else 100) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(shown)
                .border(
                    width = if (selected) 2.5.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.outlineVariant,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) Icon(Icons.Filled.Check, contentDescription = null, tint = onShown)
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WallpaperSwatch(selected: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = if (selected) 2.5.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.outlineVariant,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (selected) Icons.Filled.Check else Icons.Filled.Wallpaper,
                contentDescription = "跟随壁纸",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            "壁纸",
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 真实色板预览：直接套一遍生成的 ColorScheme，看到的颜色就是选完之后整个 app 的颜色。
 * 不自己拼「近似色」，否则预览和实际对不上时，用户会以为主题没生效。
 */
@Composable
private fun ThemePreview(seed: Color, dark: Boolean) {
    val scheme = remember(seed, dark) { if (dark) md3DarkScheme(seed) else md3LightScheme(seed) }
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ShapeChip("主色", MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
                    ShapeChip(
                        "容器",
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    ShapeChip(
                        "第三色",
                        MaterialTheme.colorScheme.tertiaryContainer,
                        MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "表面上的正文",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            "错误",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShapeChip(label: String, background: Color, content: Color) {
    Surface(shape = RoundedCornerShape(12.dp), color = background) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelSmall,
            color = content
        )
    }
}
