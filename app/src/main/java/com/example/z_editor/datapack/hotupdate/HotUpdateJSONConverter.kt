package com.example.z_editor.datapack.hotupdate

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.example.z_editor.datapack.crypto.Pvz2Crypto
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Hot-update JSON ↔ normal JSON file converter, SAF-aware.
 *
 * Format: Base64(0x1000 + Rijndael-192-CBC(0xDEADFED4 + zlib(JSON))) —— 与 RTON 同一套加密，只是管线顺序不同。
 * Ported from scripts/hujson/PvZ2_Level_Tool.py + packer.py.
 *
 * Base64 用的是 Kotlin 标准库而**不是** `android.util.Base64`：后者在 JVM 单测里只有 stub，
 * 会把这几个纯逻辑函数拖成 "not mocked" 失败。也**不能**换成 `java.util.Base64`（API 26+，本项目 minSdk 24）。
 */
@OptIn(ExperimentalEncodingApi::class)
object HotUpdateJSONConverter {

    fun convertToNormalJson(
        context: Context,
        inputUri: Uri,
        outputDirUri: Uri,
        outputName: String,
        key: String
    ): Result<String> {
        return try {
            val inputStr = context.contentResolver.openInputStream(inputUri)!!.use {
                it.readBytes().toString(Charsets.UTF_8)
            }

            // base64 → strip 0x1000 → Rijndael decrypt → strip 0xDEADFED4 → zlib decompress
            val decoded = decodeHotUpdateString(inputStr, key)

            // 用 octet-stream 而非 application/json：DocumentsProvider 会按 MIME 给不带 .json
            // 后缀的名字补扩展名，导致 foo.json~ 被写成 foo.json~.json（覆盖检查归调用方）
            writeFile(
                context,
                outputDirUri,
                outputName,
                decoded.toByteArray(Charsets.UTF_8),
                "application/octet-stream"
            )
            Result.success(outputName)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun convertToHotUpdateJson(
        context: Context,
        inputUri: Uri,
        outputDirUri: Uri,
        outputName: String,
        key: String
    ): Result<String> {
        return try {
            val inputStr = context.contentResolver.openInputStream(inputUri)!!.use {
                it.readBytes().toString(Charsets.UTF_8)
            }

            // zlib compress → add 0xDEADFED4 → Rijndael encrypt → add 0x1000 → base64
            val encoded = encodeHotUpdateString(inputStr, key)

            // 同上：octet-stream 避免 DocumentsProvider 补出 foo.json~.json（覆盖检查归调用方）
            writeFile(
                context,
                outputDirUri,
                outputName,
                encoded.toByteArray(Charsets.UTF_8),
                "application/octet-stream"
            )
            Result.success(outputName)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** SAF write helper */
    private fun writeFile(
        context: Context,
        dirUri: Uri,
        fileName: String,
        data: ByteArray,
        mimeType: String
    ) {
        val dir = DocumentFile.fromTreeUri(context, dirUri)!!
        val existing = dir.findFile(fileName)
        if (existing != null) {
            existing.delete()
        }
        val file = dir.createFile(mimeType, fileName)
            ?: throw Exception("Failed to create file $fileName")
        context.contentResolver.openOutputStream(file.uri)!!.use { it.write(data) }
    }

    /** Detect if a file content is a hot-update JSON (base64-encoded encrypted data). */
    fun isHotUpdateFormat(content: String): Boolean {
        val trimmed = content.trim()
        return try {
            val decoded = Base64.Mime.decode(trimmed)
            // starts with the 0x1000 header
            decoded.size >= 2 && decoded[0] == 0x10.toByte() && decoded[1] == 0x00.toByte()
        } catch (_: Exception) {
            false
        }
    }

    // ---- Low-level encode/decode ----

    fun decodeHotUpdateString(input: String, key: String): String {
        val trimmed = input.trim()
        return try {
            // 用 Mime 而非 Default：Mime 忽略折行，外部工具产出的热更新文件可能是折行的
            val raw = Base64.Mime.decode(trimmed)

            val data = if (raw.size >= 2 && raw[0] == 0x10.toByte() && raw[1] == 0x00.toByte()) {
                raw.copyOfRange(2, raw.size)
            } else {
                raw
            }

            // Rijndael decrypt（padding 由 cipher 内部处理）
            val keyBytes = Pvz2Crypto.prepareKey(key)
            val cipher = com.example.z_editor.datapack.crypto.RijndaelCbc(keyBytes, 24)
            val decrypted = cipher.decrypt(data)

            val decompressed = Pvz2Crypto.popcapZlibDecompress(decrypted)

            var end = decompressed.size
            while (end > 0 && decompressed[end - 1] == 0.toByte()) end--
            String(decompressed, 0, end, Charsets.UTF_8)
        } catch (e: Exception) {
            throw Exception("Failed to decode hot-update JSON: ${e.message}", e)
        }
    }

    fun encodeHotUpdateString(input: String, key: String): String {
        val plainBytes = input.toByteArray(Charsets.UTF_8)
        val keyBytes = Pvz2Crypto.prepareKey(key)

        val compressed = Pvz2Crypto.popcapZlibCompress(plainBytes)

        // Rijndael encrypt（padding 由 cipher 内部处理）
        val cipher = com.example.z_editor.datapack.crypto.RijndaelCbc(keyBytes, 24)
        val encrypted = cipher.encrypt(compressed)

        val header = byteArrayOf(0x10.toByte(), 0x00.toByte())
        val withHeader = header + encrypted

        // Default 不折行也不加尾随换行，等价于原来的 NO_WRAP
        return Base64.Default.encode(withHeader)
    }
}
