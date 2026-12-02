package cn.cloudbuddy.app.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import cn.cloudbuddy.app.BuildConfig
import cn.cloudbuddy.app.data.AppUiState
import cn.cloudbuddy.app.data.BuddyRepository
import cn.cloudbuddy.app.data.EndpointResolver

/**
 * 设置二级页的通用骨架。
 *
 * 设置项多到一屏放不下之后，按主题拆成二级页比继续往下堆更符合「找得到」这个目标：
 * 用户打开设置时想的是「改主题」或「换模型」，不是一个超长列表里的第 17 个开关。
 * 每页只保留同一主题的项，标题栏带返回。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPageScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (PaddingValues) -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding -> content(padding) }
}

/** 二级页统一用的列表容器：内边距与间隔跟首页保持一致，切页时视觉不跳。 */
@Composable
internal fun SettingsList(
    padding: PaddingValues,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit
) {
    LazyColumn(
        modifier = Modifier.padding(padding).fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
internal fun SectionTitle(text: String, icon: ImageVector, hint: String? = null) {
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp)
        ) {
            Icon(icon, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        // 一句话交代这一栏管哪套会话。设置里最容易迷路的地方不是「找不到开关」，
        // 是「不知道这个开关对谁生效」——两套后端并存时尤其如此。
        if (hint != null) {
            Text(
                hint,
                modifier = Modifier.padding(start = 4.dp, top = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 列表里的一个分组标题。
 *
 * 单独给 contentType 是为了把「标题槽位」和「卡片槽位」分开：两者高度差十倍，
 * 混用同一批槽位时，滚动经过交界处每个槽位都要丢掉旧的组合再建新的，
 * 视觉上就是一跳一跳的。
 */
internal fun LazyListScope.title(text: String, icon: ImageVector, hint: String? = null) {
    item(key = "title:$text", contentType = "title") { SectionTitle(text, icon, hint) }
}

@Composable
internal fun SettingCard(content: @Composable () -> Unit) {
    // 用 Surface 而不是 Card：Card 默认带 1dp 阴影，阴影在滚动时每帧都要重绘
    // （模糊半径扩大脏区），一屏十来张卡就是设置页卡顿的主因。颜色差已经够分层。
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column { content() }
    }
}

@Composable
internal fun SettingRow(
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit = {}
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(10.dp))
        trailing()
    }
}

/**
 * 首页的一个入口行：点进二级页。
 *
 * 右侧固定给一个箭头，别再放「当前值」——有的项值很长（接口地址），
 * 塞在箭头左边会被挤成两行；当前值统一放副标题，扫一眼就够。
 */
@Composable
internal fun SettingsEntryRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 一行标题 + 副标题 + 一排可选项（用于「渲染多少轮」「超时多少秒」）。
 *
 * [customRange] 非空时多给一个「自定义」项：固定档位总有不够用的时候，
 * 而把每个数字都做成 chip 只会让这一行变成一条滚动条。当前值不在 [options] 里时，
 * 那个 chip 直接显示成「自定义 37」，用户一眼知道现在是自己填的值。
 */
@Composable
internal fun ChipSetting(
    title: String,
    subtitle: String,
    options: List<Pair<Int, String>>,
    selected: Int,
    customRange: IntRange? = null,
    onSelect: (Int) -> Unit
) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    Chips(
        title = title,
        subtitle = subtitle,
        options = options,
        selected = selected,
        onSelect = onSelect,
        extra = customRange?.let { range ->
            {
                val isCustom = options.none { it.first == selected }
                Chip(
                    label = if (isCustom) "自定义 $selected" else "自定义",
                    active = isCustom,
                    onClick = {
                        draft = if (isCustom) selected.toString() else ""
                        editing = true
                    }
                )
                if (editing) {
                    NumberInputDialog(
                        title = title,
                        initial = draft,
                        range = range,
                        onDismiss = { editing = false },
                        onConfirm = {
                            editing = false
                            onSelect(it)
                        }
                    )
                }
            }
        }
    )
}

/** 字符串取值的同款选项行（折叠方式、主题这种非数值设置用）。 */
@Composable
internal fun ChipSetting(
    title: String,
    subtitle: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) = Chips(title, subtitle, options, selected, onSelect)

@Composable
internal fun <T> Chips(
    title: String,
    subtitle: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    /** 额外的一个 chip（「自定义」这类需要弹窗的项；放进来才能跟其余选项同排换行）。 */
    extra: (@Composable () -> Unit)? = null,
) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // 一排 chip 用 FlowRow 会更好，但这里选项最多五六个，一行放得下；
        // 加「自定义」后若机型很窄会挤，改用可换行的 Column 反而更难看，先按行铺。
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) ->
                Chip(label = label, active = selected == value) { onSelect(value) }
            }
            extra?.invoke()
        }
    }
}

