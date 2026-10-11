package com.example.z_editor.datapack.pam.gif

/**
 * 透明判定阈值：α ≥ 此值视为不透明。GIF 的透明是二值的（某索引要么全透要么不透），
 * 部件抗锯齿的软边会被硬切——这是格式本身的限制，帮助文案里要说明。
 */
internal const val ALPHA_OPAQUE_THRESHOLD = 128

/**
 * 一张 GIF 的全局调色板（纯 JVM）。
 *
 * `colors[i]` 是 0x00RRGGBB；`transparentIndex >= 0` 时该索引代表透明（RGB 值不参与显示，
 * 占位 0x000000），颜色匹配永不落到它头上。
 *
 * 构建刻意只用 **5-bit/通道直方图 + 整数运算**（见 [GifPaletteBuilder]）：金样例测试要求
 * 同输入必得同输出，任何 HashMap 迭代序都会让它抖。
 */
class GifPalette internal constructor(val colors: IntArray, val transparentIndex: Int) {

    /** GCT 尺寸字段：表实际条目数 = `2^(sizeBits+1)`，不足的条目写 0x000000 补齐（规范要求 2^n）。 */
    val sizeBits: Int = run {
        var bits = 0
        var padded = 2
        while (padded < colors.size) {
            padded = padded shl 1
            bits++
        }
        bits
    }

    /** LZW 最小码长。GIF 规定 ≥ 2：哪怕调色板只有 2 色也得用 2 个根码起步。 */
    val minCodeSize: Int get() = maxOf(2, sizeBits + 1)

    /**
     * 最近色的线性扫描（RGB 欧氏距离平方，平手取更小索引）——只做 miss 兜底，
     * 编码器的「精确命中表 + 15-bit 体素 LUT」挡掉了绝大多数调用。透明槽不参与匹配。
     */
    fun nearestIndex(rgb: Int): Int {
        val from = if (transparentIndex == 0) 1 else 0
        if (from >= colors.size) return 0
        val r = rgb shr 16 and 0xFF
        val g = rgb shr 8 and 0xFF
        val b = rgb and 0xFF
        var best = from
        var bestDist = Int.MAX_VALUE
        for (i in from until colors.size) {
            val c = colors[i]
            val dr = r - (c shr 16 and 0xFF)
            val dg = g - (c shr 8 and 0xFF)
            val db = b - (c and 0xFF)
            val d = dr * dr + dg * dg + db * db
            if (d < bestDist) {
                bestDist = d
                best = i
                if (d == 0) return i
            }
        }
        return best
    }
}

/** median-cut 调色板构建器（纯 JVM）。 */
object GifPaletteBuilder {

    /**
     * 5-bit/通道颜色直方图（32768 桶）。选 IntArray 而不是 HashMap：
     * ① 遍历序 = 键升序，构建确定性（金样例的前提）；② 内存上界 128KB，不随画面颜色数涨。
     * 代价是每通道 ±4 的量化误差——对本来就要压到 ≤256 色的 GIF 无感。
     */
    class Histogram {
        internal val bins = IntArray(1 shl 15)

        /** 步长采样一帧像素。调用方复用同一个 IntArray 逐帧喂进来，不落任何整帧数据。 */
        fun add(pixels: IntArray, size: Int, stride: Int) {
            var i = 0
            while (i < size) {
                val p = pixels[i]
                if (p ushr 24 >= ALPHA_OPAQUE_THRESHOLD) bins[keyOf(p)]++
                i += stride
            }
        }
    }

    /** ARGB → 5:5:5 体素键（r/g/b 各取高 5 位）。 */
    internal fun keyOf(argb: Int): Int =
        ((argb shr 19 and 0x1F) shl 10) or ((argb shr 11 and 0x1F) shl 5) or (argb shr 3 and 0x1F)

    /** 5-bit 值还原 8-bit：`(v<<3)|(v>>2)`，让 31 → 255 而不是 248。 */
    private fun expand5(v: Int): Int = (v shl 3) or (v shr 2)

    fun build(h: Histogram, wantTransparent: Boolean, maxColors: Int = 256): GifPalette {
        require(maxColors in 2..256) { "调色板颜色数必须在 2..256" }
        val usable = maxColors - if (wantTransparent) 1 else 0

        // 收集非空桶（数组序 = 键升序，天然确定）
        var n = 0
        for (b in h.bins) if (b > 0) n++
        val keys = IntArray(n)
        val counts = IntArray(n)
        var j = 0
        for (k in h.bins.indices) {
            val c = h.bins[k]
            if (c > 0) {
                keys[j] = k
                counts[j] = c
                j++
            }
        }

        val reals: IntArray = when {
            // 全透明/零采样：单色 + 透明槽也是一张合法 GIF
            n == 0 -> intArrayOf(0x000000)
            // 颜色装得下就一色不丢（走这条路径时量化才是无损的，回环测试依赖它）
            n <= usable -> exactColors(keys, counts, n)
            else -> medianCut(keys, counts, n, usable)
        }
        return if (wantTransparent) {
            GifPalette(intArrayOf(0x000000) + reals, 0)
        } else {
            GifPalette(reals, -1)
        }
    }

