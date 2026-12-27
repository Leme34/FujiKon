package com.fujikon.app.render

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 轻量 JPEG 头部解析器：只读文件前部的标记段（通常 < 32KB），一次拿到
 * 尺寸、EXIF 方向与拍摄时间，并保留原始 APP1 字节供导出流式注入。
 *
 * 1.6.111 提速：旧路径对每个 URI 依次 openInputStream 三次（ExifInterface 读
 * orientation、decodeBounds 读尺寸、decodeStream 真正解码），20M 相机原图在
 * 真机 ContentProvider 上每次打开 + 读取都是显著开销。现在对 JPEG 只需一次
 * 打开、一次头部读取 + reset 即可把同一个流交给解码器；非 JPEG 或头部异常
 * 时返回 null，调用方回退到 androidx ExifInterface 原路径，行为完全兼容。
 */
object JpegHeaderReader {

    data class Info(
        val width: Int,
        val height: Int,
        val orientation: Int,
        /** 完整 APP1 段载荷（含 "Exif\0\0" 与 TIFF 数据），用于导出注入；可为 null。 */
        val app1: ByteArray?,
        /** 从 EXIF DateTimeOriginal / DateTime 解析出的拍摄时间（毫秒），可为 null。 */
        val dateTaken: Long?
    )

