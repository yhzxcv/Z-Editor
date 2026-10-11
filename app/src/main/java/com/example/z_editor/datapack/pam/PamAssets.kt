package com.example.z_editor.datapack.pam

import com.example.z_editor.datapack.smf.AtlasSplitter
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 把 PAM 用到的图片，经 RTON 清单 + 图集，解析成 ARGB 像素。
 *
 * 纯 JVM：图集解码通过 [resolve] 的 `loadAtlas` 注入（`.PTX` / `.png` 皆可），可单测。
 *
 * `PamImage.name` 形态为 `短名|资源全大写ID`，竖线后半段就是 RTON 图片条目的 `id`，按 id 精确查即可。
 *
 * PAM 自身不带源矩形（`src_rect` 位在真样本 13 万+ 个 change 里 0 命中），`ax/ay/aw/ah` 只能来自 RTON。
 */
object PamAssets {

    /** 失败明细条数上限，避免结果区刷屏。 */
    private const val MAX_REPORTED_FAILURES = 20

    /** 预览常驻位图像素预算：所有部件目标尺寸像素数之和不超过它；8M 像素 × 4B ≈ 32 MB。 */
    private const val PREVIEW_BUDGET_PIXELS = 8.0 * 1024 * 1024

    /** 取景框长边的**目标像素上限**：预览控件本身约一千像素宽，再细的分辨率也画不出来。 */
    private const val PREVIEW_MAX_EDGE = 1536.0

    /**
     * 一张裁好、并已缩放到目标尺寸的图（目标尺寸 = `PamInfo.image[i].size`，限分辨率时再乘 `imageScale`）。
     *
     * 调用方可直接拿 [width]/[height] 去建位图，**但坐标必须按 `声明尺寸 ÷ 实际尺寸` 补缩放** ——
     * 帧变换矩阵是按声明尺寸的像素空间定义的。
     */
    class Crop(val width: Int, val height: Int, val pixels: IntArray)

    data class Result(
        /** `image` 下标 -> 已裁好并缩放的图；流式模式（[resolve] 传了 `onCrop`）下恒为空。 */
        val crops: Map<Int, Crop>,
        /** 1×1 全透明占位图，按设计跳过。 */
        val skippedPlaceholders: Int,
        val failures: List<String>,
        /**
         * 观测到的档位系数（裁切矩形 ÷ PAM 声明尺寸）中位数；1.28 / 0.64 / 0.32 对应 1536 / 768 / 384 档。
         * 与 `imageScale` 无关：限分辨率不改这个比，档位判断不会被带偏。
         */
        val scaleFactor: Double?,
        /** 成功解析出的部件数。流式模式下 [crops] 是空的，只能看这个。 */
        val resolvedCount: Int = crops.size,
    )

