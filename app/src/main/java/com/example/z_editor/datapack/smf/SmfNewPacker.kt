package com.example.z_editor.datapack.smf

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.IdentityHashMap

/**
 * 新版 CN 数据包（PvZ2 4.3.0+，容器仍是 RSB v4，但段压缩改成 zstd）的打包引擎。
 *
 * 与旧引擎（[SmfPacker.patchRsbLegacy]）的分工：旧引擎动的是「字节数组 + slice 级联」，
 * 只认 zlib/裸数据；本引擎按新版规范**重建被修改子组的头部（trie）与数据段**，
 * 容器级只回写 SUBGROUP_INFO / AUTOPOOL 与子组偏移。路由看 `comp_flags & 0x100`。
 *
 * 能力边界（2026-11-25 用户拍板）：
 *  * **只支持替换**。不增不删：FILE_LIST 与容器头部表布局完全不动，子组 trie 长度也不变；
 *  * 图像子组（PTX）不处理；整组 `.rsg` 覆盖也不支持——碰到就明确报错，不静默跳过；
 *  * 载荷按原样写入，**不做 .json → RTON 的隐式加密转换**（界面不暴露的隐式行为一律不加，
 *    需要加密时用 RTON 转换那一页先转好）。
 *
 * 流式策略：解压段 ≤32MB 放内存，否则落临时文件；被改子组的新数据段先写临时文件，
 * 压缩时再整体读入（zstd 需要一次性声明内容长度才能复现官方帧头）。未改子组逐字节拷贝，
 * 所以全程内存占用约「单段解压尺寸 + 压缩帧」，与整包 121MB 无关。
 *
 * `.tag.smf`：新版输出必须配套写 `<X>.rsb.tag.smf`，内容是容器 MD5 的大写十六进制
 * （32 B，无换行），引擎靠它失效已解包缓存。旧格式输出不写。
 */
internal object SmfNewPacker {

    private const val TAG = "SmfNewPacker"

    private const val BLOCK = 4096L
    private const val MAX_HEADER = 16L * 1024 * 1024
    private const val MAX_INFO = 64L * 1024 * 1024
    private const val MAX_DECOMP = 512_000_000L
    private const val IN_MEMORY_LIMIT = 32L * 1024 * 1024
    private const val MAX_GROUPS = 100_000L
    private const val MAX_ENTRY_STRIDE = 65_536L

    /** 新版 CN 包的段压缩标志：出现即 zstd。 */
    private const val COMP_FLAG_ZSTD = 0x100

    /** 官方编码器方言：level 20 + windowLog 23 + 写内容尺寸。 */
    private const val ZSTD_LEVEL = 20
    private const val ZSTD_WINDOW_LOG = 23

    private const val READ_BUFFER = 64 * 1024
    private const val WORK_DIR_NAME = "smf_pack_tmp"

    // ---- 数据模型 ----

    /** 子组文件表里的一条记录（名字保留原始字节，供 trie 逐字节重建）。 */
    internal class RawEntry(
        val nameBytes: ByteArray,
        /** UTF-8 解码、`\` 换成 `/`，用于补丁匹配与日志。 */
        val name: String,
        val isImage: Boolean,
        val offset: Long,
        val size: Long
    )

    private class SubgroupInfo(
        val index: Int,
        /** 该条在容器头里的起始偏移（SUBGROUP_INFO 行首）。 */
        val tablePos: Int,
        val name: String,
        val offset: Long,
        val size: Long,
        val flags: Int,
        val headerLen: Long,
        val dataOff: Long,
        val cds: Long,
        val dds: Long,
        val ddsCopy: Long,
        val imageOff: Long,
        val cimg: Long,
        val dimg: Long
    )

    private class SubgroupEntries(
        val info: SubgroupInfo,
        val infoOffset: Long,
        val infoSize: Long,
        val entries: List<RawEntry>
    )

    private class RebuiltSubgroup(
        val file: File,
        val size: Long,
        val headerLen: Long,
        val dataOff: Long,
        val cds: Long,
        val dds: Long,
        val imageOff: Long
    )

