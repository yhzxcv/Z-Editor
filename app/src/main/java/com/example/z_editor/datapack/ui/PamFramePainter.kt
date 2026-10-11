package com.example.z_editor.datapack.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.example.z_editor.datapack.pam.PamPreviewRunner
import com.example.z_editor.datapack.pam.PamTimeline

/** 原色标记：与 `PamTimeline.DrawOp.tint` 的默认值同名同值。 */
private const val NO_TINT = 0xFFFFFF

/**
 * 把一帧的 [PamTimeline.DrawOp] 列表画到任意 `Canvas` 上（控件画布与导出用的离屏位图都走这里）。
 *
 * **存在的唯一理由是"预览与导出不许分叉"**：逐 op 的矩阵合成、fit 补偿、alpha 与染色滤镜
 * 曾经内联在 `PreviewCanvas` 里，导出若另写一份，迟早会出现"预览看着对、导出错位"。
 * 取景数学在 [PreviewTransform.framing]，这里只管把 op 循环画出来。
 *
 * 形态是 android.graphics 级、无 Compose import —— 预览与导出**各建一个实例**
 * （Paint/Matrix 逐 op 变更，不跨线程共享）。
 */
internal class PamFramePainter(private val preview: PamPreviewRunner.Preview) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val matrix = Matrix()
    private val values = FloatArray(9)

    /** 染色滤镜缓存：真样本里约 0.3% 的帧用到，但导出会逐帧重复遇到同样的 tint。 */
    private val tintCache = HashMap<Int, ColorMatrixColorFilter>()

    /**
     * 部件位图可能比 PAM 声明的尺寸小（`PamAssets.previewScale` 为控内存限了分辨率），
     * 而帧变换矩阵是按**声明尺寸**的像素空间定义的 —— 所以按「声明 ÷ 实际」补一个缩放，
     * 几何才不跑偏。没限分辨率时两项都是 1，等于不补。
     *
     * 用 Pair 存而不是两个 FloatArray：一次预览只建一次，几十项而已。
     */
    private val imageFit: Map<Int, Pair<Float, Float>> = preview.images.mapValues { (index, bmp) ->
        val d = preview.pam.image.getOrNull(index)?.size
        val kx =
            if (d != null && d.size >= 2 && d[0] > 0 && bmp.width > 0) d[0].toFloat() / bmp.width
            else 1f
        val ky =
            if (d != null && d.size >= 2 && d[1] > 0 && bmp.height > 0) d[1].toFloat() / bmp.height
            else 1f
        kx to ky
    }

    /**
     * @param view 取景框（[PreviewTransform.paddedView] 处理过），null 走正方兜底
     */
    fun draw(
        canvas: Canvas,
        ops: List<PamTimeline.DrawOp>,
        width: Float,
        height: Float,
        view: PamTimeline.Bounds?,
    ) {
        if (ops.isEmpty()) return
        val framing = PreviewTransform.framing(view, width, height)

        for (op in ops) {
            val bmp: Bitmap = preview.images[op.imageIndex] ?: continue

            // 矩阵合成抽在 [PreviewTransform]（纯 JVM、可单测）：fit 在帧变换的输入侧，
            // 平移分量不吃 fit —— 顺序咬过两次，别再在这里手拼 pre/post。见它的类注释。
            val fit = imageFit[op.imageIndex] ?: (1f to 1f)
            PreviewTransform.compose(
                op = op,
                fitX = fit.first,
                fitY = fit.second,
                scale = framing.scale,
                dx = framing.dx,
                dy = framing.dy,
                out = values,
            )
            matrix.setValues(values)

            paint.alpha = op.alpha
            paint.colorFilter = if (op.tint == NO_TINT) null else tintFilter(op.tint)

            canvas.drawBitmap(bmp, matrix, paint)
        }
    }

    /** 逐通道乘算的染色滤镜。只有非原色时才建（真样本里约 0.3% 的帧会用到）。 */
    private fun tintFilter(tint: Int): ColorMatrixColorFilter =
        tintCache.getOrPut(tint) {
            ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        (tint shr 16 and 0xFF) / 255f, 0f, 0f, 0f, 0f,
                        0f, (tint shr 8 and 0xFF) / 255f, 0f, 0f, 0f,
                        0f, 0f, (tint and 0xFF) / 255f, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }
}