    /**
     * @param loadAtlas 返回整张图集像素（行主序、长度 `width * height`）；返回 null 表示读不出来，
     *   该图集下所有图片统一计入 [Result.failures]。
     * @param imageScale 目标尺寸全局缩小系数，`1.0` 为 PAM 声明原尺寸；只影响位图分辨率不影响几何。
     * @param onCrop 流式消费：每裁好一张立刻回调、不再攒进 [Result.crops]，回调后像素即可被回收。
     */
    fun resolve(
        pam: PamInfo,
        plan: AtlasSplitter.Plan,
        loadAtlas: (atlasId: String, atlas: AtlasSplitter.Atlas) -> IntArray?,
        imageScale: Double = 1.0,
        onCrop: ((imageIndex: Int, crop: Crop) -> Unit)? = null,
    ): Result {
        val index = resourceIndex(plan)

        val failures = ArrayList<String>()
        var skipped = 0

        // image 下标 -> (图集 id, 矩形)
        val targets = LinkedHashMap<Int, Pair<String, AtlasSplitter.Image>>()
        pam.image.forEachIndexed { i, im ->
            val raw = im.name
            val id = resourceIdOf(raw)
            if (id == null) {
                failures += "image[$i]: 名字为空或没有可用的资源 id（原值 ${raw ?: "null"}）"
                return@forEachIndexed
            }
            val hit = index[id.lowercase()]
            if (hit == null) {
                failures += "image[$i] $id: RTON 清单里没有这个资源 id"
                return@forEachIndexed
            }
            if (AtlasSplitter.isPlaceholder(hit.second)) {
                skipped++
                return@forEachIndexed
            }
            targets[i] = hit
        }

        val crops = HashMap<Int, Crop>()
        val ratios = ArrayList<Double>()
        var resolved = 0

        // 按图集分组、整批裁完就丢（`full` 出了循环体即无引用）：峰值是「单张图集 + 一张裁片」，
        // 而非「+ 所有裁片」—— 后者在 4096² 图集上就是几百 MB 的瞬时尖峰。
        for ((atlasId, entries) in targets.entries.groupBy { it.value.first }) {
            val atlas = plan.atlases[atlasId]
            if (atlas == null) {
                entries.forEach { failures += "image[${it.key}]: RTON 里没有 id 为 $atlasId 的图集" }
                continue
            }

            val full = loadAtlas(atlasId, atlas)
            if (full == null) {
                entries.forEach { failures += "image[${it.key}]: 图集 ${atlas.name} 读不出来" }
                continue
            }

            for ((imageIndex, pair) in entries) {
                val rect = pair.second
                val declared = pam.image.getOrNull(imageIndex)?.size
                val dw = declared?.getOrNull(0) ?: 0
                val dh = declared?.getOrNull(1) ?: 0
                if (dw <= 0 || dh <= 0) {
                    failures += "image[$imageIndex] ${rect.id}: PAM 没记这个部件的尺寸（${dw}x$dh），无法确定该缩到多大"
                    continue
                }
                // 目标尺寸 = 声明尺寸 × imageScale。系数为 1 时逐字节等于从前。
                val tw = scaledSize(dw, imageScale)
                val th = scaledSize(dh, imageScale)
                try {
                    require(AtlasSplitter.isRectInBounds(rect, atlas)) {
                        "矩形 (${rect.ax},${rect.ay},${rect.aw},${rect.ah}) 超出 ${atlas.name} ${atlas.width}x${atlas.height}"
                    }
                    val raw = AtlasSplitter.crop(full, atlas.width, rect)
                    val crop = if (rect.aw == tw && rect.ah == th) {
                        Crop(tw, th, raw)
                    } else {
                        Crop(tw, th, resize(raw, rect.aw, rect.ah, tw, th))
                    }
                    resolved++
                    if (onCrop != null) onCrop(imageIndex, crop) else crops[imageIndex] = crop
                    if (rect.aw > 0 && rect.ah > 0) {
                        ratios += (rect.aw.toDouble() / dw + rect.ah.toDouble() / dh) / 2.0
                    }
                } catch (ex: Exception) {
                    failures += "image[$imageIndex] ${rect.id}: ${ex.message ?: ex.javaClass.simpleName}"
                }
            }
        }

        return Result(
            crops = crops,
            skippedPlaceholders = skipped,
            failures = failures.take(MAX_REPORTED_FAILURES),
            scaleFactor = ratios.takeIf { it.isNotEmpty() }?.sorted()?.let { it[it.size / 2] },
            resolvedCount = resolved,
        )
    }

    /** 声明尺寸 × 系数，至少 1 像素；系数 ≥ 1 时原样返回（不做放大）。 */
    private fun scaledSize(v: Int, scale: Double): Int =
        if (scale >= 1.0) v else (v * scale).roundToInt().coerceAtLeast(1)

