package com.example.z_editor.datapack.smf

/**
 * RSB 容器里跟**纹理**有关的那两张表（纯 Kotlin，无 Android 依赖）。
 *
 * 整体解包在 [SmfUnpacker]；这里只管「**某个 image 条目对应哪一行 PTX_INFO**」——
 * 这是 PTX→PNG 能不能解对的关键，也是早先那版栽跟头的地方（误把 image 条目尾部的
 * 20 字节 RsgpPart1ExtraInfo 当成了 PtxInfo）。
 *
 * 读取走 [ByteSource]（内存 ByteArray 或几百 MB 的容器文件；ByteArray 重载只是薄封装，
 * 语义一致）。全部小端；**磁盘上的 magic 是反转 ASCII**：RSB = `1bsr`、RSGP = `pgsr`。
 */
object RsbTextureIndex {

    data class RsbHeader(
        val version: Int,
        val ptxCount: Int,
        val ptxInfoOffset: Int,
        val ptxInfoStride: Int,
    )

    /** 解析 RSB 头。文件太小/装不下头时返回 null。 */
    fun parseHeader(data: ByteArray): RsbHeader? = parseHeader(data.asByteSource())

    /** 解析 RSB 头。文件太小/装不下头时返回 null。 */
    internal fun parseHeader(src: ByteSource): RsbHeader? {
        if (src.size < 96) return null
        return RsbHeader(
            version = src.u32LE(4),
            ptxCount = src.u32LE(84),
            ptxInfoOffset = src.u32LE(88),
            ptxInfoStride = src.u32LE(92),
        )
    }

    /**
     * 解析 PTX_INFO 表。条目按 [RsbHeader.ptxInfoStride] 步进（步长有 0x10 / 0x14 / 0x18 三种），
     * [PtxDecoder.parsePtxInfo] 只取每行前 20 字节。
     */
    fun parsePtxInfos(data: ByteArray, header: RsbHeader): List<PtxDecoder.PtxInfo> =
        parsePtxInfos(data.asByteSource(), header)

    /** 同上，直接读字节源。 */
    internal fun parsePtxInfos(src: ByteSource, header: RsbHeader): List<PtxDecoder.PtxInfo> {
        val stride = header.ptxInfoStride
        if (stride < 16 || header.ptxCount <= 0) return emptyList()
        val out = ArrayList<PtxDecoder.PtxInfo>(minOf(header.ptxCount, 65536))
        for (i in 0 until header.ptxCount) {
            val base = header.ptxInfoOffset.toLong() + i.toLong() * stride
            if (base < 0 || base + stride > src.size) break
            val row = src.readFully(base, stride) ?: break
            out.add(PtxDecoder.parsePtxInfo(row))
        }
        return out
    }

    /**
     * image 条目的全局 PTX_INFO 下标：`rsgpInfo[子组].ptxBeforeNumber + entry.part1Index`。
     * 返回 -1 = 没有可用的纹理索引（非图像条目、或容器没写 part1Index）。
     *
     * 用 `internal` 而非 `public`：暴露 internal 的 [SmfPacker.RsgpFileEntry] 在 Kotlin 里是编译错误。
     */
    internal fun globalPtxIndex(ptxBeforeNumber: Int, entry: SmfPacker.RsgpFileEntry): Int {
        if (!entry.isImage || entry.part1Index < 0) return -1
        return ptxBeforeNumber + entry.part1Index
    }
}
