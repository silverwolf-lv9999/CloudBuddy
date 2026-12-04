package cn.cloudbuddy.app.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cn.cloudbuddy.app.data.BuddyRepository
import cn.cloudbuddy.app.data.net.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import cn.cloudbuddy.app.data.session.SessionBackup

/**
 * 备份与恢复。
 *
 * 分两块，对应两种完全不同的处境：
 * 1. **本机文件**：换手机、重装、把记录发给别人时用。系统文件选择器选路径，
 *    导出一份 JSON；导入时按会话合并（见 SessionBackup.merge）。
 * 2. **WebDAV**：日常自动化的那一半——填一次地址账号，之后点「立即备份」就传到
 *    自己的网盘（坚果云 / Nextcloud / NAS 都行），换设备后从同一目录恢复。
 *
 * 页面结构照 RikkaHub 的备份页（服务器/账号/密码/路径 → 测试连接 → 立即备份 →
 * 恢复列表），只是把 S3 与定时提醒去掉了：这个应用的记录本机就有，用户要的是
 * 「别丢」和「换设备能带走」，不需要再造一套对象存储与提醒。
 */
@Composable
internal fun BackupSettingsPage(repo: BuddyRepository, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var busy by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    var url by remember { mutableStateOf(repo.settings.webdavUrl) }
    var user by remember { mutableStateOf(repo.settings.webdavUser) }
    var pass by remember { mutableStateOf(repo.settings.webdavPass) }
    var path by remember { mutableStateOf(repo.settings.webdavPath) }
    var lastBackup by remember { mutableStateOf(repo.settings.webdavLastBackup) }

    var remoteOpen by remember { mutableStateOf(false) }
    var remote by remember { mutableStateOf<List<WebDavClient.RemoteFile>>(emptyList()) }

    fun report(text: String, error: Boolean) {
        status = text
        statusError = error
    }

    // 导出：系统选择器给个默认文件名，用户自己挑目录。
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "导出中"
            val (json, sessions, messages) = repo.exportCustomSessions()
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("写不进这个位置")
                }.isSuccess
            }
            busy = ""
            if (ok) report("已导出 $sessions 个会话、$messages 条消息", false)
            else report("导出失败：这个位置不可写，换一个目录试试", true)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "导入中"
            val raw = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        // 备份是纯文本，正常几十 KB；给到 32MB 上限防止误选大文件把内存吃满。
                        val buf = ByteArray(32 * 1024 * 1024)
                        var read = 0
                        while (read < buf.size) {
                            val n = input.read(buf, read, buf.size - read)
                            if (n <= 0) break
                            read += n
                        }
                        String(buf, 0, read, Charsets.UTF_8)
                    } ?: error("读不到这个文件")
                }
            }
            val text = raw.getOrNull()
            busy = ""
            if (text == null) {
                report("读取失败：文件打不开", true)
            } else {
                val r = repo.importCustomSessions(text)
                r.onSuccess { report(it, false) }.onFailure { report("导入失败：" + it.message, true) }
            }
        }
    }

    SettingsPageScaffold("备份与恢复", onBack) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("本机记录", style = MaterialTheme.typography.titleSmall)
            SettingCard {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "自定义模型会话的记录只存在这台手机上（推理在本机跑，云端没有这些消息）。" +
                            "换手机、重装前先导出一份；导入按会话合并，不会覆盖这台设备上更新的内容。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = busy.isEmpty(),
                            onClick = {
                                exportLauncher.launch(
                                    cn.cloudbuddy.app.data.session.SessionBackup.FILE_PREFIX + "-" +
                                        SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
                                )
                            }
                        ) {
                            Icon(Icons.Filled.SaveAlt, null, Modifier.size(18.dp))
                            Text("  导出到文件")
                        }
                        OutlinedButton(
                            enabled = busy.isEmpty(),
                            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                        ) {
                            Icon(Icons.Filled.Description, null, Modifier.size(18.dp))
                            Text("  从文件导入")
                        }
                    }
                }
            }

            Text("WebDAV", style = MaterialTheme.typography.titleSmall)
            SettingCard {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "备份传到自己的网盘，换设备后从同一目录恢复。坚果云要用「应用密码」而不是登录密码；" +
                            "Nextcloud 填到 …/remote.php/dav/files/用户名/ 这一级。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it; repo.settings.webdavUrl = it },
                        label = { Text("服务器地址") },
                        placeholder = { Text("https://dav.jianguoyun.com/dav/") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = user,
                            onValueChange = { user = it; repo.settings.webdavUser = it },
                            label = { Text("账号") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = pass,
                            onValueChange = { pass = it; repo.settings.webdavPass = it },
                            label = { Text("密码") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = path,
                        onValueChange = { path = it; repo.settings.webdavPath = it },
                        label = { Text("远端目录") },
                        placeholder = { Text("CloudBuddy") },
                        singleLine = true,
                        supportingText = {
                            Text("目录不存在会自动创建；留空用 CloudBuddy。", style = MaterialTheme.typography.labelSmall)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = busy.isEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = "连接中"
                                    val r = repo.webdavTest()
                                    busy = ""
                                    r.onSuccess { report(it, false) }
                                        .onFailure { report("连接失败：" + it.message, true) }
                                }
                            }
                        ) { Text("测试连接") }

                        Button(
                            enabled = busy.isEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = "备份中"
                                    val r = repo.webdavBackup()
                                    busy = ""
                                    r.onSuccess {
                                        lastBackup = repo.settings.webdavLastBackup
                                        report(it, false)
                                    }.onFailure { report("备份失败：" + it.message, true) }
                                }
                            }
                        ) {
                            Icon(Icons.Filled.CloudUpload, null, Modifier.size(18.dp))
                            Text("  立即备份")
                        }

                        OutlinedButton(
                            enabled = busy.isEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = "读取列表"
                                    val r = repo.webdavBackups()
                                    busy = ""
                                    r.onSuccess { list ->
                                        remote = list
                                        if (list.isEmpty()) {
                                            report("远端目录里还没有备份文件", true)
                                        } else {
                                            remoteOpen = true
                                        }
                                    }.onFailure { report("读取失败：" + it.message, true) }
                                }
                            }
                        ) {
                            Icon(Icons.Filled.Restore, null, Modifier.size(18.dp))
                            Text("  恢复")
                        }
                    }

                    if (lastBackup > 0) {
                        Text(
                            "上次备份：" + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(lastBackup)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (busy.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(busy + "…", style = MaterialTheme.typography.bodySmall)
                }
            }
            status?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary
                )
            }
        }
    }

    if (remoteOpen) {
        AlertDialog(
            onDismissRequest = { remoteOpen = false },
            title = { Text("选择要恢复的备份") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    remote.forEach { file ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            TextButton(
                                enabled = busy.isEmpty(),
                                onClick = {
                                    remoteOpen = false
                                    scope.launch {
                                        busy = "恢复中"
                                        val r = repo.webdavRestore(file.name)
                                        busy = ""
                                        r.onSuccess { report(it, false) }
                                            .onFailure { report("恢复失败：" + it.message, true) }
                                    }
                                }
                            ) {
                                Column {
                                    Text(file.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        formatSize(file.size) + " · " +
                                            if (file.modifiedAt > 0) {
                                                SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(file.modifiedAt))
                                            } else {
                                                "时间未知"
                                            },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { remoteOpen = false }) { Text("关闭") } }
        )
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
