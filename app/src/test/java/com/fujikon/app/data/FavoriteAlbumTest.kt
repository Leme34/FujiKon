package com.fujikon.app.data

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * vivo/OPPO 等厂商的「收藏」是跨文件夹的虚拟相册：照片本体仍在原 BUCKET，
 * 仅靠 MediaStore.IS_FAVORITE 标记。本测试锁住：相册列表能合成「收藏」入口，
 * 且收藏照片同时保留在原文件夹相册（多归属），无收藏时不出现该入口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FavoriteAlbumTest {

    private lateinit var repo: PhotoRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        repo = PhotoRepository(context)
    }

    private fun photo(
        id: Long,
        bucket: String,
        bucketName: String,
        favorite: Boolean = false
    ) = PhotoItem(
        id = id,
        uri = Uri.parse("content://media/external/images/media/$id"),
        displayName = "IMG_$id.jpg",
        dateTaken = id,
        dateAdded = id,
        bucketId = bucket,
        bucketName = bucketName,
        width = 4000,
        height = 3000,
        mimeType = "image/jpeg",
        size = 2_000_000L,
        isFavorite = favorite
    )

    @Test
    fun favoriteFlagDefaultsFalseForExistingConstructors() {
        // 兼容所有旧构造点：不传 isFavorite 时应为 false，不产生收藏入口。
        val p = photo(id = 1, bucket = "camera", bucketName = "相机")
        assertFalse(p.isFavorite)
        val albums = repo.albums(listOf(p))
        assertTrue(albums.none { it.id == Album.FAVORITES_ID })
    }

    @Test
    fun albumsSynthesizesFavoritesEntry() {
        // 两张收藏分别来自不同文件夹：仍应聚合成一个「收藏」相册，count=2。
        val photos = listOf(
            photo(id = 1, bucket = "camera", bucketName = "相机", favorite = true),
            photo(id = 2, bucket = "download", bucketName = "下载", favorite = true),
            photo(id = 3, bucket = "camera", bucketName = "相机", favorite = false)
        )
        val albums = repo.albums(photos)

        val favorites = albums.firstOrNull { it.id == Album.FAVORITES_ID }
        assertTrue("应合成收藏虚拟相册", favorites != null)
        assertEquals("收藏", favorites!!.name)
        assertEquals(2, favorites.count)
        // 收藏入口排在最前，便于用户第一眼看到（与系统相册一致）。
        assertEquals(Album.FAVORITES_ID, albums.first().id)
    }

    @Test
    fun favoritePhotosRemainInTheirFolderAlbums() {
        // 多归属：收藏照片仍出现在原文件夹相册里，不是被「移动」出去。
        val photos = listOf(
            photo(id = 1, bucket = "camera", bucketName = "相机", favorite = true),
            photo(id = 2, bucket = "camera", bucketName = "相机", favorite = false)
        )
        val albums = repo.albums(photos)

        val camera = albums.first { it.id == "camera" }
        assertEquals("相机文件夹应仍含两张（含收藏那张）", 2, camera.count)
        assertEquals(1, albums.first { it.id == Album.FAVORITES_ID }.count)
    }

    @Test
    fun noFavoritesMeansNoVirtualAlbum() {
        val photos = listOf(
            photo(id = 1, bucket = "camera", bucketName = "相机"),
            photo(id = 2, bucket = "screenshots", bucketName = "截图")
        )
        val albums = repo.albums(photos)
        assertEquals(2, albums.size)
        assertTrue(albums.none { it.id == Album.FAVORITES_ID })
    }

    @Test
    fun favoriteIdCannotCollideWithBucketId() {
        // 真实 BUCKET_ID 是十六进制数字串，虚拟 id 带前缀不会冲突。
        assertFalse(Album.FAVORITES_ID.matches(Regex("[0-9a-fA-F]+")))
        assertTrue(Album.FAVORITES_ID.contains(":"))
    }
}