    /** 最多扫描 256KB 头部；超过仍未遇到 SOF 就放弃解析并回退。 */
    private const val MAX_HEADER_SCAN = 256 * 1024
    private val EXIF_PREFIX = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)

    fun read(input: InputStream): Info? {
        return try {
        val limited = LimitedInputStream(input, MAX_HEADER_SCAN)
        val soi0 = limited.read()
        val soi1 = limited.read()
        if (soi0 != 0xFF || soi1 != 0xD8) return null
        var width = 0
        var height = 0
        var app1: ByteArray? = null
        var orientation = ExifInterfaceCompat.ORIENTATION_NORMAL
        var dateTaken: Long? = null
        while (true) {
            var marker = limited.read()
            while (marker == 0xFF) marker = limited.read() // 跳过填充 0xFF
            if (marker < 0 || marker == 0xD9 || marker == 0xDA) break // EOI / SOS
            if (marker == 0x01 || marker in 0xD0..0xD7) continue // 无长度标记
            val lenHi = limited.read()
            val lenLo = limited.read()
            if (lenHi < 0 || lenLo < 0) return null
            val len = (lenHi shl 8) or lenLo
            if (len < 2) return null
            val payloadLen = len - 2
            when (marker) {
                0xE1 -> {
                    val buf = readFully(limited, payloadLen) ?: return null
                    if (buf.size >= EXIF_PREFIX.size && buf.copyOfRange(0, EXIF_PREFIX.size).contentEquals(EXIF_PREFIX)) {
                        // 仅完整 APP1 才保留用于导出注入；截断数据不可注入（但仍可解析方向）。
                        if (buf.size == payloadLen) app1 = buf
                        val exif = ExifTiff.parse(buf, EXIF_PREFIX.size)
                        if (exif != null) {
                            orientation = exif.orientation
                            dateTaken = exif.dateTaken
                        }
                    }
                }
                in 0xC0..0xCF -> {
                    if (marker == 0xC4 || marker == 0xC8 || marker == 0xCC) {
                        if (!skipFully(limited, payloadLen)) return null
                    } else {
                        if (payloadLen < 5) return null
                        val seg = readFully(limited, 5) ?: return null
                        height = ((seg[1].toInt() and 0xFF) shl 8) or (seg[2].toInt() and 0xFF)
                        width = ((seg[3].toInt() and 0xFF) shl 8) or (seg[4].toInt() and 0xFF)
                        skipFully(limited, payloadLen - 5)
                        if (width > 0 && height > 0 && app1 != null) break
                    }
                }
                else -> if (!skipFully(limited, payloadLen)) return null
            }
        }
        if (width <= 0 || height <= 0) null
        else Info(width, height, orientation, app1, dateTaken)
        } catch (_: Exception) {
            null
        }
    }

    private fun readFully(input: InputStream, n: Int): ByteArray? {
        if (n < 0) return null
        val out = ByteArrayOutputStream(n)
        val buf = ByteArray(4096)
        var remaining = n
        while (remaining > 0) {
            val r = input.read(buf, 0, minOf(buf.size, remaining))
            if (r < 0) return null
            out.write(buf, 0, r)
            remaining -= r
        }
        return out.toByteArray()
    }

    private fun skipFully(input: InputStream, n: Int): Boolean {
        var remaining = n
        while (remaining > 0) {
            val skipped = input.skip(remaining.toLong())
            if (skipped > 0) {
                remaining -= skipped.toInt()
            } else if (input.read() < 0) {
                return false
            }
        }
        return true
    }

    /** 只支持小端/大端 TIFF 的 IFD0 与 ExifIFD 常见标签，不分配整文件缓冲。 */
    private object ExifTiff {
        data class Result(val orientation: Int, val dateTaken: Long?)

        fun parse(app1: ByteArray, start: Int): Result? {
            if (start + 8 > app1.size) return null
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
                    (app1[pos].toLong() and 0xFF) or
                        ((app1[pos + 1].toLong() and 0xFF) shl 8) or
                        ((app1[pos + 2].toLong() and 0xFF) shl 16) or
                        ((app1[pos + 3].toLong() and 0xFF) shl 24)
                } else {
                    ((app1[pos].toLong() and 0xFF) shl 24) or
                        ((app1[pos + 1].toLong() and 0xFF) shl 16) or
                        ((app1[pos + 2].toLong() and 0xFF) shl 8) or
                        (app1[pos + 3].toLong() and 0xFF)
                }
            }
            if (u16(start + 2) != 42) return null
            val ifd0 = u32(start + 4)
            if (ifd0 < 8 || start + ifd0 > app1.size - 2) return null

            var orientation = ExifInterfaceCompat.ORIENTATION_NORMAL
            var dateTime: String? = null
            var dateTimeOriginal: String? = null
            var exifIfd = -1L

            fun readIfd(offset: Long): Boolean {
                val pos = start + offset.toInt()
                if (pos < 0 || pos + 2 > app1.size) return false
                val entries = u16(pos)
                if (entries < 0 || pos + 2 + entries * 12 > app1.size) return false
                for (i in 0 until entries) {
                    val e = pos + 2 + i * 12
                    val tag = u16(e)
                    val type = u16(e + 2)
                    val count = u32(e + 4)
                    when (tag) {
                        0x0112 -> if (type == 3 && count == 1L) orientation = u16(e + 8).coerceAtLeast(1)
                        0x0132 -> dateTime = readAscii(app1, u16, u32, e + 8, type, count, start)
                        0x8769 -> if (type == 4 && count == 1L) exifIfd = u32(e + 8)
                        0x9003 -> dateTimeOriginal = readAscii(app1, u16, u32, e + 8, type, count, start)
                    }
                }
                return true
            }

            if (!readIfd(ifd0)) return null
            if (exifIfd > 0) readIfd(exifIfd)
            return Result(
                orientation,
                parseDate(dateTimeOriginal) ?: parseDate(dateTime)
            )
        }

        private fun readAscii(
            app1: ByteArray,
            u16: (Int) -> Int,
            u32: (Int) -> Long,
            valuePos: Int,
            type: Int,
            count: Long,
            tiffStart: Int
        ): String? {
            if (type != 2 || count <= 0 || count > 64) return null
            val offset = if (count <= 4) valuePos else tiffStart + u32(valuePos).toInt()
            val len = count.toInt()
            if (offset < 0 || offset + len > app1.size) return null
            return String(app1, offset, len, Charsets.US_ASCII).trim('\u0000', ' ')
                .takeIf { it.isNotBlank() }
        }

        private fun parseDate(text: String?): Long? = try {
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(text ?: "")?.time
                ?.takeIf { it > 0L }
        } catch (_: Exception) {
            null
        }
    }

    private object ExifInterfaceCompat {
        const val ORIENTATION_NORMAL = 1
    }

    /** 防无限读：限制头部扫描上限，超限直接抛异常由 [read] 捕获回退。 */
    private class LimitedInputStream(private val delegate: InputStream, private val limit: Int) : InputStream() {
        private var readBytes = 0
        override fun read(): Int {
            if (readBytes >= limit) throw IOException("header limit exceeded")
            val v = delegate.read()
            if (v >= 0) readBytes++
            return v
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (readBytes >= limit) throw IOException("header limit exceeded")
            val r = delegate.read(b, off, minOf(len, limit - readBytes))
            if (r > 0) readBytes += r
            return r
        }
        override fun skip(n: Long): Long {
            val r = delegate.skip(minOf(n, (limit - readBytes).toLong()))
            readBytes += r.toInt()
            return r
        }
    }
}