    internal class CoreResult(
        val patchesApplied: Int,
        val subgroupsModified: Int,
        val outputSize: Long,
        val ambiguous: List<SmfPacker.AmbiguousPatch>,
        val unmatched: List<String>,
        val flatFallbackCount: Int,
        /** 已写出容器的 MD5，大写十六进制（32 字符）。 */
        val md5Hex: String
    )

    // ---- 入口 ----

    /**
     * 只读文件头判定是否走新引擎：裸 RSB v4，且任一子组的 `comp_flags` 带 `0x100`。
     * 只读前 `header_size` 字节（本包 400 KB），不复制整包；探测失败一律交回旧引擎。
     */
    fun isNewFormat(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val head = ByteArray(0x70)
                if (readFullyFrom(ins, head, 0, head.size) < head.size) return@use false
                if (!head.copyOfRange(0, 4).contentEquals(SmfPacker.RSB_MAGIC)) return@use false
                val headerSize = head.u32(0x0C).toU32()
                val sgCount = head.u32(0x28).toU32()
                val sgOff = head.u32(0x2C).toU32()
                val stride = head.u32(0x30).toU32()
                if (headerSize < 0x70L || headerSize > MAX_HEADER) return@use false
                if (sgCount <= 0L || sgCount > MAX_GROUPS) return@use false
                if (stride < 204L || stride > MAX_ENTRY_STRIDE) return@use false
                if (sgOff + sgCount * stride > headerSize) return@use false
                val header = ByteArray(headerSize.toInt())
                head.copyInto(header)
                if (readFullyFrom(ins, header, 0x70, header.size - 0x70) < header.size - 0x70) {
                    return@use false
                }
                var q = sgOff.toInt()
                val step = stride.toInt()
                for (i in 0 until sgCount.toInt()) {
                    if ((header.u32(q + 140) and COMP_FLAG_ZSTD) != 0) return@use true
                    q += step
                }
                false
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "新版格式判定失败，按旧格式处理", e)
            false
        }
    }

    /**
     * 重建新版容器并写出。模板、补丁、输出目录都走 SAF；
     * `.tag.smf` 写在输出文件旁，失败时整个操作报失败（容器此时已写出，文案会说明）。
     */
    fun repack(
        context: Context,
        templateUri: Uri,
        patchFiles: SmfPacker.PatchFiles,
        outputUri: Uri,
        outputName: String
    ): Result<SmfPacker.PackResult> {
        var workDir: File? = null
        return try {
            val wd = newWorkDir(context)
            workDir = wd
            openSource(context, templateUri, wd).use { src ->
                val outDir = DocumentFile.fromTreeUri(context, outputUri)
                    ?: return Result.failure(Exception("无法访问输出目录"))
                outDir.findFile(outputName)?.delete()
                val outFile = outDir.createFile("application/octet-stream", outputName)
                    ?: return Result.failure(Exception("无法创建输出文件"))
                val stream = context.contentResolver.openOutputStream(outFile.uri)
                    ?: return Result.failure(Exception("无法创建输出文件"))

                val core = stream.use { repackSource(src, patchFiles, wd, it) }

                val tagName = tagNameFor(outputName)
                try {
                    writeTagFile(context, outDir, tagName, core.md5Hex)
                } catch (e: Exception) {
                    return Result.failure(
                        Exception("容器已写出（$outputName），但 $tagName 写入失败：${e.message}", e)
                    )
                }

                Log.d(
                    TAG,
                    "Written new-format: $outputName (${core.outputSize} bytes), " +
                            "${core.patchesApplied} patches in ${core.subgroupsModified} subgroups, " +
                            "md5=${core.md5Hex}"
                )
                Result.success(
                    SmfPacker.PackResult(
                        outputName = outputName,
                        patchesApplied = core.patchesApplied,
                        subgroupsModified = core.subgroupsModified,
                        outputSize = core.outputSize,
                        ambiguousPatches = core.ambiguous,
                        unmatchedPatches = core.unmatched,
                        flatFallbackCount = core.flatFallbackCount,
                        newFormat = true,
                        tagName = tagName
                    )
                )
            }
        } catch (e: Throwable) {
            // OOM 是 Error，会穿透 catch(Exception) 把应用闪退掉
            Log.e(TAG, "repack failed", e)
            Result.failure(if (e is Exception) e else Exception("新版打包失败: ${e.message}", e))
        } finally {
            workDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    /** `<X>.rsb.smf` → `<X>.rsb.tag.smf`；不以 .smf 结尾就后面补 `.tag.smf`。 */
    internal fun tagNameFor(outputName: String): String =
        if (outputName.endsWith(".smf", ignoreCase = true)) {
            outputName.dropLast(4) + ".tag.smf"
        } else {
            outputName + ".tag.smf"
        }

    // ---- 核心（纯 JVM，可直接单测） ----

    internal fun repackSource(
        src: ByteSource,
        patchFiles: SmfPacker.PatchFiles,
        workDir: File,
        sink: OutputStream
    ): CoreResult {
        if (src.size < 0x70) fail("RSB 文件头不完整")
        val magic = src.readFully(0, 4) ?: fail("无法读取文件头")
        if (!magic.contentEquals(SmfPacker.RSB_MAGIC)) fail("不是 RSB 容器")
        val version = src.u32At(4)
        if (version != 4L) fail("新版引擎仅支持 RSB v4（当前 v$version）")

        val headerSize = src.u32At(0x0C)
        val headerSize2 = src.u32At(0x6C)
        if (headerSize != headerSize2) fail("头部两份尺寸不一致（$headerSize vs $headerSize2）")
        if (headerSize < 0x70L || headerSize > MAX_HEADER || headerSize > src.size) {
            fail("头部尺寸异常：$headerSize")
        }
        if (headerSize % BLOCK != 0L) fail("头部尺寸未按 4K 对齐：$headerSize")
        val header = src.readFully(0, headerSize.toInt()) ?: fail("无法读取容器头")

        val sgCount = header.u32(0x28).toU32()
        val sgOff = header.u32(0x2C).toU32()
        val sgStride = header.u32(0x30).toU32()
        if (sgCount <= 0L || sgCount > MAX_GROUPS) fail("子组数量异常：$sgCount")
        if (sgStride < 204L || sgStride > MAX_ENTRY_STRIDE) fail("子组信息条目尺寸异常：$sgStride")
        if (sgOff + sgCount * sgStride > headerSize) fail("子组信息表越界")

        val infos = ArrayList<SubgroupInfo>(sgCount.toInt())
        for (i in 0 until sgCount.toInt()) {
            val p = (sgOff + i * sgStride).toInt()
            infos += SubgroupInfo(
                index = i,
                tablePos = p,
                name = header.cString(p, 128),
                offset = header.u32(p + 128).toU32(),
                size = header.u32(p + 132).toU32(),
                flags = header.u32(p + 140),
                headerLen = header.u32(p + 144).toU32(),
                dataOff = header.u32(p + 148).toU32(),
                cds = header.u32(p + 152).toU32(),
                dds = header.u32(p + 156).toU32(),
                ddsCopy = header.u32(p + 160).toU32(),
                imageOff = header.u32(p + 164).toU32(),
                cimg = header.u32(p + 168).toU32(),
                dimg = header.u32(p + 172).toU32()
            )
        }
        for (info in infos) {
            if (info.offset % BLOCK != 0L) fail("子组 ${info.name} 偏移未按 4K 对齐")
            if (info.size % BLOCK != 0L) fail("子组 ${info.name} 尺寸未按 4K 对齐")
            if (info.offset + info.size > src.size) fail("子组 ${info.name} 越界")
            if (info.headerLen != info.dataOff) {
                fail("子组 ${info.name} 的 data_offset 与 header_length 不一致")
            }
            if (info.imageOff != info.dataOff + info.cds) {
                fail("子组 ${info.name} 的 image_data_offset 不自洽")
            }
            if (info.size != info.imageOff + info.cimg) {
                fail("子组 ${info.name} 的 size 与各段之和不符")
            }
            if (info.ddsCopy != info.dds) fail("子组 ${info.name} 的 dds 两处副本不一致")
        }

        // ---- 读每个子组的文件表（用于补丁定位） ----
        val entriesBySg = ArrayList<SubgroupEntries>(infos.size)
        for (info in infos) {
            val rsgp = src.readFully(info.offset, 80) ?: fail("无法读取子组 ${info.name} 的 RSGP 头")
            if (!rsgp.copyOfRange(0, 4).contentEquals(SmfPacker.RSGP_MAGIC)) {
                fail("子组 ${info.name} 缺少 pgsr 头")
            }
            val infoSize = rsgp.u32(72).toU32()
            val infoOffset = rsgp.u32(76).toU32()
            if (infoOffset < 80L || infoOffset > info.headerLen || infoOffset > MAX_INFO) {
                fail("子组 ${info.name} 的文件表偏移异常：$infoOffset")
            }
            if (infoSize <= 0L || infoSize > MAX_INFO || infoOffset + infoSize > info.headerLen) {
                fail("子组 ${info.name} 的文件表尺寸异常：$infoSize")
            }
            val trieBytes = src.readFully(info.offset + infoOffset, infoSize.toInt())
                ?: fail("无法读取子组 ${info.name} 的文件表")
            entriesBySg += SubgroupEntries(info, infoOffset, infoSize, parseRawEntries(trieBytes))
        }

        // ---- 补丁匹配（与旧引擎完全同一套规则） ----
        val allEntries = ArrayList<Pair<String, String>>()
        for (se in entriesBySg) {
            for (e in se.entries) if (e.name.isNotEmpty()) allEntries += se.info.name to e.name
        }
        val resolution = SmfPacker.resolvePatches(patchFiles, allEntries, infos.map { it.name })
        for (a in resolution.ambiguous) {
            Log.w(TAG, "  AMBIGUOUS '${a.patch}' matches: ${a.matches.joinToString(", ")}")
        }
        for (u in resolution.unmatched) Log.w(TAG, "  UNMATCHED '$u'")
        if (resolution.subgroupOverrideBy.isNotEmpty()) {
            fail(
                "新版容器不支持 .rsg 整组覆盖：" +
                        resolution.subgroupOverrideBy.keys.joinToString(", ")
            )
        }

        val patchesBySg = HashMap<Int, MutableMap<String, ByteArray>>()
        var patchesApplied = 0
        for (se in entriesBySg) {
            for (e in se.entries) {
                val patch = resolution.patchByEntry[e.name] ?: continue
                patchesBySg.getOrPut(se.info.index) { mutableMapOf() }[e.name] = patch
                patchesApplied++
            }
        }

        val rebuilt = HashMap<Int, RebuiltSubgroup>()
        try {
            for (index in patchesBySg.keys.sorted()) {
                val se = entriesBySg[index]
                rebuilt[index] = rebuildSubgroup(src, se, patchesBySg[index]!!, workDir)
            }

            // ---- 子组按表顺序重排偏移（旧包实测就是表顺序连续排列） ----
            val newOffsets = LongArray(infos.size)
            var cursor = headerSize
            for (i in infos.indices) {
                newOffsets[i] = cursor
                cursor += rebuilt[i]?.size ?: infos[i].size
            }
            if (cursor % BLOCK != 0L) fail("输出长度未按 4K 对齐：$cursor")

            // ---- 回写 SUBGROUP_INFO ----
            for (i in infos.indices) {
                val p = infos[i].tablePos
                header.putU32(p + 128, newOffsets[i])
                val r = rebuilt[i] ?: continue
                header.putU32(p + 132, r.size)
                header.putU32(p + 144, r.headerLen)
                header.putU32(p + 148, r.dataOff)
                header.putU32(p + 152, r.cds)
                header.putU32(p + 156, r.dds)
                header.putU32(p + 160, r.dds)
                header.putU32(p + 164, r.imageOff)
            }

            // ---- 回写 AUTOPOOL：池 = header_length + dds ----
            updateAutoPool(header, headerSize, infos, rebuilt)

            // ---- 写出（头部 + 各子组），顺带算 MD5 ----
            val md5 = MessageDigest.getInstance("MD5")
            val out = CountingDigestStream(sink, md5)
            out.write(header)
            for (i in infos.indices) {
                val r = rebuilt[i]
                if (r != null) {
                    FileInputStream(r.file).use { copyStream(it, out) }
                } else {
                    copyRange(src, infos[i].offset, infos[i].size, out)
                }
            }
            out.flush()
            if (out.count != cursor) fail("写出字节数不符：${out.count} != $cursor")

            return CoreResult(
                patchesApplied = patchesApplied,
                subgroupsModified = rebuilt.size,
                outputSize = cursor,
                ambiguous = resolution.ambiguous,
                unmatched = resolution.unmatched,
                flatFallbackCount = resolution.flatFallbackCount,
                md5Hex = toHexUpper(md5.digest())
            )
        } finally {
            for (r in rebuilt.values) runCatching { r.file.delete() }
        }
    }

    // ---- 单子组重建 ----

    private fun rebuildSubgroup(
        src: ByteSource,
        se: SubgroupEntries,
        patches: Map<String, ByteArray>,
        workDir: File
    ): RebuiltSubgroup {
        val info = se.info
        if (se.entries.any { it.isImage } || info.dimg != 0L || info.cimg != 0L) {
            fail("子组 ${info.name} 含图像条目，新版引擎不支持修改图像子组")
        }
        if (info.flags and COMP_FLAG_ZSTD == 0) {
            fail("子组 ${info.name} 的数据段不是 zstd，新版引擎不支持")
        }
        if (info.cds <= 0L || info.dds <= 0L) fail("子组 ${info.name} 的数据段为空")
        if (info.dds > MAX_DECOMP) fail("子组 ${info.name} 的解压尺寸异常：${info.dds}")
        if (round4k(se.infoOffset + se.infoSize) != info.headerLen) {
            fail("子组 ${info.name} 的头部布局与文件表尺寸不符")
        }

        // 旧数据区的不变量：按 offset 顺序连续、每块 4K 对齐、总长 = dds
        val ordered = se.entries.sortedBy { it.offset }
        var expect = 0L
        for (e in ordered) {
            if (e.offset != expect) fail("子组 ${info.name} 的数据布局不连续：${e.name}")
            expect = round4k(e.offset + e.size)
        }
        if (expect != info.dds) fail("子组 ${info.name} 的数据区长度与 dds 不符")

        val section = openDataSection(src, info, workDir)
        val dataFile = File(workDir, "sg_${info.index}_data.bin")
        var subFile: File? = null
        try {
            // 1) 按旧 offset 顺序重排数据区：替换项保位，其余逐字节拷贝
            val locs = IdentityHashMap<RawEntry, LongArray>()
            val padBuf = ByteArray(BLOCK.toInt())
            var cursor = 0L
            FileOutputStream(dataFile).use { out ->
                for (e in ordered) {
                    val patch = patches[e.name]
                    val newSize = patch?.size?.toLong() ?: e.size
                    locs[e] = longArrayOf(cursor, newSize)
                    if (patch != null) {
                        out.write(patch)
                    } else {
                        if (e.offset + e.size > section.size) {
                            fail("子组 ${info.name} 的条目越界：${e.name}")
                        }
                        section.copyTo(out, e.offset, e.size)
                    }
                    val pad = (round4k(cursor + newSize) - cursor - newSize).toInt()
                    if (pad > 0) out.write(padBuf, 0, pad)
                    cursor = round4k(cursor + newSize)
                }
            }
            val dds = cursor
            if (dataFile.length() != dds) fail("子组 ${info.name} 重建数据区长度不符")

            // 2) 头部：原头部前 info_offset 字节原样 + 重建的 trie + 零填充
            val headLen = se.infoOffset.toInt()
            val headBytes = src.readFully(info.offset, headLen)
                ?: fail("无法读取子组 ${info.name} 的头部")
            if (headLen < 0x50 ||
                !headBytes.copyOfRange(0, 4).contentEquals(SmfPacker.RSGP_MAGIC)
            ) {
                fail("子组 ${info.name} 的 RSGP 头无效")
            }
            val trie = RsbTrie()
            for (e in se.entries) {
                val loc = locs[e] ?: fail("内部错误：条目未定位")
                val rec = ByteArray(12)
                rec.putU32(0, 0L)          // is_image = 0（图像已被拒绝）
                rec.putU32(4, loc[0])
                rec.putU32(8, loc[1])
                trie.insert(e.nameBytes, rec)
            }
            val trieBytes = trie.serialize()
            if (trieBytes.size != se.infoSize.toInt()) {
                fail("子组 ${info.name} 文件表尺寸变化（新版引擎仅支持替换）")
            }
            val newHeaderLen = round4k(se.infoOffset + trieBytes.size)
            if (newHeaderLen != info.headerLen) {
                fail("子组 ${info.name} 头部尺寸变化（新版引擎仅支持替换）")
            }
            val head = ByteArray(newHeaderLen.toInt())
            headBytes.copyInto(head)
            trieBytes.copyInto(head, se.infoOffset.toInt())

            // 3) 压缩数据段（官方方言 level 20 / windowLog 23 / 写内容尺寸）
            val frame = compressFrame(dataFile.readBytes())
            val cds = round4k(frame.size.toLong())
            val pad = (cds - frame.size).toInt()

            head.putU32(0x14, newHeaderLen)           // header_length
            head.putU32(0x18, newHeaderLen)           // data_offset
            head.putU32(0x1C, cds)                    // compressed_data_size
            head.putU32(0x20, dds)                    // decompressed_data_size
            head.putU32(0x28, newHeaderLen + cds)     // image_data_offset
            head.putU32(0x2C, 0L)                     // compressed_image_data_size
            head.putU32(0x30, 0L)                     // decompressed_image_data_size
            head.putU32(0x48, trieBytes.size.toLong())// info_size
            head.putU32(0x4C, se.infoOffset)          // info_offset

            val out = File(workDir, "sg_${info.index}.rsg")
            subFile = out
            FileOutputStream(out).use { os ->
                os.write(head)
                os.write(frame)
                if (pad > 0) os.write(ByteArray(pad))
            }
            val size = newHeaderLen + cds
            if (out.length() != size) fail("子组 ${info.name} 的重建产物长度不符")

            return RebuiltSubgroup(
                file = out,
                size = size,
                headerLen = newHeaderLen,
                dataOff = newHeaderLen,
                cds = cds,
                dds = dds,
                imageOff = newHeaderLen + cds
            )
        } catch (t: Throwable) {
            subFile?.let { runCatching { it.delete() } }
            throw t
        } finally {
            runCatching { section.close() }
            runCatching { dataFile.delete() }
        }
    }

    /** 解出数据区：≤32MB 放内存，否则落临时文件（[FileSection] 关闭时自动删）。 */
    private fun openDataSection(src: ByteSource, info: SubgroupInfo, workDir: File): Section {
        val start = info.offset + info.dataOff
        if (start < 0 || start + info.cds > src.size) fail("子组 ${info.name} 的数据段越界")
        if (info.dds <= IN_MEMORY_LIMIT) {
            val dest = ByteArray(info.dds.toInt())
            val sink = FixedLenStream(dest)
            zstdTo(src, start, info.cds, info.dds, sink)
            if (sink.written != dest.size) fail("子组 ${info.name} 的解压长度不符")
            return MemorySection(dest)
        }
        val file = File(workDir, "sg_${info.index}_data.dec")
        try {
            FileOutputStream(file).use { zstdTo(src, start, info.cds, info.dds, it) }
        } catch (t: Throwable) {
            runCatching { file.delete() }
            throw t
        }
        return FileSection.open(file) ?: run {
            file.delete()
            fail("无法打开子组 ${info.name} 的解压临时文件")
        }
    }

    /**
     * 解一个 zstd 帧。`cds` 含帧后 4K 对齐的零填充，不能读到 -1 ——
     * 以声明尺寸为终点、产满即停（同 [SmfUnpacker] 的处理）。
     */
    private fun zstdTo(
        src: ByteSource,
        offset: Long,
        compSize: Long,
        decompSize: Long,
        sink: OutputStream
    ) {
        src.window(offset, compSize).use { window ->
            ZstdInputStreamNoFinalizer(window).use { zin ->
                val buf = ByteArray(READ_BUFFER)
                var total = 0L
                while (total < decompSize) {
                    val want = minOf(buf.size.toLong(), decompSize - total).toInt()
                    val n = zin.read(buf, 0, want)
                    if (n <= 0) break
                    total += n
                    sink.write(buf, 0, n)
                }
                if (total != decompSize) fail("zstd 解压数据不完整")
            }
        }
    }

    /** 官方方言压缩，并校验输出确实是一个完整帧。 */
    internal fun compressFrame(data: ByteArray): ByteArray {
        val frame = ZstdCompressCtx().use { ctx ->
            ctx.setLevel(ZSTD_LEVEL)
            ctx.setWindowLog(ZSTD_WINDOW_LOG)
            ctx.setContentSize(true)
            ctx.compress(data)
        }
        val declared = Zstd.findFrameCompressedSize(frame)
        if (declared != frame.size.toLong()) {
            fail("zstd 帧校验失败：声明 $declared，实际 ${frame.size}")
        }
        return frame
    }

    // ---- 写回辅助 ----

    private fun updateAutoPool(
        header: ByteArray,
        headerSize: Long,
        infos: List<SubgroupInfo>,
        rebuilt: Map<Int, RebuiltSubgroup>
    ) {
        if (rebuilt.isEmpty()) return
        val count = header.u32(0x48).toU32()
        val off = header.u32(0x4C).toU32()
        val stride = header.u32(0x50).toU32()
        if (count <= 0L || stride < 136L || off + count * stride > headerSize) {
            Log.w(TAG, "AUTOPOOL 表不可读，跳过池大小更新")
            return
        }
        val indexByName = HashMap<String, Int>()
        for (i in 0 until count.toInt()) {
            val p = (off + i * stride).toInt()
            val name = header.cString(p, 128)
            if (name.isNotEmpty()) indexByName[name] = i
        }
        for ((i, r) in rebuilt) {
            val name = infos[i].name
            val idx = indexByName["${name}_AutoPool"] ?: indexByName[name] ?: continue
            header.putU32((off + idx * stride).toInt() + 128, r.headerLen + r.dds)
        }
    }

    private class CountingDigestStream(
        private val delegate: OutputStream,
        private val digest: MessageDigest
    ) : OutputStream() {

        var count = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            digest.update(b.toByte())
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            digest.update(b, off, len)
            count += len
        }

        override fun flush() = delegate.flush()
    }

    /** 定长输出缓冲：写满即报错（声明尺寸就这么大，多出来的说明文件不自洽）。 */
    private class FixedLenStream(private val dest: ByteArray) : OutputStream() {

        var written = 0
            private set

        override fun write(b: Int) {
            if (written + 1 > dest.size) fail("解压数据超过声明尺寸")
            dest[written++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (written + len > dest.size) fail("解压数据超过声明尺寸")
            System.arraycopy(b, off, dest, written, len)
            written += len
        }
    }

    private fun copyRange(src: ByteSource, offset: Long, length: Long, out: OutputStream) {
        val buf = ByteArray(READ_BUFFER)
        var done = 0L
        while (done < length) {
            val want = minOf(buf.size.toLong(), length - done).toInt()
            val n = src.readInto(offset + done, buf, 0, want)
            if (n <= 0) fail("读取源数据失败（偏移 ${offset + done}）")
            out.write(buf, 0, n)
            done += n
        }
    }

    private fun copyStream(input: InputStream, out: OutputStream) {
        val buf = ByteArray(READ_BUFFER)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
    }

    // ---- 文件表解析（与 cn_rsb.parse_entries 等价，但保留原始名字字节） ----

    internal fun parseRawEntries(trie: ByteArray): List<RawEntry> {
        val limit = trie.size
        // 前缀 -> 覆盖终点（表内偏移）；LinkedHashMap 保留插入顺序
        val names = LinkedHashMap<String, Int>()
        val out = ArrayList<RawEntry>()
        var temp = 0
        while (temp + 4 <= limit) {
            var prefix = ""
            val it = names.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value < temp) it.remove() else prefix = e.key
            }

            var byte = -1          // -1 = 还没有读到任何字节
            while (byte != 0) {
                if (byte >= 0) prefix += byte.toChar()
                if (temp + 4 > limit) return out
                byte = trie[temp].toInt() and 0xFF
                temp++
                val len = 4 * readU24(trie, temp)
                temp += 3
                if (len != 0) names[prefix] = len
            }

            if (temp + 12 > limit) break
            val isImage = readU32(trie, temp) == 1
            temp += 4
            val offset = readU32(trie, temp).toU32()
            temp += 4
            val size = readU32(trie, temp).toU32()
            temp += 4
            if (isImage) {
                if (temp + 20 > limit) break
                temp += 20
            }
            if (prefix.isEmpty()) fail("文件表含空路径")
            val nameBytes = prefix.toByteArray(Charsets.ISO_8859_1)
            out += RawEntry(
                nameBytes = nameBytes,
                name = String(nameBytes, Charsets.UTF_8).replace('\\', '/'),
                isImage = isImage,
                offset = offset,
                size = size
            )
        }
        return out
    }

    // ---- 小工具 ----

    private fun round4k(v: Long): Long = (v + BLOCK - 1) and -BLOCK

    private fun readU32(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or
                ((buf[off + 3].toInt() and 0xFF) shl 24)

    private fun readU24(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16)

    private fun ByteArray.u32(off: Int): Int = readU32(this, off)

    private fun ByteArray.cString(off: Int, maxLen: Int): String {
        var end = off
        val limit = minOf(off + maxLen, size)
        while (end < limit && this[end] != 0.toByte()) end++
        return String(this, off, end - off, Charsets.UTF_8)
    }

    private fun ByteArray.putU32(off: Int, v: Long) {
        require(v in 0L..0xFFFFFFFFL) { "u32 越界: $v" }
        this[off] = (v and 0xFF).toByte()
        this[off + 1] = ((v ushr 8) and 0xFF).toByte()
        this[off + 2] = ((v ushr 16) and 0xFF).toByte()
        this[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun toHexUpper(bytes: ByteArray): String {
        val digits = "0123456789ABCDEF"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return sb.toString()
    }

    private fun readFullyFrom(ins: InputStream, buf: ByteArray, off: Int, len: Int): Int {
        var done = 0
        while (done < len) {
            val n = ins.read(buf, off + done, len - done)
            if (n < 0) break
            done += n
        }
        return done
    }

    private fun fail(message: String): Nothing = throw IllegalStateException(message)

    // ---- SAF / 临时目录 ----

    private fun newWorkDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.cacheDir
        val dir = File(base, WORK_DIR_NAME)
        runCatching { dir.deleteRecursively() }
        if (!dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("无法创建临时目录")
        return dir
    }

    /** 首选 SAF 的可定位 fd（不复制整包）；拿不到定位读能力才流式复制到临时文件。 */
    private fun openSource(context: Context, uri: Uri, workDir: File): ByteSource {
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            Log.w(TAG, "openFileDescriptor 失败，回退到流式复制", e)
            null
        }
        if (pfd != null) {
            val fis = try {
                FileInputStream(pfd.fileDescriptor)
            } catch (e: Exception) {
                runCatching { pfd.close() }
                return copyToTemp(context, uri, workDir)
            }
            val size = runCatching { fis.channel.size() }.getOrDefault(0L)
            if (size > 0) {
                val src = ChannelByteSource(fis.channel, size) {
                    runCatching { fis.close() }
                    runCatching { pfd.close() }
                }
                if (src.readFully(0, 4) != null) return src
                runCatching { src.close() }
            } else {
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
        }
        return copyToTemp(context, uri, workDir)
    }

    private fun copyToTemp(context: Context, uri: Uri, workDir: File): ByteSource {
        val tmp = File(workDir, "input.bin")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取模板文件")
        input.use { ins ->
            FileOutputStream(tmp).use { out -> ins.copyTo(out, READ_BUFFER) }
        }
        Log.i(TAG, "模板已流式复制到临时文件: ${tmp.length()} bytes")
        return openFileSource(tmp) ?: throw IllegalStateException("无法打开临时文件")
    }

    private fun writeTagFile(context: Context, dir: DocumentFile, name: String, md5Hex: String) {
        dir.findFile(name)?.delete()
        val doc = dir.createFile("application/octet-stream", name)
            ?: throw IllegalStateException("无法创建 $name")
        context.contentResolver.openOutputStream(doc.uri)?.use {
            it.write(md5Hex.toByteArray(Charsets.US_ASCII))
        } ?: throw IllegalStateException("无法写入 $name")
    }
}
