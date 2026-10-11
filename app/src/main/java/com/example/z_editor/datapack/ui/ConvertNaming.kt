package com.example.z_editor.datapack.ui

import java.io.File

internal fun withTargetExtension(baseName: String, extension: String): String = when {
    baseName.endsWith(".$extension", ignoreCase = true) -> baseName
    baseName.endsWith(".") -> "$baseName$extension"
    else -> "$baseName.$extension"
}

/**
 * 产物命名规则：扩展名改变时直接用新扩展名（如 foo.rton → foo.json）；基名已带目标扩展名时
 * 不重复追加（level.json.rton → level.json，见 [withTargetExtension]）；扩展名不变或目标
 * 已存在（冲突）时在文件名末尾追加 `~` 直到不冲突（foo.rton → foo.rton~）。只换扩展名、不动目录。
 */
internal fun resolveUniqueOutputName(dir: File?, baseName: String, extension: String): String {
    var name = withTargetExtension(baseName, extension)
    while (dir != null && File(dir, name).exists()) name += "~"
    return name
}
