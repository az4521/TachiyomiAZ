package eu.kanade.tachiyomi.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import tachiyomi.decoder.ImageDecoder as TachiDecoder

/**
 * Decodes images with the app's own image decoder, for formats Android can't decode on every
 * version (AVIF, JPEG XL, HEIF).
 */
@Suppress("Unused")
object ImageDecoder {

    /**
     * Decode an image, or the first frame of an animated one. Blocking; safe to call from
     * several threads.
     *
     * @since tachiyomix 1.7
     * @param stream the encoded image, read to the end. The caller closes it.
     * @return a new sRGB [Bitmap.Config.ARGB_8888] bitmap, recycled by the caller.
     * @throws java.io.IOException if the image can't be decoded.
     */
    fun decode(stream: InputStream): Bitmap {
        val bytes = stream.readBytes()

        val decoded = decodeWithTachiyomi(bytes)
            ?: BitmapFactory.decodeStream(ByteArrayInputStream(bytes))
            ?: throw IOException("Failed to decode image")

        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded

        val converted = decoded.copy(Bitmap.Config.ARGB_8888, false)
        decoded.recycle()
        return converted ?: throw IOException("Failed to decode image")
    }

    private fun decodeWithTachiyomi(bytes: ByteArray): Bitmap? {
        return try {
            val decoder = TachiDecoder.newInstance(ByteArrayInputStream(bytes)) ?: return null
            try {
                if (decoder.width == 0 || decoder.height == 0) {
                    null
                } else {
                    decoder.decode(rgb565 = false)
                }
            } finally {
                decoder.recycle()
            }
        } catch (e: Exception) {
            null
        }
    }
}
