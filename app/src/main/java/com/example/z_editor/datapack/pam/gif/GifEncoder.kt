package com.example.z_editor.datapack.pam.gif

import java.io.OutputStream

/**
 * 流式 GIF89a 写出器（纯 JVM、无 Android 依赖——单测跑在桌面 JVM，Android 类全是 stub）。
 *
 * 用法是刻意设计的**两遍法**：第一遍调用方用 [GifPaletteBuilder.Histogram] 采样建好全局
 * 调色板；第二遍逐帧喂 [writeFrame]（`argb` 可以是调用方复用的同一个数组，本类不保留引用），
 * 帧数据即时 LZW 进流——**内存与帧数无关**，这是 1936 帧动画不 OOM 的前提。
 *
 * 字节布局（多字节一律小端）：
 * `GIF89a` / LSD（packed=`0x80|0x70|sizeBits`，bgColorIndex=透明索引?:0）/ GCT（补齐 2^n 条）/
 * [loopForever] NETSCAPE2.0（loop=0 即无限；不勾则整块省略，主流解码器视作播一遍）/
 * 每帧 GCE（disposal 见下，packed=`disposal<<2|透明位`）+ 全画布图像描述符（0x2C，packed=0，无隔行）
 * + minCodeSize + LZW 子块流 / 结尾 `0x3B`。
 *
 * ## disposal：透明时必须 2，不能是 1
 *
 * 曾经固定写 1（doNotDispose），理由是"写的是全画布帧、后帧完全覆盖前帧，保留与恢复显示等价"——
 * **这个推理只在每像素都不透明时才成立**。GIF 的透明像素语义是「不画」（不改变画布），
 * 而不是「画成透明」，所以它盖不住前一帧：前一帧的内容会从这一帧的透明洞里透出来。
 * 实机表现就是「动画叠层、之前帧的画面一直保留」（白/黑背景每像素都画到了，故看不到）。
 *
 * 所以透明背景用 2（restore to background）：LSD 的背景色索引正是透明索引，
 * 解码器据此把整块清成透明。白/黑背景继续用最保守的 1。
 *
 * 颜色→索引的查找分三级（[colorIndex]）：**精确命中表**（输入色恰好等于某个调色板色；
 * ≤256 项有界）→ **15-bit 体素 LUT**（近似色，抖动合成的新色走这里）→ 线性最近色兜底。
 * 只用体素 LUT 会把「同一 voxel 里恰好等于调色板色的输入」也近似掉——密集调色板
 * （如 256 级灰阶）下就是悄悄丢精度，精确命中表就是为堵这个洞。
 */
