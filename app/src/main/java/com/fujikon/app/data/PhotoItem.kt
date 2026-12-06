package com.fujikon.app.data

import android.net.Uri

data class PhotoItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val dateTaken: Long,
    val dateAdded: Long,
    val bucketId: String,
    val bucketName: String,
    val width: Int,
    val height: Int,
    val mimeType: String,
    val size: Long,
    /**
     * 系统相册「收藏」标记（MediaStore.IS_FAVORITE，API 30+）。vivo/OPPO 等
     * 厂商的「收藏」是跨文件夹的虚拟相册，照片本体仍在原 BUCKET 里，因此必须
     * 单独记录收藏状态才能在 app 相册列表里合成「收藏」入口。默认 false 以兼容
     * 所有旧构造点（系统图库导入、测试夹具）。
     */
    val isFavorite: Boolean = false
) {
    val isProbablyRaw: Boolean
        get() = mimeType.contains("raw", true) || displayName.endsWith(".nef", true) ||
            displayName.endsWith(".nrw", true) || displayName.endsWith(".cr2", true) ||
            displayName.endsWith(".arw", true) || displayName.endsWith(".dng", true)
}

data class Album(
    val id: String,
    val name: String,
    val count: Int
) {
    companion object {
        /**
         * 「收藏」虚拟相册 id。真实 BUCKET_ID 是十六进制数字串，此前缀不会冲突。
         * 该相册不是文件系统文件夹，而是跨文件夹聚合所有 isFavorite=true 的照片。
         */
        const val FAVORITES_ID = "__virtual:favorites"
    }
}
