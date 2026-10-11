package com.example.z_editor.datapack.pam.gif

import java.io.OutputStream

/**
 * GIF 的 LZW 压缩（纯 JVM，internal——只被 [GifEncoder] 用，单测直测）。
 *
 * 三个专门钉过的规范点：
 * 1. **LSB-first 位打包**（低位先出）——PNG/zlib 是 MSB-first，跨格式手写位打包的经典翻车点；
 * 2. **宽度增长按 giflib 规则**：每分配一个新码后，若 `nextCode == (1 shl width) + 1` 且
 *    `width < 12` 则 `width++`。编码端与解码端对每个"读一码→长一条"的事件同步走这条规则，
 *    位置天然对齐；提前/延后一格都会让后续码全部错位；
 * 3. **表满即时 CLEAR**：码分配到 4096 时立刻发 CLEAR 并重置——"deferred clear"（憋到
 *    下一次 miss 再清）是解码器兼容性陷阱，不做。
 */
internal class GifLzw(private val minCodeSize: Int) {

    private companion object {
        const val TABLE_SIZE = 1 shl 13 // 8192：最多 4096 项，负载 0.5
        const val MAX_CODE = 1 shl 12  // GIF 码值上界（0..4095 可用，4096 触发清表）
        const val TABLE_MASK = TABLE_SIZE - 1
    }

    private val clearCode = 1 shl minCodeSize
    private val eoiCode = clearCode + 1

    // 开地址字典：key = (prefixCode shl 8) or suffix；codes[i] == -1 表示空槽。
    // 不用 HashMap<Int,Int>：每帧 10 万像素级调用，装箱不可接受。
    private val keys = IntArray(TABLE_SIZE)
    private val codes = IntArray(TABLE_SIZE) { -1 }

    private val block = ByteArray(255) // 子块缓冲：攒满 255 字节连长度前缀一起写
    private var blockLen = 0

    private var bitAccum = 0
    private var bitCount = 0
    private var nextCode = 0
    private var width = 0

    /** 压缩一帧的调色板索引，输出已切成 ≤255 字节的子块流并带 0x00 终止子块。可重复调用（逐帧）。 */
    fun compress(indices: ByteArray, size: Int, out: OutputStream) {
        resetState()
        emit(clearCode, out)
        if (size > 0) {
            var prefix = indices[0].toInt() and 0xFF
            var i = 1
            while (i < size) {
                val suffix = indices[i].toInt() and 0xFF
                val found = lookup(prefix, suffix)
                if (found >= 0) {
                    prefix = found
                } else {
                    emit(prefix, out)
                    if (nextCode < MAX_CODE) {
                        insert(prefix, suffix, nextCode)
                        nextCode++
                        // giflib 的加宽规则（见类注释第 2 点）
                        if (nextCode == (1 shl width) + 1 && width < 12) width++
                    }
                    if (nextCode == MAX_CODE) {
                        // 表满即时 CLEAR（见类注释第 3 点）
                        emit(clearCode, out)
                        resetTable()
                    }
                    prefix = suffix
                }
                i++
            }
            emit(prefix, out)
        }
        emit(eoiCode, out)
        flushBits(out)
        flushBlock(out)
        out.write(0) // 子块流终止符
    }

    // ---- 状态 ----

    private fun resetState() {
        blockLen = 0
        bitAccum = 0
        bitCount = 0
        resetTable()
    }

    private fun resetTable() {
        codes.fill(-1)
        nextCode = eoiCode + 1
        width = minCodeSize + 1
    }

    // ---- 位打包与子块（LSB-first） ----

    private fun emit(code: Int, out: OutputStream) {
        bitAccum = bitAccum or (code shl bitCount)
        bitCount += width
        while (bitCount >= 8) {
            outByte(bitAccum and 0xFF, out)
            bitAccum = bitAccum ushr 8
            bitCount -= 8
        }
    }

    /** 不足一字节的尾码补零冲出。 */
    private fun flushBits(out: OutputStream) {
        if (bitCount > 0) {
            outByte(bitAccum and 0xFF, out)
            bitAccum = 0
            bitCount = 0
        }
    }

    private fun outByte(v: Int, out: OutputStream) {
        block[blockLen] = v.toByte()
        if (++blockLen == 255) flushBlock(out)
    }

    private fun flushBlock(out: OutputStream) {
        if (blockLen == 0) return
        out.write(blockLen)
        out.write(block, 0, blockLen)
        blockLen = 0
    }

    // ---- 字典 ----

    private fun hashIndex(prefix: Int, suffix: Int): Int {
        // Knuth 乘法散列压到 13 位；溢出回绕是确定性的，无碍
        val key = (prefix shl 8) or suffix
        return (key * 0x9E3779B1.toInt()) ushr 19
    }

    private fun lookup(prefix: Int, suffix: Int): Int {
        val key = (prefix shl 8) or suffix
        var idx = hashIndex(prefix, suffix)
        while (true) {
            val c = codes[idx]
            if (c < 0) return -1
            if (keys[idx] == key) return c
            idx = (idx + 1) and TABLE_MASK
        }
    }

    private fun insert(prefix: Int, suffix: Int, code: Int) {
        var idx = hashIndex(prefix, suffix)
        while (codes[idx] >= 0) idx = (idx + 1) and TABLE_MASK
        keys[idx] = (prefix shl 8) or suffix
        codes[idx] = code
    }
}