    /** 按（计数降序，键升序）输出：最重要的色先占坑，顺序对任意输入唯一。 */
    private fun exactColors(keys: IntArray, counts: IntArray, n: Int): IntArray {
        val order = (0 until n).sortedWith(compareByDescending<Int> { counts[it] }.thenBy { keys[it] })
        return IntArray(n) { i -> keyToRgb(keys[order[i]]) }
    }

    private fun keyToRgb(key: Int): Int =
        (expand5(key shr 10) shl 16) or (expand5(key shr 5 and 0x1F) shl 8) or expand5(key and 0x1F)

    /**
     * median cut：按像素计数加权（背景像素多、预算就多，卡通部件只需少数槽），
     * 分裂权重最大的盒（平手取先创建的——确定性另一处落点），沿最长的通道轴按加权中位切。
     * 通道值只有 0..31，盒内排序用计数排序（稳定，避免 Comparator 引入任何不确定性）。
     */
    private fun medianCut(keys: IntArray, counts: IntArray, n: Int, target: Int): IntArray {
        val boxes = ArrayList<Pair<Int, Int>>(target) // (start, len)，作用在 keys/counts 上
        boxes.add(0 to n)
        val tempKeys = IntArray(n)
        val tempCounts = IntArray(n)
        val bucket = IntArray(32)

        while (boxes.size < target) {
            // 挑可分裂（len>1）且权重最大的盒
            var best = -1
            var bestWeight = 0L
            for (i in boxes.indices) {
                val (s, len) = boxes[i]
                if (len < 2) continue
                var wt = 0L
                for (k in s until s + len) wt += counts[k].toLong()
                if (wt > bestWeight) {
                    bestWeight = wt
                    best = i
                }
            }
            if (best < 0) break // 全是单色盒，没法再分
            val (start, len) = boxes[best]

            // 最长通道轴（平手取 r>g>b 中靠前的）
            var minR = 31; var maxR = 0; var minG = 31; var maxG = 0; var minB = 31; var maxB = 0
            for (k in start until start + len) {
                val key = keys[k]
                val r = key shr 10; val g = key shr 5 and 0x1F; val b = key and 0x1F
                if (r < minR) minR = r; if (r > maxR) maxR = r
                if (g < minG) minG = g; if (g > maxG) maxG = g
                if (b < minB) minB = b; if (b > maxB) maxB = b
            }
            val dr = maxR - minR; val dg = maxG - minG; val db = maxB - minB
            val axis = if (dr >= dg && dr >= db) 0 else if (dg >= db) 1 else 2
            fun ch(key: Int): Int = when (axis) {
                0 -> key shr 10
                1 -> key shr 5 and 0x1F
                else -> key and 0x1F
            }

            // 计数排序（按 axis 通道值，稳定）
            java.util.Arrays.fill(bucket, 0)
            for (k in start until start + len) bucket[ch(keys[k])]++
            var acc = 0
            for (v in 0 until 32) {
                val c = bucket[v]
                bucket[v] = acc
                acc += c
            }
            for (k in start until start + len) {
                val dst = bucket[ch(keys[k])]++
                tempKeys[dst] = keys[k]
                tempCounts[dst] = counts[k]
            }
            System.arraycopy(tempKeys, 0, keys, start, len)
            System.arraycopy(tempCounts, 0, counts, start, len)

            // 加权中位：累计计数首次过半处切开；保证两侧都非空
            var cum = 0L
            var split = len - 2
            for (i in 0 until len) {
                cum += counts[start + i]
                if (2 * cum >= bestWeight) {
                    split = i.coerceAtMost(len - 2)
                    break
                }
            }
            boxes[best] = start to (split + 1)
            boxes.add((start + split + 1) to (len - split - 1))
        }

        // 代表色 = 盒内加权平均（5-bit 空间四舍五入），再还原 8-bit
        val out = IntArray(boxes.size)
        for (bi in boxes.indices) {
            val (s, len) = boxes[bi]
            var sr = 0L; var sg = 0L; var sb = 0L; var wt = 0L
            for (k in s until s + len) {
                val key = keys[k]
                val c = counts[k].toLong()
                sr += (key shr 10) * c
                sg += (key shr 5 and 0x1F) * c
                sb += (key and 0x1F) * c
                wt += c
            }
            out[bi] = (expand5(((sr + wt / 2) / wt).toInt()) shl 16) or
                    (expand5(((sg + wt / 2) / wt).toInt()) shl 8) or
                    expand5(((sb + wt / 2) / wt).toInt())
        }
        return out
    }
}
