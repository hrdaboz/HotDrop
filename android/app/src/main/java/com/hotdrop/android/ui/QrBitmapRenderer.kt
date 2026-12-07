package com.hotdrop.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.hotdrop.android.core.QrCodeEncoder

/**
 * Renders a pure-Kotlin QrCodeEncoder.QrMatrix into a crisp high-contrast Bitmap with quiet zone.
 */
object QrBitmapRenderer {

    fun render(content: String, targetPixels: Int = 640): Bitmap {
        val matrix = QrCodeEncoder.encode(content)
        val quiet = 4
        val totalModules = matrix.size + quiet * 2
        val scale = maxOf(4, targetPixels / totalModules)
        val imgSize = totalModules * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }

        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (!matrix.get(mx, my)) continue
                val startX = (mx + quiet) * scale
                val startY = (my + quiet) * scale
                for (dy in 0 until scale) {
                    val rowOffset = (startY + dy) * imgSize + startX
                    for (dx in 0 until scale) {
                        pixels[rowOffset + dx] = 0xFF0F172A.toInt()
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888)
    }
}
