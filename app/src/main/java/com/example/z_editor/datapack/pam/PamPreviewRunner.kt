package com.example.z_editor.datapack.pam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.z_editor.datapack.smf.AtlasSplitRunner
import com.example.z_editor.datapack.smf.AtlasSplitter
import com.example.z_editor.datapack.smf.PtxDecoder
import java.io.File
import kotlin.math.roundToInt

/**
 * PAM 预览的 Android 侧编排：把 PAM / 图集目录 / RTON 清单变成「可画的帧」。
 *
 * 只有本类碰 Android（`Bitmap` / `BitmapFactory` / `Log`）：单测没开 `isReturnDefaultValues`，
 * 一调 Android stub 就抛 `not mocked`，故 `PamTimeline` / `PamAssets` 保持纯算法。形态照 `AtlasSplitRunner`。
 *
 * 内存分三份（4096² 图集下从前直接 OOM）：1）载入期部件像素 —— [PamAssets.resolve] 走流式回调，
 * 由 Σ裁片 压到 1 张裁片；2）播放期常驻位图 —— 按 `PamAssets.previewScale` 全局系数缩小，
 * 系数 1.0 时输出与从前逐像素一致；3）单张图集本身（PTX 只能整张解，4096² = 67 MB）。
 * 1 与 2 的**峰值持平**（`Bitmap.createBitmap` 是拷贝），真正压下来的只有 2；3 要按块区域解码
 * 才消得掉 —— ASTC 块行连续，理论上可行。
 */
object PamPreviewRunner {

    private const val TAG = "PamPreviewRunner"

    data class Input(
        val pamFile: File,
        /** `ATLASES/` 那一级。 */
        val atlasDir: File,
        /** `RESOURCES*.RTON`。已加密的会自动过一层解密。 */
        val rtonFile: File,
    )

    data class Preview(
        val pam: PamInfo,
        /** `PamInfo.image` 下标 -> 位图。调用方用完必须调 [close]。 */
        val images: Map<Int, Bitmap>,
        /** 要播的时间线 —— **永远是主时间线**。 */
        val timeline: PamTimeline.SpriteRef,
        /** [timeline] 所有帧绘制范围的并集：预览照它等比缩放居中，才不会被裁掉；一帧都画不出时为 null。 */
        val bounds: PamTimeline.Bounds?,
        val skippedPlaceholders: Int,
        /** 失败明细；**已由 [PamAssets] 截到 20 条**，这里不再截一遍。 */
        val failures: List<String>,
        /** 值得单说一句的情况，比如"这份 PAM 不含图片"。 */
        val note: String?,
    ) {
        fun close() {
            images.values.forEach { it.recycle() }
        }
    }

    sealed interface LoadResult {
        data class Ok(val preview: Preview) : LoadResult
        data class Failed(val message: String) : LoadResult
    }

