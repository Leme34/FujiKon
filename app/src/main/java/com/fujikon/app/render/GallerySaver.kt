package com.fujikon.app.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.resume

/** Writes a rendered bitmap into the shared photo gallery. */
object GallerySaver {

    suspend fun save(
        context: Context,
        bitmap: Bitmap,
        format: String,
        album: String,
        baseName: String,
        presetName: String,
        sourceUri: Uri?,
        dateTaken: Long?,
        preserveExif: Boolean
    ): Uri = withContext(Dispatchers.IO) {
        val isPng = format.equals("PNG", true)
        val extension = if (isPng) "png" else "jpg"
        val mime = if (isPng) "image/png" else "image/jpeg"
        val safeAlbum = sanitize(album.ifBlank { "FujiKon" })
        val safePreset = sanitize(presetName).take(24).ifBlank { "Preset" }
        val safeBase = sanitize(baseName.substringBeforeLast('.')).take(48).ifBlank { "IMG" }
        val displayName = "${safeBase}_${safePreset}.$extension"

        // 1.6.111：只读源图 JPEG 头部（几 KB）拿到完整 APP1 EXIF 与拍摄时间。
        val info = if (preserveExif && !isPng && sourceUri != null) {
            runCatching {
                sourceUri.let { uri ->
                    context.contentResolver.openInputStream(uri)?.use { JpegHeaderReader.read(it) }
                }
            }.getOrNull()
        } else null
        val app1 = info?.let { ExifInjector.prepare(it, bitmap.width, bitmap.height) }
        val taken = dateTaken ?: info?.dateTaken

        if (Build.VERSION.SDK_INT >= 29) {
            saveViaMediaStore(
                context, bitmap, isPng, displayName, mime, safeAlbum, taken, app1,
                sourceUri, preserveExif
            )
        } else {
            saveLegacy(
                context, bitmap, isPng, displayName, mime, safeAlbum, taken, app1,
                sourceUri, preserveExif
            )
        }
    }

    /** API29+：编码时直接注入 EXIF 并写入 MediaStore，一次全文件 IO。 */
    private fun saveViaMediaStore(
        context: Context,
        bitmap: Bitmap,
        isPng: Boolean,
        displayName: String,
        mime: String,
        album: String,
        dateTaken: Long?,
        app1: ByteArray?,
        sourceUri: Uri?,
        preserveExif: Boolean
    ): Uri {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$album")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, dateTaken ?: System.currentTimeMillis())
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("无法创建相册条目")
        try {
            val injected = resolver.openOutputStream(uri)?.use { out ->
                writeCompressed(bitmap, isPng, out, app1)
            } ?: throw IOException("无法写入相册")
            if (app1 != null && !injected) throw IOException("EXIF 注入失败")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            // 少数异常 EXIF 结构回退到 ExifInterface 全量复制路径，保证不丢元数据。
            if (app1 != null) {
                return saveViaTemp(context, bitmap, isPng, displayName, mime, album, dateTaken, sourceUri, preserveExif)
            }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(
        context: Context,
        bitmap: Bitmap,
        isPng: Boolean,
        displayName: String,
        mime: String,
        album: String,
        dateTaken: Long?,
        app1: ByteArray?,
        sourceUri: Uri?,
        preserveExif: Boolean
    ): Uri {
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val directory = File(pictures, album)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建相册目录")
        var target = File(directory, displayName)
        if (target.exists()) {
            val stamp = ExifWriter.formatDate(System.currentTimeMillis())
            target = File(directory, "${target.nameWithoutExtension}_$stamp.${target.extension}")
        }
        val injected = FileOutputStream(target).use { out ->
            writeCompressed(bitmap, isPng, out, app1)
        }
        if (app1 != null && !injected) {
            target.delete()
            target = saveViaTempFile(context, bitmap, isPng, directory, displayName, sourceUri, preserveExif)
        }
        return suspendCancellableCoroutine { continuation ->
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf(mime)
            ) { _, uri ->
                if (continuation.isActive) {
                    continuation.resume(uri ?: Uri.fromFile(target))
                }
            }
        }
    }

    /** 编码 + 可选 EXIF 流式注入；返回是否完成注入（无需注入时恒为 true）。 */
    private fun writeCompressed(
        bitmap: Bitmap,
        isPng: Boolean,
        out: java.io.OutputStream,
        app1: ByteArray?
    ): Boolean {
        val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val wrapped = if (app1 != null) ExifInjector.WrappedOutputStream(out, app1) else null
        val target = wrapped ?: out
        val compressed = bitmap.compress(format, JPEG_QUALITY, target)
        if (!compressed) throw IOException("图片编码失败")
        target.flush()
        return wrapped?.injected ?: true
    }

    /** 兼容回退：临时文件编码 + ExifInterface 复制 + 写入相册。 */
    private fun saveViaTemp(
        context: Context,
        bitmap: Bitmap,
        isPng: Boolean,
        displayName: String,
        mime: String,
        album: String,
        dateTaken: Long?,
        sourceUri: Uri?,
        preserveExif: Boolean
    ): Uri {
        val temp = File.createTempFile("fujikon_", if (isPng) ".png" else ".jpg", context.cacheDir)
        return try {
            FileOutputStream(temp).use { out ->
                val compressed = bitmap.compress(
                    if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                    JPEG_QUALITY,
                    out
                )
                if (!compressed) throw IOException("图片编码失败")
            }
            val exifDate = if (preserveExif && !isPng && sourceUri != null) {
                ExifWriter.copy(context, sourceUri, temp, bitmap.width, bitmap.height)
            } else null
            saveViaMediaStoreFile(context, temp, displayName, mime, album, dateTaken ?: exifDate)
        } finally {
            temp.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaTempFile(
        context: Context,
        bitmap: Bitmap,
        isPng: Boolean,
        directory: File,
        displayName: String,
        sourceUri: Uri?,
        preserveExif: Boolean
    ): File {
        val temp = File.createTempFile("fujikon_", if (isPng) ".png" else ".jpg", context.cacheDir)
        return try {
            FileOutputStream(temp).use { out ->
                if (!bitmap.compress(
                        if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                        JPEG_QUALITY, out
                    )
                ) throw IOException("图片编码失败")
            }
            if (preserveExif && !isPng && sourceUri != null) {
                ExifWriter.copy(context, sourceUri, temp, bitmap.width, bitmap.height)
            }
            var target = File(directory, displayName)
            if (target.exists()) {
                val stamp = ExifWriter.formatDate(System.currentTimeMillis())
                target = File(directory, "${target.nameWithoutExtension}_$stamp.${target.extension}")
            }
            temp.inputStream().use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            target
        } finally {
            temp.delete()
        }
    }

    private fun saveViaMediaStoreFile(
        context: Context,
        file: File,
        displayName: String,
        mime: String,
        album: String,
        dateTaken: Long?
    ): Uri {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$album")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, dateTaken ?: System.currentTimeMillis())
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("无法创建相册条目")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IOException("无法写入相册")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim()

    /** 高保真 JPEG 质量：视觉近无损档，兼顾编码速度。1.6.97 由 92 提升到 95。 */
    internal const val JPEG_QUALITY = 95
}