    /**
     * 把裁出来的 [src]（[sw]×[sh]）等比缩放到 PAM 声明的 [dw]×[dh]。
     *
     * PAM 的 `image[].size` 是 **1200 基准档的标称尺寸**（与自己在哪个档位目录下无关），而 RTON
     * 同一资源 id 在 384/768/1536 各有一条，裁出矩形 = 标称 × 档位/1200（实测系数中位数 1.2837 /
     * 0.6434 / 0.3235）。不缩的话 1536 档会大 1.28 倍、部件互相错开"接不上"；原先那道
     * `w * h != px.size` 严格相等守卫会**丢弃**部件（实机即"缺胳膊少腿"）。改成缩放后几何与档位无关。
     *
     * 不做长宽比校验：实测残差中位 0.17px，超 3px 的 25/33717 全是 `1586x49` 这类细长图（短边取整
     * 被长边放大），不是坏数据；百分比阈值反而误伤小图。
     */
    private fun rescale(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val out = IntArray(dw * dh)
        val stepX = sw.toDouble() / dw
        val stepY = sh.toDouble() / dh
        val maxX = (sw - 1).toDouble()
        val maxY = (sh - 1).toDouble()
        for (y in 0 until dh) {
            // 用像素中心对齐（+0.5 / −0.5），否则整张图会往左上角偏半个像素
            val fy = ((y + 0.5) * stepY - 0.5).coerceIn(0.0, maxY)
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, sh - 1)
            val wy = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5) * stepX - 0.5).coerceIn(0.0, maxX)
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, sw - 1)
                out[y * dw + x] = blend4(
                    src[y0 * sw + x0], src[y0 * sw + x1],
                    src[y1 * sw + x0], src[y1 * sw + x1],
                    fx - x0, wy,
                )
            }
        }
        return out
    }

    /**
     * 缩到 [dw]×[dh]：缩小 2 倍以上走 [rescaleBox]（方框平均），否则走 [rescale]（2×2 双线性）。
     *
     * 分界线卡在 2 倍是有意的：`imageScale == 1` 时唯一的缩小是 1.28 倍、落在双线性那边 ——
     * 于是**限分辨率整个关掉时，输出与从前逐像素一致**。
     */
    private fun resize(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray =
        if (sw >= dw * 2 || sh >= dh * 2) rescaleBox(src, sw, sh, dw, dh)
        else rescale(src, sw, sh, dw, dh)

    /**
     * 方框平均缩小：每个目标像素取落进其方框的**全部**源像素平均（按 alpha 预乘）。
     *
     * [rescale] 只读 2×2 邻域，缩 2.56 倍时 61% 源像素一次都没被读过、高频细节闪成摩尔纹 ——
     * 预览限分辨率正好落在这个区间，故另开一条。预乘理由同 [rescale]：否则半透明边缘会混进透明像素的黑。
     */
    private fun rescaleBox(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val out = IntArray(dw * dh)
        val stepX = sw.toDouble() / dw
        val stepY = sh.toDouble() / dh
        for (y in 0 until dh) {
            // 方框取 [y·step, (y+1)·step) 的**整数像素**边界；退化成空框时兜到 1 像素高。
            val y0 = (y * stepY).toInt().coerceIn(0, sh - 1)
            val y1 = ((y + 1) * stepY).toInt().coerceIn(y0 + 1, sh)
            for (x in 0 until dw) {
                val x0 = (x * stepX).toInt().coerceIn(0, sw - 1)
                val x1 = ((x + 1) * stepX).toInt().coerceIn(x0 + 1, sw)
                var sa = 0L
                var sr = 0L
                var sg = 0L
                var sb = 0L
                for (sy in y0 until y1) {
                    val row = sy * sw
                    for (sx in x0 until x1) {
                        val p = src[row + sx]
                        val a = (p ushr 24) and 0xFF
                        sa += a
                        sr += ((p ushr 16) and 0xFF) * a
                        sg += ((p ushr 8) and 0xFF) * a
                        sb += (p and 0xFF) * a
                    }
                }
                // sa == 0 时整框全透明，out 本来就是 0，跳过省一次除法
                if (sa == 0L) continue
                val n = ((y1 - y0) * (x1 - x0)).toLong()
                val ai = (sa.toDouble() / n).roundToInt().coerceIn(0, 255)
                out[y * dw + x] = if (ai == 0) 0 else (ai shl 24) or
                    ((sr.toDouble() / sa).roundToInt().coerceIn(0, 255) shl 16) or
                    ((sg.toDouble() / sa).roundToInt().coerceIn(0, 255) shl 8) or
                    (sb.toDouble() / sa).roundToInt().coerceIn(0, 255)
            }
        }
        return out
    }

    /**
     * 四邻域双线性混合。**先按 alpha 预乘再插值**：直接对 ARGB 分量插值会把透明像素的黑混进来，
     * 剪纸动画的柔边整圈发黑。
     */
    private fun blend4(p00: Int, p10: Int, p01: Int, p11: Int, wx: Double, wy: Double): Int {
        val w00 = (1 - wx) * (1 - wy)
        val w10 = wx * (1 - wy)
        val w01 = (1 - wx) * wy
        val w11 = wx * wy

        val a00 = (p00 ushr 24) and 0xFF
        val a10 = (p10 ushr 24) and 0xFF
        val a01 = (p01 ushr 24) and 0xFF
        val a11 = (p11 ushr 24) and 0xFF

        val a = a00 * w00 + a10 * w10 + a01 * w01 + a11 * w11
        val ai = a.roundToInt().coerceIn(0, 255)
        if (ai == 0) return 0
        val r = ((p00 ushr 16) and 0xFF) * a00 * w00 + ((p10 ushr 16) and 0xFF) * a10 * w10 +
            ((p01 ushr 16) and 0xFF) * a01 * w01 + ((p11 ushr 16) and 0xFF) * a11 * w11
        val g = ((p00 ushr 8) and 0xFF) * a00 * w00 + ((p10 ushr 8) and 0xFF) * a10 * w10 +
            ((p01 ushr 8) and 0xFF) * a01 * w01 + ((p11 ushr 8) and 0xFF) * a11 * w11
        val b = (p00 and 0xFF) * a00 * w00 + (p10 and 0xFF) * a10 * w10 +
            (p01 and 0xFF) * a01 * w01 + (p11 and 0xFF) * a11 * w11
        return (ai shl 24) or
            ((r / a).roundToInt().coerceIn(0, 255) shl 16) or
            ((g / a).roundToInt().coerceIn(0, 255) shl 8) or
            (b / a).roundToInt().coerceIn(0, 255)
    }

    /** 把档位系数说成人话：384 档裁出来要放大 3 倍会明显发糊，提示换 1536 档图集。 */
    fun describeScale(scale: Double): String {
        val tier = listOf(384, 768, 1536).minByOrNull { abs(it / 1200.0 - scale) }
            ?: return "档位系数 %.3f".format(scale)
        val base = "图集按 %d 档裁出（%.3f 倍），已缩到 PAM 声明的尺寸".format(tier, scale)
        return if (tier < 1536) "$base —— 换 1536 档的图集会更清晰" else base
    }

    /**
     * 预览该把部件缩到多小的全局系数（`0 < s ≤ 1`），[resolve] 的 `imageScale` 直接吃它。
     *
     * 两道上限取**更紧的那个**：**像素预算** [PREVIEW_BUDGET_PIXELS]（面积按 s² 缩故取平方根，
     * 真正兜住 OOM 的那道）与**取景框长边** [PREVIEW_MAX_EDGE]（预览控件才一千来像素宽）。
     * 两道都不紧张时返回 `1.0`，即输出与加限分辨率之前逐像素一致。
     *
     * 只看声明尺寸、不看部件是否被画到，偏保守但省得为几 MB 去穿整条求值链。
     *
     * @param viewWidth / @param viewHeight 取景框宽高；传 0 表示未知，该上限不生效。
     */
    fun previewScale(pam: PamInfo, viewWidth: Double, viewHeight: Double): Double {
        var total = 0.0
        for (im in pam.image) {
            val w = im.size?.getOrNull(0) ?: continue
            val h = im.size?.getOrNull(1) ?: continue
            if (w > 0 && h > 0) total += w.toDouble() * h
        }
        val byBudget =
            if (total <= PREVIEW_BUDGET_PIXELS) 1.0 else sqrt(PREVIEW_BUDGET_PIXELS / total)

        val edge = maxOf(viewWidth, viewHeight)
        val byEdge = if (edge <= PREVIEW_MAX_EDGE) 1.0 else PREVIEW_MAX_EDGE / edge

        return minOf(1.0, byBudget, byEdge)
    }

    /**
     * 资源 id（小写）-> (图集 id, 矩形)。图集内同一资源可能被引用多次，保留第一条即可。
     *
     * `plan.byAtlas` 已按资源 id 去重，而同一 id 在 RTON 里 384/768/1536 三档各有一条 —— 拿到的
     * 是**其中一档**（实测遍历序恒 1536 在前）。因为 [rescale] 会把裁片统一缩到声明尺寸，
     * **选到哪一档都不影响几何**，只影响清晰度（见 [describeScale]）。
     *
     * 硬性要求是用户给的 `ATLASES/` 里得有这一档；只留了一档且非 1536 时会**报错**（"图集读不出来"）
     * 而不是画错 —— 逐张报失败是有意为之。不挑「磁盘上真实存在的档」是因为档位信息在
     * `planFromRoot` 摊平去重时就丢了（要改得动图集拆分功能在走的 `AtlasSplitter`），不值得。
     */
    private fun resourceIndex(
        plan: AtlasSplitter.Plan,
    ): Map<String, Pair<String, AtlasSplitter.Image>> {
        val out = HashMap<String, Pair<String, AtlasSplitter.Image>>()
        for ((atlasId, images) in plan.byAtlas) {
            for (im in images) out.putIfAbsent(im.id.lowercase(), atlasId to im)
        }
        return out
    }

    /**
     * 取 `短名|资源ID` 里竖线后半段；没有竖线时退回整个名字，查不到会记进 [Result.failures]。
     *
     * `internal` 而非 `private`：[PamUnpackScan] 打分要用**同一个函数**，另抄一份会两边静默漂移。
     */
    internal fun resourceIdOf(name: String?): String? {
        val n = name?.trim().orEmpty()
        if (n.isEmpty()) return null
        val bar = n.lastIndexOf('|')
        val id = if (bar >= 0) n.substring(bar + 1) else n
        return id.trim().ifEmpty { null }
    }

    /** 便于调用方判断"这个 PAM 到底需不需要图集"：一张图都没有时可以直接跳过加载。 */
    fun needsAtlas(pam: PamInfo): Boolean = pam.image.isNotEmpty()

    /** 图集目录扫描的转发，省得调用方同时 import 两个类。 */
    fun scanAtlasDir(dir: File): Map<String, File> = AtlasSplitter.scanAtlasDir(dir)
}
