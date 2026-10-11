package com.example.z_editor.datapack.ui

import com.example.z_editor.datapack.pam.PamTimeline

/** 一帧都画不出东西、或声明尺寸非正时的取景框兜底边长（PAM 坐标单位）。 */
const val FALLBACK_CANVAS = 768.0

/**
 * 预览画布把一条绘制指令合成成一个 3×3 仿射矩阵（行主序 9 元，直接喂
 * `android.graphics.Matrix.setValues`）。
 *
 * 为什么要单独立一个纯 JVM 类：`android.graphics.Matrix` 在单测里是 `not mocked` 的
 * stub（本项目没开 `testOptions { isReturnDefaultValues = true }`），画布里的 `pre*`/`post*`
 * 拼接测不到 —— 而**矩阵合成的顺序已经咬过两次**：2026-09-27 的转置 bug（[[pam 矩阵转置]]）、
 * 2026-10-02 的 fit 并进输出侧（见下）。抽出来才钉得住。形态照 `LayerBatch`。
 */
object PreviewTransform {

    /**
     * 链条（**右边先作用于点**）：
     *
     * ```
     * 位图像素 → ×fit（限分辨率时放大回声明尺寸）→ 帧变换 op → ×scale → 平移 (dx,dy) 到控件
     * ```
     *
     * ## fit 必须在帧变换的**输入侧**
     *
     * 帧变换矩阵是按**声明尺寸**的像素空间定义的，而限分辨率后位图比声明尺寸小，所以要先
     * ×fit 把位图像素放大回声明尺寸，再交给帧变换。曾经把 fit 与 scale"合成一次"拼在输出侧
     * （`postScale(scale·fit)`）：线性部分因均匀缩放可交换而侥幸不变，**平移分量却被多乘了
     * 一个 fit**，所有部件沿径向从帧原点飞出 —— 实机上就是"限了分辨率的动画全部部件错位"。
     * 两个缩放只有作用在**同一侧**时才能合并，跨着帧变换矩阵合并就是这个事故。
     *
     * ## fit == 1 时与"无限分辨率的旧路径"逐元素相等
     *
     * 旧代码 `setValues(op) → postScale(scale) → postTranslate(dx,dy)` 合成的正是
     * `T · S(scale) · M_op`，本函数在 fit=1 时给出同一组数 —— 这条等价性有单测守着
     * （[PreviewTransformTest]），保证没限分辨率的动画渲染与从前完全一致。
     *
     * @param fitX / fitY `声明尺寸 ÷ 位图实际尺寸`（见 `PamPreviewScreen` 的 `imageFit`），
     *   未限分辨率时为 1
     * @param scale PAM 空间到控件的等比缩放
     * @param dx / dy 平移到控件的偏移（含减掉取景框原点）
     * @param out 行主序 9 元，长度必须 ≥ 9，本函数只写 `out[0..8]`
     */
    fun compose(
        op: PamTimeline.DrawOp,
        fitX: Float,
        fitY: Float,
        scale: Float,
        dx: Float,
        dy: Float,
        out: FloatArray,
    ) {
        // M = T · S(scale) · M_op · S(fit) 的闭式解。逐项写开（point 变换）：
        //   x' = scale·fitX·m0·x + scale·fitY·m1·y + scale·tx + dx
        //   y' = scale·fitX·m2·x + scale·fitY·m3·y + scale·ty + dy
        // 注意 out[2]/out[5] 里**没有 fit**：fit 只放大输入坐标，不碰帧变换自带的平移。
        val m0 = (scale * fitX * op.m0).toFloat()
        val m1 = (scale * fitY * op.m1).toFloat()
        val m2 = (scale * fitX * op.m2).toFloat()
        val m3 = (scale * fitY * op.m3).toFloat()
        out[0] = m0
        out[1] = m1
        out[2] = (scale * op.tx + dx).toFloat()
        out[3] = m2
        out[4] = m3
        out[5] = (scale * op.ty + dy).toFloat()
        out[6] = 0f
        out[7] = 0f
        out[8] = 1f
    }

    /** 取景框 → 画布的一次仿射（等比缩放 + 居中平移）。 */
    data class Framing(val scale: Float, val dx: Float, val dy: Float)

    /**
     * 取景框外扩 2%：内容常常恰好贴边，不留点余量旋转/放大的部件会被画布切掉。
     * null 透传（那条时间线一帧都画不出东西）。宽度/高度为 0 时 pad 也是 0，与旧内联写法一致。
     */
    fun paddedView(b: PamTimeline.Bounds?): PamTimeline.Bounds? {
        if (b == null) return null
        val pad = maxOf(b.width, b.height) * 0.02
        return PamTimeline.Bounds(b.minX - pad, b.minY - pad, b.maxX + pad, b.maxY + pad)
    }

    /**
     * 取景框 → 画布变换。**这段以前内联在 `PreviewCanvas` 里**，抽出来是为了让导出与预览
     * 用的是同一份公式 —— 两边各写一遍就等于埋一次"导出与预览不一致"的雷。
     *
     * 数学与旧内联版逐字相同：
     * `scale = min(宽/取景宽, 高/取景高)`、居中偏移 `(画布-取景·scale)/2`、
     * `dx = offsetX - originX·scale`（减掉取景框原点）。
     *
     * 注意：控件那侧的 `ratio.coerceIn(0.25, 4.0)`（宽高比塑形）**故意不在这里** ——
     * 那是控件为了不变成细长条做的限幅，导出按真实取景框算，不该跟着夹。
     *
     * @param width/height 画布尺寸。用 Float 而不是 Int：旧内联版的 `size.width` 就是 Float，
     *   换成 Int 会在 scale 上引入截断差。
     */
    fun framing(view: PamTimeline.Bounds?, width: Float, height: Float): Framing {
        val viewW = view?.width?.takeIf { it > 0.0 } ?: FALLBACK_CANVAS
        val viewH = view?.height?.takeIf { it > 0.0 } ?: FALLBACK_CANVAS
        val scale = minOf(width / viewW, height / viewH)
        val offsetX = (width - viewW * scale) / 2.0
        val offsetY = (height - viewH * scale) / 2.0
        val originX = view?.minX ?: 0.0
        val originY = view?.minY ?: 0.0
        return Framing(
            scale = scale.toFloat(),
            dx = (offsetX - originX * scale).toFloat(),
            dy = (offsetY - originY * scale).toFloat(),
        )
    }
}