class GifEncoder private constructor(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int,
    private val palette: GifPalette,
) {
    private val lzw = GifLzw(palette.minCodeSize)
    private val indices = ByteArray(width * height)

    private val exact = HashMap<Int, Int>(512)
    private val voxel = ShortArray(1 shl 15) { -1 }

    // FS 抖动的两行误差缓冲（每帧开头清零，帧与帧独立）
    private var errThis = FloatArray(0)
    private var errNext = FloatArray(0)

    companion object {
        /** GCE 处置方式（packed 的 bit 4-2）。 */
        private const val DISPOSAL_KEEP = 1 // 保留前一帧
        private const val DISPOSAL_RESTORE_BG = 2 // 恢复背景色（本编码器里背景色索引 = 透明索引）

        /** 写出头部与全局部分，返回逐帧接口。调用方自行包 BufferedOutputStream。 */
        fun start(
            out: OutputStream,
            width: Int,
            height: Int,
            palette: GifPalette,
            loopForever: Boolean,
        ): GifEncoder {
            require(width in 1..0xFFFF && height in 1..0xFFFF) { "画布尺寸超出 GIF 的 u16 范围" }
            require(palette.colors.size in 1..256)
            return GifEncoder(out, width, height, palette).apply { writeHeader(loopForever) }
        }
    }

    private fun writeHeader(loopForever: Boolean) {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII)) // 透明/处置方式是 89a 特性，不能写 87a
        writeU16(width)
        writeU16(height)
        out.write(0x80 or 0x70 or palette.sizeBits) // GCT 存在 | 颜色分辨率 7 | GCT 尺寸字段
        out.write(if (palette.transparentIndex >= 0) palette.transparentIndex else 0)
        out.write(0) // 像素宽高比 0 = 方形
        val tableSize = 1 shl (palette.sizeBits + 1)
        for (i in 0 until tableSize) {
            val c = palette.colors.getOrElse(i) { 0x000000 } // 规范要求补齐 2^n 条
            out.write(c shr 16 and 0xFF)
            out.write(c shr 8 and 0xFF)
            out.write(c and 0xFF)
        }
        if (loopForever) {
            out.write(0x21); out.write(0xFF); out.write(0x0B)
            out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
            out.write(0x03); out.write(0x01)
            out.write(0x00); out.write(0x00) // loop = 0 = 无限
            out.write(0x00)
        }
    }

    /** 写一帧。`argb.size` 必须等于 `width*height`；`delayCs` 单位是 1/100 秒。 */
    fun writeFrame(argb: IntArray, delayCs: Int, dither: Boolean) {
        require(argb.size == indices.size) { "像素数与画布不符：${argb.size} != ${indices.size}" }
        // GCE
        val transparent = palette.transparentIndex >= 0
        // 透明背景必须 restore-to-background，理由见类注释（用 1 会留下前一帧的残影）
        val disposal = if (transparent) DISPOSAL_RESTORE_BG else DISPOSAL_KEEP
        out.write(0x21); out.write(0xF9); out.write(0x04)
        out.write((disposal shl 2) or (if (transparent) 0x01 else 0)) // disposal | 透明标志
        writeU16(delayCs and 0xFFFF)
        out.write(if (transparent) palette.transparentIndex else 0)
        out.write(0x00)
        // 图像描述符：全画布、无局部色表、无隔行
        out.write(0x2C)
        writeU16(0); writeU16(0); writeU16(width); writeU16(height)
        out.write(0x00)
        out.write(palette.minCodeSize)
        if (dither) mapDither(argb) else map(argb)
        lzw.compress(indices, indices.size, out)
    }

    /** 结尾与冲流。写完后不可再 writeFrame。 */
    fun finish() {
        out.write(0x3B)
        out.flush()
    }

    private fun writeU16(v: Int) {
        out.write(v and 0xFF)
        out.write(v shr 8 and 0xFF)
    }

    // ---- 像素 → 索引 ----

    private fun map(argb: IntArray) {
        val transparent = palette.transparentIndex
        var i = 0
        while (i < argb.size) {
            val p = argb[i]
            indices[i] =
                if (transparent >= 0 && p ushr 24 < ALPHA_OPAQUE_THRESHOLD) transparent.toByte()
                else colorIndex(p).toByte()
            i++
        }
    }

    private fun colorIndex(color: Int): Int {
        exact[color]?.let { return it }
        val key = GifPaletteBuilder.keyOf(color)
        val v = voxel[key]
        if (v >= 0) return v.toInt()
        val idx = palette.nearestIndex(color)
        // 比 RGB 不比 ARGB：调色板色是 keyToRgb 产的 0x00RRGGBB（无 alpha 位），
        // 输入像素却是 0xFF……——直接比整型永远不会相等，精确层会退化成死代码，
        // 密集调色板（如 256 级灰）下同 voxel 的相邻色就会被悄悄合成一个。
        if (palette.colors[idx] == (color and 0xFFFFFF)) {
            // 精确命中只可能指向调色板原色，表天然 ≤256 项
            exact[color] = idx
        } else {
            voxel[key] = idx.toShort()
        }
        return idx
    }

    /**
     * Floyd–Steinberg（7/16 右、3/16 左下、5/16 正下、1/16 右下），只左→右不蛇行——简单且确定。
     * 透明像素**误差不进也不出**（不读入、不扩散）：软边硬切的锯齿不该再被抖动抹花，
     * 扩散到透明像素上的误差自然作废。
     *
     * ⚠️ 四个权重必须**除以 16**。曾经只乘了分子（`er * 7f` 而非 `er * 7f / 16f`）：
     * 扩散误差放大 16 倍，每一步都撞上 `coerceIn(0f, 255f)` 的饱和，再以 16 倍反馈回来，
     * 整行塌成一个色 —— 实机表现就是「开抖动后成了几个很乱的色块、原有纹理丢失」。
     * 均匀中灰上实测：正确版本白占比 0.501 / 最长同色游程 2，漏除版本 0.260 / 游程 64。
     */
    private fun mapDither(argb: IntArray) {
        val transparent = palette.transparentIndex
        if (errThis.size != 3 * width) {
            errThis = FloatArray(3 * width)
            errNext = FloatArray(3 * width)
        } else {
            errThis.fill(0f)
            errNext.fill(0f)
        }
        val colors = palette.colors
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val p = argb[i]
                if (transparent >= 0 && p ushr 24 < ALPHA_OPAQUE_THRESHOLD) {
                    indices[i] = transparent.toByte()
                    continue
                }
                val xi = x * 3
                val r = ((p shr 16 and 0xFF) + errThis[xi]).coerceIn(0f, 255f)
                val g = ((p shr 8 and 0xFF) + errThis[xi + 1]).coerceIn(0f, 255f)
                val b = ((p and 0xFF) + errThis[xi + 2]).coerceIn(0f, 255f)
                val idx = colorIndex(((r.toInt() shl 16) or (g.toInt() shl 8) or b.toInt()))
                indices[i] = idx.toByte()
                val c = colors[idx]
                val er = r - (c shr 16 and 0xFF)
                val eg = g - (c shr 8 and 0xFF)
                val eb = b - (c and 0xFF)
                if (x + 1 < width) {
                    errThis[xi + 3] += er * 7f / 16f
                    errThis[xi + 4] += eg * 7f / 16f
                    errThis[xi + 5] += eb * 7f / 16f
                }
                if (x > 0) {
                    errNext[xi - 3] += er * 3f / 16f
                    errNext[xi - 2] += eg * 3f / 16f
                    errNext[xi - 1] += eb * 3f / 16f
                }
                errNext[xi] += er * 5f / 16f
                errNext[xi + 1] += eg * 5f / 16f
                errNext[xi + 2] += eb * 5f / 16f
                if (x + 1 < width) {
                    errNext[xi + 3] += er / 16f
                    errNext[xi + 4] += eg / 16f
                    errNext[xi + 5] += eb / 16f
                }
            }
            val t = errThis
            errThis = errNext
            errNext = t
            errNext.fill(0f)
        }
    }
}
