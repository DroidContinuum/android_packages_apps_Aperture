// SPDX-License-Identifier: Apache-2.0
package org.lineageos.aperture

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Local person segmentation for a separate, clearly labelled portrait copy. */
internal object Portrait {
    // Bound the working set on low-memory devices, including remosaic inputs.
    private const val MAX_PIXELS = 8_000_000.0

    private fun mask(context: Context, src: Bitmap): Bitmap? {
        val options = ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("selfie_segmenter.tflite").build())
            .setOutputCategoryMask(false)
            .setOutputConfidenceMasks(true)
            .build()
        val scale = 512f / maxOf(src.width, src.height)
        val preview = Bitmap.createScaledBitmap(src, (src.width * scale).roundToInt(),
            (src.height * scale).roundToInt(), true)
        // MPImage owns its bitmap and releases it on close.
        val input = if (preview === src) src.copy(Bitmap.Config.ARGB_8888, false) else preview
        ImageSegmenter.createFromOptions(context, options).use { segmenter ->
            BitmapImageBuilder(input).build().use { image ->
                segmenter.segment(image).confidenceMasks().get().single().use { mask ->
                    val values = ByteBufferExtractor.extract(mask)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer()
                    var foreground = 0
                    var background = 0
                    val alpha = IntArray(mask.width * mask.height) {
                        val p = values.get()
                        if (p > 0.8f) foreground++
                        if (p < 0.2f) background++
                        val weight = ((p - 0.15f) / 0.7f).coerceIn(0f, 1f)
                        Color.argb((255 * weight).roundToInt(), 0, 0, 0)
                    }
                    // Avoid producing a blurred duplicate for empty or uncertain scenes.
                    if (minOf(foreground, background) < alpha.size / 50) return null
                    return Bitmap.createBitmap(alpha, mask.width, mask.height, Bitmap.Config.ARGB_8888)
                }
            }
        }
    }

    internal fun render(context: Context, src: Bitmap): Bitmap? {
        val alpha = mask(context, src) ?: return null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        // Downsample in steps so that small high-contrast edges are averaged.
        var small = Bitmap.createScaledBitmap(src, alpha.width, alpha.height, true)
        while (maxOf(small.width, small.height) > 96) {
            val next = Bitmap.createScaledBitmap(small, maxOf(1, small.width / 2),
                maxOf(1, small.height / 2), true)
            if (small !== src) small.recycle()
            small = next
        }
        val output = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val bounds = Rect(0, 0, src.width, src.height)
        Canvas(output).apply {
            drawBitmap(alpha, null, bounds, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            drawBitmap(src, null, bounds, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OVER)
            drawBitmap(small, null, bounds, paint)
        }
        alpha.recycle()
        if (small !== src) small.recycle()
        return output
    }

    fun saveCopy(context: Context, original: Uri): Uri? {
        val resolver = context.contentResolver
        val source = ImageDecoder.createSource(resolver, original)
        val src = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val scale = sqrt(MAX_PIXELS / w / h)
            if (scale < 1) decoder.setTargetSize((w * scale).toInt(), (h * scale).toInt())
        }
        val result = try { render(context, src) } finally { src.recycle() } ?: return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Portrait_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(result.compress(Bitmap.CompressFormat.JPEG, 95, it))
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } finally {
            result.recycle()
        }
    }
}