@Composable
internal fun Divider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/** 用系统浏览器打开链接；没有可用应用时提示，而不是静默失败。 */
internal fun openUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
        .onFailure {
            Toast.makeText(context, "没有可以打开链接的应用", Toast.LENGTH_SHORT).show()
        }
}

/**
 * ~~是否跟随上游更新~~ 已废弃删除：Release 现在发在本仓库（REPO_SLUG），
 * 三个包由 CI 用同一把正式签名出，共存版下载自己档位的 APK 同样能覆盖升级。
 * 应用内更新按 `Edition.name` 匹配资产，不再有「哪一版不能自查更新」的分支。
 */

/** 自定义端点的一句话摘要：首页入口与推理引擎页共用，避免两处说法不一致。 */
internal fun customApiSummary(repo: BuddyRepository, ui: AppUiState): String {
    val providers = ui.llmProviders
    if (providers.isEmpty()) {
        // 一个提供商都没有：回落旧的全局端点（迁移前的老数据）。
        val base = repo.settings.customBaseUrl
        if (base.isBlank()) return "未配置接口地址"
        val host = EndpointResolver.resolve(base).baseUrl
            .removePrefix("https://").removePrefix("http://").trimEnd('/')
        val model = repo.settings.customModelId.ifBlank { "未选模型" }
        val count = ui.customModels.size
        return host + " · " + model + if (count > 0) " · $count 个模型" else ""
    }
    // 有提供商（多提供商重构后的常态）：给「几个提供商、几个模型、当前用哪个」，
    // 只看全局字段就会永远显示「未配置」，正是之前用户报的问题。
    val count = ui.customModels.size
    val current = ui.customModels.firstOrNull { it.selKey == repo.settings.customModelId }
    return buildString {
        append("${providers.size} 个提供商")
        if (count > 0) append(" · $count 个模型") else append(" · 还没加模型")
        current?.let { append(" · 当前 ${it.title}") }
    }
}

/** 提示词片段的一句话摘要。空着时给一句用法提示，免得入口看起来像个没用的开关。 */
internal fun promptSummary(ui: AppUiState): String {
    val all = ui.promptPresets
    if (all.isEmpty()) return "放编码规范、项目约定这类可复用的要求"
    val enabled = all.count { it.enabled }
    return "已启用 $enabled 条 · 共 ${all.size} 条"
}

/** 圆角小 chip，选项行与「自定义」共用同一套外观。 */
@Composable
internal fun Chip(label: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (active) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 填一个数字的弹窗（自定义轮数 / 秒数用）。
 *
 * 输入不合规时确认键置灰而不是「点了没反应」：用户填了 5000 却点不动按钮，
 * 只会以为界面卡了。提示里写清合法区间，一次填对。
 */
@Composable
internal fun NumberInputDialog(
    title: String,
    initial: String,
    range: IntRange,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    val value = text.trim().toIntOrNull()
    val valid = value != null && value in range
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { input -> text = input.filter { it.isDigit() }.take(4) },
                    singleLine = true,
                    label = { Text("数值（${range.first}–${range.last}）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                if (text.isNotBlank() && !valid) {
                    Text(
                        "请填 ${range.first} 到 ${range.last} 之间的整数",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { value?.let(onConfirm) }
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
