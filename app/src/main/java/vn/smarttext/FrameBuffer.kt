package vn.smarttext

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import java.nio.ByteBuffer

/**
 * Fast, allocation-minimized frame buffer and raw ByteBuffer signature helper.
 *
 * Key optimizations:
 * 1. Signature hashing reads directly from the RGBA ByteBuffer (zero JNI getPixel() calls).
 * 2. Reuses the backing ARGB_8888 Bitmap and crop/scale Bitmaps across frames instead of
 *    allocating ~10 MB per frame.
 * 3. Only copies bytes into a Bitmap when the frame signature actually changes.
 */
class FrameBuffer {
    private var backingBitmap: Bitmap? = null
    private var backingWidth: Int = 0
    private var backingHeight: Int = 0

    // Double-buffered region/scaled bitmaps so we never overwrite a bitmap still in use.
    private var workBitmap: Bitmap? = null
    private var workCanvas: Canvas? = null
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Computes a fast strided signature directly from an RGBA_8888 [ByteBuffer].
     * Much faster than calling Bitmap.getPixel() thousands of times per frame.
     */
    fun computeRegionHash(
        buffer: ByteBuffer,
        imgWidth: Int,
        imgHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rect: PixelRect,
        stepX: Int = 24,
        stepY: Int = 24
    ): Int {
        val minX = rect.left.coerceIn(0, imgWidth)
        val maxX = rect.right.coerceIn(minX, imgWidth)
        val minY = rect.top.coerceIn(0, imgHeight)
        val maxY = rect.bottom.coerceIn(minY, imgHeight)
        if (minX >= maxX || minY >= maxY) return 0

        val sx = stepX.coerceAtLeast(1)
        val sy = stepY.coerceAtLeast(1)
        val limit = buffer.limit()
        var h = 17
        var y = minY
        while (y < maxY) {
            val rowOffset = y * rowStride
            var x = minX
            while (x < maxX) {
                val offset = rowOffset + x * pixelStride
                if (offset + 3 < limit) {
                    h = 31 * h + buffer.getInt(offset)
                }
                x += sx
            }
            y += sy
        }
        return h
    }

    /**
     * Computes a combined signature across all active scan regions (or full screen excluding
     * the top status bar ~6% so clock/battery ticks don't trigger unnecessary OCR).
     */
    fun computeSignature(
        image: Image,
        regions: List<PixelRect>
    ): Int {
        val plane = image.planes[0]
        val buf = plane.buffer
        val w = image.width
        val h = image.height
        val rs = plane.rowStride
        val ps = plane.pixelStride

        var combined = 1
        if (regions.isEmpty()) {
            val fullRect = PixelRect(0, h / 16, w, h)
            val step = maxOf(16, minOf(w, h) / 40)
            combined = 31 * combined + computeRegionHash(buf, w, h, rs, ps, fullRect, step, step)
        } else {
            for (r in regions) {
                val step = maxOf(8, minOf(r.width, r.height) / 28)
                combined = 31 * combined + computeRegionHash(buf, w, h, rs, ps, r, step, step)
            }
        }
        return combined
    }

    /**
     * Copies the raw Image plane into the reusable backing Bitmap.
     * Single-flight caller guarantees ML Kit is NOT currently reading the returned Bitmap.
     */
    fun copyImageToBacking(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedWidth = if (pixelStride > 0) rowStride / pixelStride else image.width
        val height = image.height

        var bmp = backingBitmap
        if (bmp == null || bmp.isRecycled || backingWidth != paddedWidth || backingHeight != height) {
            bmp?.takeIf { !it.isRecycled }?.recycle()
            bmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            backingBitmap = bmp
            backingWidth = paddedWidth
            backingHeight = height
        }
        bmp.copyPixelsFromBuffer(buffer)
        return bmp
    }

    /**
     * Returns a Bitmap representing [cropRect] drawn at [outWidth] x [outHeight].
     * When [cropRect] covers the full screen at 1.0x scale and there is no row padding,
     * returns the backing Bitmap directly with zero extra copy.
     */
    fun prepareOcrBitmap(
        backing: Bitmap,
        imgWidth: Int,
        imgHeight: Int,
        cropRect: PixelRect,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        val isFullUnpadded =
            cropRect.left == 0 &&
                cropRect.top == 0 &&
                cropRect.right == imgWidth &&
                cropRect.bottom == imgHeight &&
                outWidth == imgWidth &&
                outHeight == imgHeight &&
                backing.width == imgWidth &&
                backing.height == imgHeight

        if (isFullUnpadded) return backing

        var target = workBitmap
        if (target == null || target.isRecycled || target.width != outWidth || target.height != outHeight) {
            target?.takeIf { !it.isRecycled }?.recycle()
            target = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            workBitmap = target
            workCanvas = Canvas(target)
        }
        val canvas = workCanvas ?: Canvas(target).also { workCanvas = it }
        srcRect.set(
            cropRect.left.coerceIn(0, backing.width),
            cropRect.top.coerceIn(0, backing.height),
            cropRect.right.coerceIn(0, backing.width),
            cropRect.bottom.coerceIn(0, backing.height)
        )
        dstRect.set(0, 0, outWidth, outHeight)
        val useFilter = outWidth != cropRect.width || outHeight != cropRect.height
        blitPaint.isFilterBitmap = useFilter
        canvas.drawBitmap(backing, srcRect, dstRect, if (useFilter) blitPaint else null)
        return target
    }

    fun release() {
        workCanvas = null
        workBitmap?.takeIf { !it.isRecycled }?.recycle()
        workBitmap = null
        backingBitmap?.takeIf { !it.isRecycled }?.recycle()
        backingBitmap = null
        backingWidth = 0
        backingHeight = 0
    }
}