    /**
     * 读入并解析三份输入。同步阻塞，调用方负责放到 `Dispatchers.IO` 上跑。
     *
     * @param key `datapack_prefs` 里的 `encryption_key`，与批量转换、图集拆分共用同一份
     */
    fun load(input: Input, key: String?): LoadResult {
        // 分阶段计时：桌面 JVM 没有 .PTX 样本、ASTC 解码量不出来，"加载久卡在哪段"只有实机 logcat 能答。
        val t0 = System.nanoTime()
        val pamBytes = try {
            input.pamFile.readBytes()
        } catch (ex: Exception) {
            Log.w(TAG, "读取 PAM 失败: ${input.pamFile.absolutePath}", ex)
            return LoadResult.Failed("读取 PAM 失败：${ex.message ?: ex.javaClass.simpleName}")
        }

        val pam = try {
            PamBinaryReader.decode(pamBytes)
        } catch (ex: Exception) {
            Log.w(TAG, "解析 PAM 失败: ${input.pamFile.absolutePath}", ex)
            return LoadResult.Failed("解析 PAM 失败：${ex.message ?: ex.javaClass.simpleName}")
        }
        val tParse = System.nanoTime()

        // 预览**只播主时间线**（2026-10-11 定）：其余 sprite 是 Flash 符号库零件，单独播无意义。
        // 实测 565 份样本都有主时间线，没有的是残缺导出。
        val timeline = PamTimeline.mainTimeline(pam)
            ?: return LoadResult.Failed("这份 PAM 没有主时间线（只有符号库零件），没有可播放的动画")

        // 取景框载入时一次算好（放进合成里每帧重算会把播放卡死），只管几何、不碰图集，故放在加载图集之前。
        val bounds = PamTimeline.bounds(pam, timeline.index, includeDeclaredCanvas = true)
        val tBounds = System.nanoTime()

        if (!PamAssets.needsAtlas(pam)) {
            return LoadResult.Ok(
                Preview(pam, emptyMap(), timeline, bounds, 0, emptyList(), "这份 PAM 不含图片，不需要图集"),
            )
        }

        val plan = when (val r = AtlasSplitRunner.planFromFile(input.rtonFile, key)) {
            is AtlasSplitRunner.PlanResult.Ok -> r.plan
            AtlasSplitRunner.PlanResult.EncryptedNoKey ->
                return LoadResult.Failed("RTON 已加密，请先在数据包工具页配置密钥")

            is AtlasSplitRunner.PlanResult.Failed -> return LoadResult.Failed("RTON：${r.message}")
        }

        val onDisk = AtlasSplitter.scanAtlasDir(input.atlasDir)
        if (onDisk.isEmpty()) {
            return LoadResult.Failed("图集目录里没有 .PTX / .png 文件：${input.atlasDir.absolutePath}")
        }
        val tPlan = System.nanoTime()

        // 限分辨率：位图常驻到预览关掉为止，几十个部件按原尺寸全留就是几百 MB。系数必须**全局唯一**
        // —— `images` 按 image 下标共享，逐帧各缩一个系数会让同一张图有两个尺寸。
        val imageScale = PamAssets.previewScale(pam, bounds?.width ?: 0.0, bounds?.height ?: 0.0)

        // 流式：裁好一张回调一张、立刻转位图，`IntArray` 随即失去引用（"所有部件像素同时活着"那份内存消失）。
        // `PamAssets` 交出来的图已是目标尺寸（各档裁切矩形已统一缩到标称尺寸），直接建位图即可。
        //
        // 别再加回 `w * h != px.size` 的严格相等守卫：PAM 记的是 1200 基准档标称尺寸、非 1200 档
        // 必然不等，加了会逐个丢弃部件（实机"缺胳膊少腿、腿接不上"）。守卫已删。
        val bitmaps = HashMap<Int, Bitmap>()
        val assets = PamAssets.resolve(
            pam = pam,
            plan = plan,
            loadAtlas = { _, atlas ->
                val f = onDisk[atlas.name.lowercase()] ?: return@resolve null
                decodeAtlas(f, atlas)
            },
            imageScale = imageScale,
            onCrop = { index, crop ->
                bitmaps[index] =
                    Bitmap.createBitmap(crop.pixels, crop.width, crop.height, Bitmap.Config.ARGB_8888)
            },
        )

        // logcat 里能看出哪份开销是大头：常驻位图（限分辨率管这份）vs 最大单张图集的瞬时缓冲。
        val tAssets = System.nanoTime()
        val pixels = bitmaps.values.sumOf { it.width.toLong() * it.height }
        val biggestAtlas = plan.atlases.values.maxOfOrNull { it.width.toLong() * it.height } ?: 0L
        val ms = { from: Long, to: Long -> (to - from) / 1_000_000 }
        Log.i(
            TAG,
            "解析到 ${assets.resolvedCount} 个部件，预览分辨率 ${(imageScale * 100).roundToInt()}%；" +
                "常驻位图 $pixels 像素（约 ${pixels * 4 / 1024 / 1024} MB）；" +
                "最大图集 $biggestAtlas 像素（约 ${biggestAtlas * 4 / 1024 / 1024} MB，瞬时）",
        )
        Log.i(
            TAG,
            "分阶段耗时（ms）：读+解析 PAM ${ms(t0, tParse)}；算取景框 ${ms(tParse, tBounds)}" +
                "（主时间线 ${timeline.frameCount} 帧）；读 RTON+扫图集 ${ms(tBounds, tPlan)}；" +
                "解图集+裁切建位图 ${ms(tPlan, tAssets)}；合计 ${ms(t0, tAssets)}",
        )

        val base = when {
            bitmaps.isEmpty() -> "一张图都没解析出来，预览只会显示变换后的空框"
            assets.skippedPlaceholders > 0 && assets.scaleFactor != null ->
                PamAssets.describeScale(assets.scaleFactor) +
                    "；另跳过 ${assets.skippedPlaceholders} 张 1×1 占位图"

            assets.skippedPlaceholders > 0 ->
                "跳过 ${assets.skippedPlaceholders} 张 1×1 占位图（那是资源清单里的空条目）"

            assets.scaleFactor != null -> PamAssets.describeScale(assets.scaleFactor)

            else -> null
        }
        val note = listOfNotNull(
            base,
            // 一张都没解析出来时别提分辨率 —— 那会读成"已经渲染了，只是糊"，与实情相反
            if (imageScale < 1.0 && bitmaps.isNotEmpty()) {
                "部件过大，预览已按 %.0f%% 分辨率渲染以控制内存".format(imageScale * 100)
            } else null,
        ).joinToString("；").ifEmpty { null }

        return LoadResult.Ok(
            Preview(
                pam = pam,
                images = bitmaps,
                timeline = timeline,
                bounds = bounds,
                skippedPlaceholders = assets.skippedPlaceholders,
                failures = assets.failures,
                note = note,
            ),
        )
    }

