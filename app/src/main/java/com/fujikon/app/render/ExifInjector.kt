package com.fujikon.app.render

import java.io.OutputStream

/**
 * 1.6.111 导出提速：把源照片的 EXIF 以流式方式直接注入编码中的 JPEG，
 * 取代「写临时文件 → ExifInterface.saveAttributes 重写整个 JPEG → 再复制
 * 到 MediaStore」这条三次全文件 IO 链。画质逐字节无损（JPEG 熵数据不变），
 * EXIF 标签全量保留，仅原地修正 orientation 与输出像素尺寸。
 */
object ExifInjector {

    private const val EXIF_PREFIX_LEN = 6 // "Exif\0\0"
    private const val MAX_APP1_PAYLOAD = 65533 - 2

    /**
     * 基于源 APP1 载荷生成可直接插入 SOI 之后的段载荷。
     * 返回 null 表示无法安全注入（过大 / 结构异常），调用方回退旧路径。
     */
    fun prepare(info: JpegHeaderReader.Info, width: Int, height: Int): ByteArray? {
        val src = info.app1 ?: return null
        if (src.size > MAX_APP1_PAYLOAD || src.size < EXIF_PREFIX_LEN + 8) return null
        val app1 = src.copyOf()
        val start = EXIF_PREFIX_LEN
        val little = app1[start] == 'I'.code.toByte() && app1[start + 1] == 'I'.code.toByte()
        val big = app1[start] == 'M'.code.toByte() && app1[start + 1] == 'M'.code.toByte()
        if (!little && !big) return null
        val u16 = { pos: Int ->
            if (pos + 2 > app1.size) -1
            else if (little) (app1[pos].toInt() and 0xFF) or ((app1[pos + 1].toInt() and 0xFF) shl 8)
            else ((app1[pos].toInt() and 0xFF) shl 8) or (app1[pos + 1].toInt() and 0xFF)
        }
        val u32 = { pos: Int ->
            if (pos + 4 > app1.size) -1L
            else if (little) {
                (app1[pos].toLong() and 0xFF) or ((app1[pos + 1].toLong() and 0xFF) shl 8) or
                    ((app1[pos + 2].toLong() and 0xFF) shl 16) or ((app1[pos + 3].toLong() and 0xFF) shl 24)
            } else {
                ((app1[pos].toLong() and 0xFF) shl 24) or ((app1[pos + 1].toLong() and 0xFF) shl 16) or
                    ((app1[pos + 2].toLong() and 0xFF) shl 8) or (app1[pos + 3].toLong() and 0xFF)
            }
        }
        fun write16(pos: Int, value: Int) {
            if (pos < 0 || pos + 2 > app1.size) return
            if (little) {
                app1[pos] = (value and 0xFF).toByte()
                app1[pos + 1] = ((value shr 8) and 0xFF).toByte()
            } else {
                app1[pos] = ((value shr 8) and 0xFF).toByte()
                app1[pos + 1] = (value and 0xFF).toByte()
            }
        }
        fun write32(pos: Int, value: Int) {
            if (pos < 0 || pos + 4 > app1.size) return
            if (little) {
                app1[pos] = (value and 0xFF).toByte()
                app1[pos + 1] = ((value shr 8) and 0xFF).toByte()
                app1[pos + 2] = ((value shr 16) and 0xFF).toByte()
                app1[pos + 3] = ((value shr 24) and 0xFF).toByte()
            } else {
                app1[pos] = ((value shr 24) and 0xFF).toByte()
                app1[pos + 1] = ((value shr 16) and 0xFF).toByte()
                app1[pos + 2] = ((value shr 8) and 0xFF).toByte()
                app1[pos + 3] = (value and 0xFF).toByte()
            }
        }
        if (u16(start + 2) != 42) return null
        val ifd0 = u32(start + 4)
        if (ifd0 < 8 || start + ifd0 > app1.size - 2) return null

        var exifIfd = -1L
        fun visitIfd(offset: Long): Boolean {
            val pos = start + offset.toInt()
            if (pos < 0 || pos + 2 > app1.size) return false
            val entries = u16(pos)
            if (entries < 0 || pos + 2 + entries * 12 > app1.size) return false
            for (i in 0 until entries) {
                val e = pos + 2 + i * 12
                when (u16(e)) {
                    0x0112 -> if (u16(e + 2) == 3 && u32(e + 4) == 1L) write16(e + 8, 1)
                    0xA002 -> if (u16(e + 2) == 4) write32(e + 8, width) else if (u16(e + 2) == 3) write16(e + 8, width.coerceIn(0, 65535))
                    0xA003 -> if (u16(e + 2) == 4) write32(e + 8, height) else if (u16(e + 2) == 3) write16(e + 8, height.coerceIn(0, 65535))
                    0x8769 -> if (u16(e + 2) == 4 && u32(e + 4) == 1L) exifIfd = u32(e + 8)
                }
            }
            return true
        }
        if (!visitIfd(ifd0)) return null
        if (exifIfd > 0) visitIfd(exifIfd)
        return app1
    }

    /** 构造 SOI + APP1 首段，一次写入底层输出流。 */
    fun headerBytes(app1: ByteArray): ByteArray {
        val segLen = app1.size + 2 // 长度字段自身 2 字节
        val out = ByteArray(app1.size + 6) // SOI(2) + APP1 marker(2) + len(2) + payload
        out[0] = 0xFF.toByte(); out[1] = 0xD8.toByte() // SOI
        out[2] = 0xFF.toByte(); out[3] = 0xE1.toByte() // APP1
        out[4] = ((segLen shr 8) and 0xFF).toByte()
        out[5] = (segLen and 0xFF).toByte()
        System.arraycopy(app1, 0, out, 6, app1.size)
        return out
    }

    /**
     * 包装输出流：检测 bitmap.compress 输出的前两字节 SOI (FF D8)，
     * 紧跟插入完整 APP1 EXIF 段，之后全部直通。
     * [injected] 标记是否真正完成注入；false 时调用方应回退旧保存路径。
     */
    class WrappedOutputStream(
        private val delegate: OutputStream,
        private val app1: ByteArray
    ) : OutputStream() {
        private val header = headerBytes(app1)
        private var state = 0 // 0=等待 FF, 1=等待 D8, 2=完成注入
        val injected: Boolean get() = state == 2

        override fun write(b: Int) {
            val v = b and 0xFF
            if (state == 2) {
                delegate.write(v)
                return
            }
            if (state == 0 && v == 0xFF) {
                state = 1
            } else if (state == 1 && v == 0xD8) {
                delegate.write(header)
                state = 2
            } else {
                delegate.write(v)
                state = 2
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (state == 2) {
                delegate.write(b, off, len)
                return
            }
            var o = off
            var remaining = len
            while (remaining > 0 && state < 2) {
                val v = b[o].toInt() and 0xFF
                if (state == 0 && v == 0xFF) {
                    state = 1; o++; remaining--
                } else if (state == 1 && v == 0xD8) {
                    delegate.write(header)
                    state = 2; o++; remaining--
                } else {
                    delegate.write(b, off, len)
                    state = 2
                    return
                }
            }
            if (remaining > 0) delegate.write(b, o, remaining)
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
