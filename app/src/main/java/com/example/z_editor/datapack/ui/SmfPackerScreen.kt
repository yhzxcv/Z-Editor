package com.example.z_editor.datapack.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.example.z_editor.datapack.smf.SmfPacker
import com.example.z_editor.ui.theme.PvzBluePrimary
import com.example.z_editor.views.components.rememberDebouncedClick
import com.example.z_editor.views.editor.pages.others.EditorHelpDialog
import com.example.z_editor.views.editor.pages.others.HelpSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SMF/RSB Packer screen.
 *
 * Directory structure (auto-created under SAF root):
 *   packer/original/  — template .rsb/.smf files
 *   packer/patches/   — patch files, mirroring the package's internal structure
 *                       (structured path match first, flat basename fallback)
 *   packer/output/    — packed output files
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmfPackerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val handleBack = rememberDebouncedClick { onBack() }

    val prefs = remember { context.getSharedPreferences("datapack_prefs", Context.MODE_PRIVATE) }
    val mainPrefs = remember { context.getSharedPreferences("prefs", Context.MODE_PRIVATE) }

    // SAF root
    var rootFolderUri by remember {
        mutableStateOf(
            mainPrefs.getString("folder_uri", null)?.toUri()
                ?: prefs.getString("datapack_folder_uri", null)?.toUri()
        )
    }

    // Sub-directory URIs
    var originalDirUri by remember { mutableStateOf<Uri?>(null) }
    var patchesDirUri by remember { mutableStateOf<Uri?>(null) }
    var outputDirUri by remember { mutableStateOf<Uri?>(null) }

    // Template files in packer/original/
    var templateFiles by remember { mutableStateOf<List<DisplayFile>>(emptyList()) }
    var selectedTemplate by remember { mutableStateOf<DisplayFile?>(null) }

    // Patch files in packer/patches/
    var patchFiles by remember { mutableStateOf<List<DisplayFile>>(emptyList()) }
    var patchCount by remember { mutableStateOf(0) }

    // Output name
    var outputName by remember { mutableStateOf("") }

    // State
    var isPacking by remember { mutableStateOf(false) }
    var packResult by remember { mutableStateOf<SmfPacker.PackResult?>(null) }
    var packError by remember { mutableStateOf<String?>(null) }

    // 与顶部箭头的置灰读同一个标志，故放在 isPacking 声明之后
    BusyBackHandler(busy = isPacking, busyMessage = "打包中，完成前无法返回", onBack = handleBack)

    // Key dialog
    var encryptionKey by remember { mutableStateOf(prefs.getString("encryption_key", "") ?: "") }
    var showKeyDialog by remember { mutableStateOf(false) }
    var keyInput by remember { mutableStateOf(encryptionKey) }
    var showHelpDialog by remember { mutableStateOf(false) }

    val themeColor = PvzBluePrimary

    // ---- Helpers ----

    /** Ensure packer/ subdirectories exist, create if missing */
    fun ensurePackerDirs() {
        val root = rootFolderUri ?: return
        val rootDoc = DocumentFile.fromTreeUri(context, root) ?: return

        fun getOrCreateDir(parent: DocumentFile, name: String): DocumentFile? {
            val existing = parent.findFile(name)
            if (existing != null && existing.isDirectory) return existing
            return parent.createDirectory(name)
        }

        val packerDir = getOrCreateDir(rootDoc, "packer") ?: return
        originalDirUri = getOrCreateDir(packerDir, "original")?.uri
        patchesDirUri = getOrCreateDir(packerDir, "patches")?.uri
        outputDirUri = getOrCreateDir(packerDir, "output")?.uri
    }

    fun scanTemplates() {
        val dirUri = originalDirUri ?: return
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                val dir = DocumentFile.fromTreeUri(context, dirUri)
                    ?: return@withContext emptyList<DisplayFile>()
                dir.listFiles()
                    .filter { it.isFile }
                    .mapNotNull { f ->
                        val name = f.name ?: return@mapNotNull null
                        DisplayFile(name, f.uri, f.length())
                    }
                    .sortedBy { it.name.lowercase() }
            }
            templateFiles = files
            // Auto-select first template if none selected
            if (selectedTemplate == null && files.isNotEmpty()) {
                selectedTemplate = files.first()
                // Output same name as template
                outputName = files.first().name
            }
        }
    }

    fun scanPatches() {
        val dirUri = patchesDirUri ?: return
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                val dir = DocumentFile.fromTreeUri(context, dirUri)
                    ?: return@withContext emptyList<DisplayFile>()
                val out = mutableListOf<DisplayFile>()
                // Recursive scan — list each patch by relative path so the user can
                // verify structure-based placement at a glance.
                fun walk(d: DocumentFile, prefix: String) {
                    for (f in d.listFiles()) {
                        if (f.isDirectory) {
                            val dirName = f.name ?: continue
                            walk(f, if (prefix.isEmpty()) dirName else "$prefix/$dirName")
                        } else {
                            val n = f.name ?: continue
                            val rel = if (prefix.isEmpty()) n else "$prefix/$n"
                            out.add(DisplayFile(rel, f.uri, f.length()))
                        }
                    }
                }
                walk(dir, "")
                out.sortedBy { it.name.lowercase() }
            }
            patchFiles = files
            patchCount = files.size
        }
    }

    fun doPack() {
        val template = selectedTemplate ?: return
        val outDir = outputDirUri ?: return
        if (outputName.isBlank()) {
            Toast.makeText(context, "请输入输出文件名", Toast.LENGTH_SHORT).show()
            return
        }
        // Ensure .smf extension
        val finalName = if (outputName.endsWith(".smf", true) || outputName.endsWith(".rsb", true))
            outputName else "$outputName.smf"

        isPacking = true
        packResult = null
        packError = null

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SmfPacker.packSmf(
                    context = context,
                    templateUri = template.uri,
                    patchDirUri = patchesDirUri!!,
                    outputUri = outDir,
                    outputName = finalName
                )
            }

            isPacking = false

            result.fold(
                onSuccess = { r ->
                    packResult = r
                    val skipped = r.ambiguousPatches.size + r.unmatchedPatches.size
                    when {
                        skipped > 0 -> Toast.makeText(
                            context,
                            "打包完成，但有 $skipped 个补丁文件无法匹配（已跳过，详见结果卡）",
                            Toast.LENGTH_LONG
                        ).show()
                        r.patchesApplied == 0 -> Toast.makeText(
                            context,
                            "未检测到匹配的补丁文件，已保存原文件",
                            Toast.LENGTH_LONG
                        ).show()
                        else -> Toast.makeText(
                            context,
                            "打包完成！${r.subgroupsModified} 个子组, ${r.patchesApplied} 个文件补丁已注入",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    // Refresh patches (in case the user packs again with different patches)
                    scanPatches()
                },
                onFailure = { e ->
                    val msg = e.message ?: "未知错误"
                    packError = msg
                    Toast.makeText(context, "打包失败: $msg", Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    // ---- Init ----
    LaunchedEffect(Unit) {
        ensurePackerDirs()
        scanTemplates()
        scanPatches()
    }

    // ---- UI ----
    Scaffold(
        modifier = Modifier.pointerInput(Unit) {
            detectTapGestures(onTap = { focusManager.clearFocus() })
        },
        topBar = {
            TopAppBar(
                title = { Text("数据包补丁", fontWeight = FontWeight.Bold, fontSize = 22.sp) },
                navigationIcon = {
                    // 跑动中不给走：任务跑在页面 scope 上，走了既没结果也没提示
                    IconButton(
                        onClick = handleBack,
                        // 与 enabled 一起压 alpha 才看得出灰：Icon 写死了 tint，光靠 enabled=false
                        // 压不动它。
                        modifier = Modifier.alpha(if (isPacking) DISABLED_ALPHA else 1f),
                        enabled = !isPacking
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            "返回",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        scanTemplates()
                        scanPatches()
                    }) {
                        Icon(
                            Icons.Default.Refresh,
                            "刷新",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                    IconButton(onClick = { keyInput = encryptionKey; showKeyDialog = true }) {
                        Icon(
                            Icons.Default.Key,
                            "密钥",
                            tint = if (encryptionKey.isNotBlank()) Color(0xFFFFD54F)
                            else MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.7f)
                        )
                    }
                    IconButton(onClick = { showHelpDialog = true }) {
                        Icon(
                            Icons.AutoMirrored.Filled.HelpOutline,
                            "帮助",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = themeColor,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ---- Template selection ----
            item {
                SectionHeader(
                    icon = Icons.Default.InsertDriveFile, title = "选择数据包",
                    subtitle = "来自 packer/original/"
                )
            }

            if (templateFiles.isEmpty()) {
                item {
                    EmptyHint(
                        icon = Icons.Default.FolderOff,
                        message = "请将 .rsb.smf 数据包放入",
                        path = "packer/original/"
                    )
                }
            } else {
                items(templateFiles) { file ->
                    val isSelected = selectedTemplate == file
                    TemplateCard(
                        name = file.name,
                        size = file.size,
                        isSelected = isSelected,
                        themeColor = themeColor,
                        enabled = true,
                        onClick = {
                            selectedTemplate = file
                            outputName = file.name
                        }
                    )
                }
            }

            // ---- Patches ----
            item {
                Spacer(Modifier.height(8.dp))
                SectionHeader(
                    icon = Icons.Default.Folder, title = "补丁文件",
                    subtitle = "来自 packer/patches/"
                )
            }

            if (patchFiles.isEmpty()) {
                item {
                    EmptyHint(
                        icon = Icons.Default.NoteAdd,
                        message = "请将修改后的补丁文件放入",
                        path = "packer/patches/"
                    )
                }
            } else {
                items(patchFiles.take(50)) { file ->
                    PatchFileRow(file)
                }
                if (patchFiles.size > 50) {
                    item {
                        Text(
                            "... 还有 ${patchFiles.size - 50} 个文件未显示",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp)
                        )
                    }
                }
                item {
                    Text(
                        "$patchCount 个补丁文件就绪，默认按目录结构匹配，未找到再回退文件名",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 8.dp, top = 4.dp)
                    )
                }
            }

            // ---- Output name ----
            item {
                Spacer(Modifier.height(8.dp))
                SectionHeader(
                    icon = Icons.Default.SaveAlt, title = "输出文件名",
                    subtitle = "将保存到 packer/output/"
                )
            }

            item {
                OutlinedTextField(
                    value = outputName,
                    onValueChange = { outputName = it },
                    label = { Text("文件名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = themeColor,
                        focusedLabelColor = themeColor,
                        cursorColor = themeColor
                    )
                )
            }

            // ---- Patch issue report (ambiguous / unmatched) ----
            packResult?.let { result ->
                if (result.ambiguousPatches.isNotEmpty() || result.unmatchedPatches.isNotEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiary),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.Warning,
                                        null,
                                        tint = MaterialTheme.colorScheme.onTertiary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "补丁匹配问题", fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onTertiary
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                result.ambiguousPatches.forEach { a ->
                                    Text(
                                        "· '${a.patch}' 匹配到多个同名文件，已跳过：${a.matches.joinToString(", ")}",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onTertiary.copy(alpha = 0.8f)
                                    )
                                }
                                result.unmatchedPatches.forEach { u ->
                                    Text(
                                        "· '${u}' 在包内找不到对应路径，已跳过",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onTertiary.copy(alpha = 0.8f)
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "未处理的补丁会被跳过，其它补丁正常打包。",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onTertiary.copy(alpha = 0.6f)
                                )
                            }
                        }
                    }
                }
            }

            // ---- Result ----
            packResult?.let { result ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    when {
                                        result.patchesApplied > 0 -> "打包成功"
                                        result.ambiguousPatches.isNotEmpty()
                                                || result.unmatchedPatches.isNotEmpty() -> "打包完成（有补丁被跳过）"
                                        else -> "未注入任何补丁"
                                    },
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontSize = 16.sp
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            ResultRow("输出文件", result.outputName)
                            if (result.newFormat) ResultRow("容器格式", "新版 zstd")
                            ResultRow("补丁注入", "${result.patchesApplied} 个文件")
                            ResultRow("子组修改", "${result.subgroupsModified} 个")
                            if (result.flatFallbackCount > 0) {
                                ResultRow("文件名回退", "${result.flatFallbackCount} 个")
                            }
                            ResultRow("输出大小", formatSize(result.outputSize))
                            result.tagName?.let { ResultRow("校验文件", it) }
                        }
                    }
                }
            }

            packError?.let { error ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Error,
                                    null,
                                    tint = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "打包失败", fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onError, fontSize = 16.sp
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(error, fontSize = 13.sp, color = MaterialTheme.colorScheme.onError)
                        }
                    }
                }
            }

            // ---- Pack button ----
            item {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { doPack() },
                    enabled = selectedTemplate != null && !isPacking,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = themeColor),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (isPacking) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(12.dp))
                        Text("打包中...", fontSize = 16.sp)
                    } else {
                        Icon(Icons.Default.Archive, null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("开始打包", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // ---- Info footer ----
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "补丁默认按数据包内部目录结构匹配：在 packer/patches/ 下按包内路径" +
                            "建子目录放置文件（patches 根目录 = 包根目录）。\n若按结构找不到对应路径，则回退到按文件名匹配；" +
                            "若存在多个同名文件无法确定，该补丁会被跳过并在结果中提示。\n" +
                            "输出文件将保存到 packer/output/ 目录。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item { Spacer(Modifier.height(32.dp)) }
        }
    }

    // ---- Help dialog ----
    if (showHelpDialog) {
        EditorHelpDialog(
            title = "数据包补丁说明",
            onDismiss = { showHelpDialog = false },
            themeColor = themeColor
        ) {
            HelpSection(
                title = "功能介绍",
                body = "数据包补丁工具用于向游戏数据包（SMF/RSB 容器文件）中注入修改后的文件。你不需要解包整个容器，只需提供要替换的文件即可。"
            )
            HelpSection(
                title = "使用步骤",
                body = "1. 将原始数据包文件（.smf 或 .rsb）放入 packer/original/ 目录\n" +
                        "2. 将修改后的补丁文件放入 packer/patches/ 目录\n" +
                        "3. 优先按数据包内部目录结构放置（在 patches 下按包内路径建子目录）\n" +
                        "4. 若按结构找不到对应路径，会回退到按文件名匹配\n" +
                        "5. 选择数据包模板，确认输出文件名，点击「开始打包」"
            )
            HelpSection(
                title = "目录结构",
                body = "packer/original/ — 存放原始数据包模板\n" +
                        "packer/patches/ — 存放修改后的补丁文件（按包内路径建子目录）\n" +
                        "packer/output/ — 打包输出目录"
            )
            HelpSection(
                title = "新版数据包（4.3.0+）",
                body = "• 自动识别新版 zstd 容器，走独立打包引擎\n" +
                        "• 仅支持替换已有文件：不新增、不删除\n" +
                        "• 不支持修改图像子组（PTX），也不支持 .rsg 整组覆盖\n" +
                        "• 补丁按原样写入，不会自动做 .json → RTON 加密（需要时先用 RTON 转换）\n" +
                        "• 会在输出目录自动写出 <X>.rsb.tag.smf 校验文件，必须与数据包一起安装"
            )
            HelpSection(
                title = "注意事项",
                body = "• 匹配不区分大小写\n" +
                        "• 默认按结构匹配：补丁相对路径 = 包内路径，放在子目录后只匹配该完整路径，不会误匹配其它重名文件\n" +
                        "• 结构未命中时回退按文件名匹配；若包内存在多个同名文件无法确定目标，该补丁会被跳过并在结果中提示\n" +
                        "• 完全匹配不到任何文件的补丁也会被报告\n" +
                        "• 输出文件默认与模板同名，可手动修改\n" +
                        "• 操作前建议备份原始文件"
            )
        }
    }

    // ---- Key dialog ----
    if (showKeyDialog) {
        AlertDialog(
            onDismissRequest = { showKeyDialog = false },
            title = { Text("设置加密密钥") },
            text = {
                OutlinedTextField(
                    value = keyInput, onValueChange = { keyInput = it },
                    label = { Text("PvZ2 密钥") }, singleLine = true,
                    colors = datapackFieldColors(themeColor)
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = themeColor),
                    onClick = {
                        encryptionKey = keyInput.trim()
                        prefs.edit { putString("encryption_key", encryptionKey) }
                        showKeyDialog = false
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showKeyDialog = false }) {
                    Text("取消", color = themeColor)
                }
            }
        )
    }
}

// ---- Data ----

private data class DisplayFile(
    val name: String,
    val uri: Uri,
    val size: Long
)

// ---- Components ----

@Composable
private fun PatchFileRow(file: DisplayFile) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Spacer(Modifier.width(4.dp))
        Icon(
            Icons.Default.InsertDriveFile, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            file.name, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            formatSize(file.size), fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
    }
}
