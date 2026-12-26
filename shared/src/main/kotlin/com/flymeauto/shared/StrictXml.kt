package com.flymeauto.shared

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

object StrictXml {
    fun findManifest(zip: ZipInputStream): Boolean {
        var budget = 32 * 1024 * 1024
        val buffer = ByteArray(8192)
        repeat(4096) {
            val entry = zip.nextEntry ?: return false
            if (entry.name == "AndroidManifest.xml") return true
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                budget -= n
                if (budget < 0) return false
            }
        }
        return false
    }

    fun parse(data: ByteArray, visit: (String, Map<String, String>, Map<String, Int>) -> Unit) {
        require(data.size in 8..4194304)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun short(i: Int) = b.getShort(i).toInt() and 65535
        require(short(0) == 3 && short(2) == 8 && b.getInt(4) == data.size)
        var p = 8
        var pool: Pool? = null
        fun str(i: Int) = requireNotNull(pool)[b.getInt(i)]
        val stack = mutableListOf<String>()
        val namespaces = mutableListOf<Triple<Int, Int, Int>>()
        var closed = false
        var nodes = 0
        var application = false
        while (p < data.size) {
            require(data.size - p >= 8 && ++nodes <= 50000)
            val type = short(p)
            val header = short(p + 2)
            val size = b.getInt(p + 4)
            require(header >= 8 && size in header..data.size - p && size % 4 == 0)
            if (type != 1) require(pool != null)
            if (type in 0x100..0x103) {
                require(header == 16 && size >= 24)
                if (b.getInt(p + 12) != -1) str(p + 12)
            }
            when (type) {
                1 -> {
                    require(p == 8 && header == 28)
                    pool = Pool(b, p, size)
                }
                0x180 -> require(header == 8 && stack.isEmpty() && !closed && (size - 8) / 4 <= requireNotNull(pool).count)
                0x100, 0x101 -> {
                    require(size == 24)
                    if (b.getInt(p + 16) != -1) str(p + 16)
                    str(p + 20)
                    val ns = Triple(stack.size, b.getInt(p + 16), b.getInt(p + 20))
                    if (type == 0x100) {
                        require(!closed && namespaces.size < 128)
                        namespaces.add(ns)
                    } else require(namespaces.removeAt(namespaces.lastIndex) == ns)
                }
                0x103 -> {
                    require(size == 24 && b.getInt(p + 16) == -1)
                    require(stack.removeAt(stack.lastIndex) == str(p + 20))
                    closed = stack.isEmpty()
                }
                0x102 -> {
                    require(!closed && size >= 36 && stack.size < 64 && b.getInt(p + 16) == -1)
                    val tag = str(p + 20)
                    require(tag.length in 1..256 && (stack.isEmpty() == (tag == "manifest")))
                    val parent = stack.lastOrNull()
                    when (tag) {
                        "uses-sdk", "uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m" -> require(parent == "manifest")
                        "application" -> {
                            require(parent == "manifest" && !application)
                            application = true
                        }
                        "service", "receiver" -> require(parent == "application")
                    }
                    stack.add(tag)
                    val count = short(p + 28)
                    require(count <= 1024 && short(p + 24) == 20 && short(p + 26) == 20 && size == 36 + count * 20)
                    for (i in listOf(30, 32, 34)) require(short(p + i) <= count)
                    val strings = mutableMapOf<String, String>()
                    val ints = mutableMapOf<String, Int>()
                    val seen = mutableSetOf<String>()
                    repeat(count) { i ->
                        val off = p + 36 + i * 20
                        val ns = if (b.getInt(off) == -1) null else str(off)
                        val name = str(off + 4)
                        require(name.length in 1..256 && short(off + 12) == 8 && data[off + 14].toInt() == 0)
                        val raw = if (b.getInt(off + 8) == -1) null else str(off + 8)
                        val kind = data[off + 15].toInt() and 255
                        val value = b.getInt(off + 16)
                        val text = if (kind == 3) str(off + 16) else null
                        if (name == "package") {
                            if (tag != "manifest" || ns != null) return@repeat
                        } else if (ns != "http://schemas.android.com/apk/res/android") return@repeat
                        require(seen.add(name))
                        if (name in setOf("package", "name", "permission") && text != null) {
                            require(text.length <= 512 && text == text.trim() && (raw == null || raw == text))
                        }
                        if (name == "maxSdkVersion") require(kind in 16..17 && value > 0)
                        if (text != null) strings[name] = text
                        if (kind in 16..31) ints[name] = value
                    }
                    visit(tag, strings, ints)
                }
                else -> error("Unsupported XML chunk")
            }
            p += size
        }
        require(closed && namespaces.isEmpty())
    }

    private class Pool(private val b: ByteBuffer, private val base: Int, size: Int) {
        val count = b.getInt(base + 8)
        private val utf8 = b.getInt(base + 16) and 256 != 0
        private val start = b.getInt(base + 20)
        private val end = base + size
        private val cache = HashMap<Int, String>()
        private var budget = 4194304
        init {
            require(count in 1..65536 && b.getInt(base + 12) == 0 && b.getInt(base + 24) == 0)
            require(start in (28 + count * 4) until size)
            val offsets = sortedSetOf<Int>()
            repeat(count) { offsets.add(offset(it)) }
            var next = base + start
            for (off in offsets) {
                require(off >= next)
                next = record(off, false).first
            }
        }

        private fun offset(index: Int): Int {
            require(index in 0 until count)
            val rel = b.getInt(base + 28 + index * 4)
            require(rel in 0 until (end - base - start))
            return base + start + rel
        }

        operator fun get(index: Int): String {
            val off = offset(index)
            return cache.getOrPut(off) { record(off, true).second }
        }

        // Validate unused records without allocating decoded strings or character arrays.
        private fun validateEncoding(begin: Int, bytes: Int, chars: Int) {
            var i = begin
            val limit = begin + bytes
            var units = 0
            fun next(): Int {
                require(i < limit)
                return b.get(i++).toInt() and 255
            }
            while (i < limit) {
                if (!utf8) {
                    val u = next() or (next() shl 8)
                    require(u != 0 && u !in 0xdc00..0xdfff)
                    if (u in 0xd800..0xdbff) {
                        require((next() or (next() shl 8)) in 0xdc00..0xdfff)
                        units++
                    }
                    units++
                    continue
                }
                val lead = next()
                val extra = when (lead) {
                    in 1..127 -> 0
                    in 0xc2..0xdf -> 1
                    in 0xe0..0xef -> 2
                    in 0xf0..0xf4 -> 3
                    else -> error("Invalid UTF-8")
                }
                var code = if (extra == 0) lead else lead and (63 shr extra)
                repeat(extra) {
                    val tail = next()
                    require(tail in 128..191)
                    code = (code shl 6) or (tail and 63)
                }
                require(code !in 0xd800..0xdfff && code <= 0x10ffff)
                require(extra != 2 || code >= 0x800)
                require(extra != 3 || code >= 0x10000)
                units += if (code > 65535) 2 else 1
            }
            require(units == chars)
        }

        private fun record(off: Int, decode: Boolean): Pair<Int, String> {
            var cursor = off
            fun unit(): Int {
                require(end - cursor >= if (utf8) 1 else 2)
                if (utf8) return b.get(cursor++).toInt() and 255
                cursor += 2
                return b.getShort(cursor - 2).toInt() and 65535
            }
            fun length(): Int {
                val n = unit()
                val flag = if (utf8) 128 else 32768
                return if (n < flag) n else ((n - flag) shl (if (utf8) 8 else 16)) or unit()
            }
            val chars = length()
            require(chars in 0..16384)
            val bytes = if (utf8) length() else chars * 2
            require(bytes in 0..32768 && bytes <= end - cursor)
            val begin = cursor
            cursor += bytes
            require(unit() == 0)
            if (!decode) {
                validateEncoding(begin, bytes, chars)
                return cursor to ""
            }
            val charset = if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE
            val decoded = charset.newDecoder().decode(ByteBuffer.wrap(b.array(), begin, bytes))
            require(decoded.length == chars && '\u0000' !in decoded)
            budget -= maxOf(bytes, chars * 2)
            require(budget >= 0)
            return cursor to decoded.toString()
        }
    }
}
