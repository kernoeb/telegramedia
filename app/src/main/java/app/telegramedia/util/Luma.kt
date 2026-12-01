package app.telegramedia.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** Mean brightness from 0 to 255, sampled on a tiny copy of the image. */
fun averageLuma(image: Bitmap): Float {
    val small = Bitmap.createScaledBitmap(image, 16, 9, true)
    val pixels = IntArray(16 * 9)
    small.getPixels(pixels, 0, 16, 0, 0, 16, 9)
    if (small !== image) small.recycle()
    return pixels.map { p ->
        0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
    }.average().toFloat()
}

/** Mean brightness of the image file at [path], or null if it can't be decoded. Blocking. */
fun averageLuma(path: String): Float? {
    val image = BitmapFactory.decodeFile(path) ?: return null
    return averageLuma(image).also { image.recycle() }
}
