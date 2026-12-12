package com.example.z_editor.datapack.smf

import java.util.IdentityHashMap

/**
 * CN RSB 前缀压缩名字表（trie）的写入侧。
 *
 * 节点 4 B：低字节是字符（0 = 叶子），高 24 位是「下一兄弟」的偏移 /4，相对表起点。
 * 子节点紧跟父节点之后；**兄弟顺序 = 插入顺序，不是字典序**，所以必须按原表的解析
 * 顺序重插才能逐字节还原。叶子记录长度由调用方决定：子组文件表 12 B（is_image /
 * offset / size），图像条目还要再跟 20 B。
 *
 * 与 `pvzr/tools/rsb/cn_trie.py` 等价（容器 FILE_LIST 那套 4 B 记录目前用不到）。
 */
internal class RsbTrie {

    private class Node(val ch: Int) {
        val kids = LinkedHashMap<Int, Node>()
        var record: ByteArray? = null
    }

    private val root = Node(-1)

    /** [name] 是原始字节（分隔符 `\`，不是 `/`）；[record] 原样写在叶子节点后。 */
    fun insert(name: ByteArray, record: ByteArray) {
        var cur = root
        for (b in name) {
            val ch = b.toInt() and 0xFF
            var next = cur.kids[ch]
            if (next == null) {
                next = Node(ch)
                cur.kids[ch] = next
            }
            cur = next
        }
        var leaf = cur.kids[0]
        if (leaf == null) {
            leaf = Node(0)
            cur.kids[0] = leaf
        }
        check(leaf.record == null) { "trie 重复路径" }
        leaf.record = record
    }

    fun size(): Int {
        var total = 0
        val stack = ArrayDeque<Node>()
        for (k in root.kids.values) stack.addLast(k)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            total += 4
            val rec = n.record
            if (rec != null) {
                total += rec.size
            } else {
                for (k in n.kids.values) stack.addLast(k)
            }
        }
        return total
    }

    /** 表内偏移从 0 起算；返回值可直接写进子组的文件表区。 */
    fun serialize(): ByteArray {
        val total = size()
        val buf = ByteArray(total)
        val pos = IdentityHashMap<Node, Int>()
        var addr = 0
        for (k in root.kids.values) addr = assign(k, addr, pos)
        check(addr == total) { "trie 尺寸计算不一致" }
        emitKids(root, buf, pos)
        return buf
    }

    private fun assign(node: Node, addr: Int, pos: IdentityHashMap<Node, Int>): Int {
        pos[node] = addr
        var next = addr + 4
        val rec = node.record
        if (rec != null) {
            next += rec.size
        } else {
            for (k in node.kids.values) next = assign(k, next, pos)
        }
        return next
    }

    private fun emitKids(parent: Node, buf: ByteArray, pos: IdentityHashMap<Node, Int>) {
        val kids = parent.kids.values.toList()
        for (i in kids.indices) {
            val node = kids[i]
            val at = pos[node] ?: error("trie 节点未寻址")
            val sib = if (i + 1 < kids.size) {
                (pos[kids[i + 1]] ?: error("trie 节点未寻址")) / 4
            } else {
                0
            }
            check(sib <= 0xFFFFFF) { "trie 兄弟偏移超出 24 位" }
            putU32(buf, at, node.ch or (sib shl 8))
            val rec = node.record
            if (rec != null) {
                rec.copyInto(buf, at + 4)
            } else {
                emitKids(node, buf, pos)
            }
        }
    }

    private fun putU32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