    // ---- 图集解码 ----

    /**
     * 把一张图集整张解成 ARGB（行主序）。刻意不与 `AtlasSplitRunner` 内部那份复用：那份为省一次
     * 拷贝会保留 `Bitmap` 本体，这份统一只交回 `IntArray`。
     */
    private fun decodeAtlas(file: File, atlas: AtlasSplitter.Atlas): IntArray? = try {
        if (file.extension.equals("png", ignoreCase = true)) {
            decodePng(file, atlas)
        } else {
            decodePtx(file, atlas)
        }
    } catch (ex: Exception) {
        Log.w(TAG, "图集解码异常: ${file.name} (${atlas.width}x${atlas.height})", ex)
        null
    }

    private fun decodePng(file: File, atlas: AtlasSplitter.Atlas): IntArray? {
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        try {
            // PNG 头自带宽高，与 RTON 自报的尺寸核对：对不上说明配对错了图集，直接判该图集加载失败。
            if (bmp.width != atlas.width || bmp.height != atlas.height) {
                Log.w(
                    TAG,
                    "${file.name} 尺寸 ${bmp.width}x${bmp.height} 与 RTON 记录的 " +
                        "${atlas.width}x${atlas.height} 不一致，跳过该图集",
                )
                return null
            }
            val out = IntArray(bmp.width * bmp.height)
            bmp.getPixels(out, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            return out
        } finally {
            bmp.recycle()
        }
    }

    private fun decodePtx(file: File, atlas: AtlasSplitter.Atlas): IntArray? {
        // ATLASES/ 下的 .PTX 没有 PTX 头，尺寸只能靠 (RTON 宽, RTON 高, 文件大小) 反推块尺寸。
        val block = AtlasSplitter.inferAstcBlock(atlas.width, atlas.height, file.length())
        if (block == null) {
            Log.w(
                TAG,
                "${file.name} 大小 ${file.length()} 与 ${atlas.width}x${atlas.height} " +
                    "对不上 ASTC 5x5/6x6，跳过该图集",
            )
            return null
        }
        val (bw, _) = block
        val info = PtxDecoder.PtxInfo(
            width = atlas.width,
            height = atlas.height,
            // PtxDecoder.decode 只吃 width/height/format、不校验 check；解包后 PTX_INFO 已丢失，按定义合成即可。
            check = atlas.width * 16 / bw,
            format = if (bw == 5) PtxDecoder.FMT_ASTC_5x5 else PtxDecoder.FMT_ASTC_6x6,
            alphaSize = 0,
            alphaFormat = 0,
        )
        return PtxDecoder.decode(file.readBytes(), info)
    }
}
