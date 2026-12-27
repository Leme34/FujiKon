package com.fujikon.app.render

import androidx.exifinterface.media.ExifInterface
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * 1.6.112 解码 IO 提速：只读 JPEG 头部（APP1 EXIF 的 Orientation + SOF 宽高），
 * 取代 ExifInterface(InputStream) 把**整张 20M 原图**读进内存再解析的做法。
 *
 * 仅用于解码前的方向/尺寸探测，绝不参与 EXIF 保存（保存仍走 110 的
 * [ExifWriter.copy] 白名单链路），因此导出元数据与滤镜效果与 v1.6.110 完全一致。
 * 非 JPEG / 异常结构返回 null，调用方回退原有兼容路径。
 */
internal object JpegDecodeHeader {

    data class Info(
        val width: Int,
        val height: Int,
        val orientation: Int
    )

    /** 与 BitmapLoader 的 mark 上限一致，覆盖绝大多数相机 EXIF + 多段 APP。 */
    const val SCAN_LIMIT = 256 * 1024

    private const val TAG_ORIENTATION = 0x0112

    fun read(input: InputStream): Info? {
      return try {
        val limited = LimitedStream(input, SCAN_LIMIT)
        if (readU8(limited) != 0xFF || readU8(limited) != 0xD8) return null // SOI
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var width = -1
        var height = -1

        while (true) {
            var marker = readU8(limited)
            while (marker == 0xFF) marker = readU8(limited)
            if (marker == 0xD9 || marker == 0xDA) break // EOI / SOS
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            val length = readU16(limited)
            if (length < 2) return null
            val payload = length - 2

            when (marker) {
                0xE1 -> {
                    // APP1: "Exif\0\0" + TIFF header + IFD0
                    val prefix = ByteArray(6)
                    if (!readFully(limited, prefix)) return null
                    if (prefix.contentEquals(byteArrayOf('E'.code.toByte(), 'x'.code.toByte(),
                            'i'.code.toByte(), 'f'.code.toByte(), 0, 0))
                    ) {
                        val tiff = ByteArray(payload - 6)
                        if (!readFully(limited, tiff)) return null
                        orientation = parseOrientation(tiff) ?: return null
                    } else {
                        if (!skipFully(limited, payload - 6)) return null
                    }
                }
                in 0xC0..0xCF -> {
                    if (marker == 0xC4 || marker == 0xC8 || marker == 0xCC) {
                        if (!skipFully(limited, payload)) return null
                    } else {
                        if (payload < 5) return null
                        readU8(limited) // precision
                        height = readU16(limited)
                        width = readU16(limited)
                        if (width <= 0 || height <= 0) return null
                        // 跳过 SOF 段剩余组件描述；继续扫到 SOS，确保排在 SOF
                        // 之后的 APP1 EXIF 也能取到方向。
                        if (!skipFully(limited, payload - 5)) return null
                    }
                }
                else -> {
                    if (!skipFully(limited, payload)) return null
                }
            }
        }
        if (width > 0 && height > 0) Info(width, height, orientation) else null
      } catch (_: Exception) {
        null
      }
    }

    /** 解析 TIFF IFD0 中 tag 0x0112（Orientation，SHORT/count=1）。 */
    private fun parseOrientation(tiff: ByteArray): Int? {
        if (tiff.size < 8) return null
        val little = tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte()
        val big = tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte()
        if (!little && !big) return null
        fun u16(pos: Int): Int? {
            if (pos + 2 > tiff.size) return null
            val b0 = tiff[pos].toInt() and 0xFF
            val b1 = tiff[pos + 1].toInt() and 0xFF
            return if (little) b0 or (b1 shl 8) else (b0 shl 8) or b1
        }
        fun u32(pos: Int): Long? {
            if (pos + 4 > tiff.size) return null
            val b0 = tiff[pos].toLong() and 0xFF
            val b1 = tiff[pos + 1].toLong() and 0xFF
            val b2 = tiff[pos + 2].toLong() and 0xFF
            val b3 = tiff[pos + 3].toLong() and 0xFF
            return if (little) b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
        if (u16(2) != 42) return null
        val ifd0 = u32(4)?.toInt() ?: return null
        if (ifd0 < 8 || ifd0 + 2 > tiff.size) return null
        val entries = u16(ifd0) ?: return null
        for (i in 0 until entries) {
            val e = ifd0 + 2 + i * 12
            if (e + 12 > tiff.size) return null
            if (u16(e) == TAG_ORIENTATION) {
                if (u16(e + 2) != 3) return null // 类型非 SHORT，回退兼容路径
                return u16(e + 8) ?: null
            }
        }
        return ExifInterface.ORIENTATION_NORMAL // 没有 Orientation 标签 → 默认 NORMAL(1)
    }

    private fun readU8(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw EOFException()
        return v
    }

    private fun readU16(input: InputStream): Int = (readU8(input) shl 8) or readU8(input)

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Int): Boolean {
        var left = count
        while (left > 0) {
            val n = input.skip(left.toLong())
            if (n > 0) {
                left -= n.toInt()
            } else if (input.read() < 0) {
                return false
            }
        }
        return true
    }

    /** 严格限制头部扫描字节数，防止畸形/超大 APP 段导致整文件被读穿。 */
    private class LimitedStream(
        private val delegate: InputStream,
        private val limit: Int
    ) : InputStream() {
        private var consumed = 0
        override fun read(): Int {
            if (consumed >= limit) throw IOException("header scan limit exceeded")
            val v = delegate.read()
            if (v >= 0) consumed++
            return v
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (consumed >= limit) throw IOException("header scan limit exceeded")
            val n = delegate.read(b, off, minOf(len, limit - consumed))
            if (n > 0) consumed += n
            return n
        }
        override fun skip(n: Long): Long {
            if (consumed >= limit) throw IOException("header scan limit exceeded")
            val actual = delegate.skip(minOf(n, (limit - consumed).toLong()))
            consumed += actual.toInt()
            return actual
        }
    }
}
