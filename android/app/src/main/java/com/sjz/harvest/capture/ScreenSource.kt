package com.sjz.harvest.capture

import android.graphics.Bitmap
import com.sjz.harvest.core.model.Geometry
import com.sjz.harvest.core.model.RectI

data class Frame(
    val bitmap: Bitmap,
    val capturedAtMs: Long,
) {
    val width: Int get() = bitmap.width
    val height: Int get() = bitmap.height

    fun crop(region: RectI): Bitmap {
        val safe = Geometry.clamp(region, width, height)
        require(!safe.isEmpty()) { "裁剪区域无效: $region (frame=${width}x${height})" }
        val cropped = Bitmap.createBitmap(bitmap, safe.x, safe.y, safe.w, safe.h)
        // Android 对不可变 Bitmap 全图裁剪会返回原引用，这里返回独立副本避免调用方双重 recycle。
        return if (cropped === bitmap) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: cropped
        } else {
            cropped
        }
    }

    fun recycle() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

interface ScreenSource {
    suspend fun capture(region: RectI? = null): Frame

    fun screenSize(): Pair<Int, Int>

    fun close()
}
