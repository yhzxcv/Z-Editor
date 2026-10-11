package com.example.z_editor.datapack.ui

/**
 * GIF 导出产物命名：`<PAM 基名>[_<时间线名>][_<标签段名>]`。
 * 时间线与标签是资源名（`akee_52x24` 这类），直接拼进文件名不可靠，先过 [sanitizeFileSegment]。
 */
internal fun gifBaseName(pamBase: String, timelineName: String, label: String?): String = listOfNotNull(
    pamBase.ifBlank { "pam" },
    sanitizeFileSegment(timelineName).takeIf { it.isNotEmpty() },
    label?.let { sanitizeFileSegment(it) }?.takeIf { it.isNotEmpty() },
).joinToString("_")

/**
 * 文件名段清洗：保留字母数字（含 CJK）与 `_` `-` `.`，其余（空格、标点、`/\:*?"<>|` 等）
 * 一律换成 `_`；首尾分隔符剪掉；超长截断。洗完为空返回 ""，要不要这个段由调用方决定。
 */
internal fun sanitizeFileSegment(s: String, maxLength: Int = 40): String {
    val sb = StringBuilder(s.length)
    for (c in s) {
        sb.append(
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') c else '_'
        )
    }
    return sb.toString()
        .take(maxLength)
        .trim('_', '-', '.')
}
