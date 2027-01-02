package vn.smarttext

import kotlin.math.roundToInt

/**
 * Normalized scan region in [0f, 1f] coordinates so saved regions remain valid
 * across screen resolution and orientation changes.
 */
data class ScanRegion(
    val id: String,
    val name: String,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
    val enabled: Boolean = true
) {
    fun normalized(): ScanRegion {
        val l = left.coerceIn(0f, 0.98f)
        val t = top.coerceIn(0f, 0.98f)
        val r = right.coerceIn(l + 0.02f, 1f)
        val b = bottom.coerceIn(t + 0.02f, 1f)
        return copy(left = l, top = t, right = r, bottom = b)
    }

    fun isFullScreen(): Boolean =
        left <= 0.005f && top <= 0.005f && right >= 0.995f && bottom >= 0.995f
}

/** Integer rectangle in physical screen pixels [left, top, right, bottom). */
data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isValid: Boolean get() = width > 0 && height > 0
}

/**
 * Maps coordinates between an OCR input bitmap (possibly cropped to a region
 * and/or downscaled for ultra-fast OCR) and physical screen coordinates.
 */
data class CoordinateMapper(
    val screenWidth: Int,
    val screenHeight: Int,
    val cropRect: PixelRect = PixelRect(0, 0, screenWidth, screenHeight),
    val ocrWidth: Int = cropRect.width,
    val ocrHeight: Int = cropRect.height
) {
    private val scaleX: Double =
        if (ocrWidth > 0 && cropRect.width > 0) cropRect.width.toDouble() / ocrWidth.toDouble() else 1.0
    private val scaleY: Double =
        if (ocrHeight > 0 && cropRect.height > 0) cropRect.height.toDouble() / ocrHeight.toDouble() else 1.0

    fun toScreenX(ocrX: Int): Int {
        val raw = cropRect.left + ocrX * scaleX
        return raw.roundToInt().coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
    }

    fun toScreenY(ocrY: Int): Int {
        val raw = cropRect.top + ocrY * scaleY
        return raw.roundToInt().coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
    }

    fun toScreenRect(left: Int, top: Int, right: Int, bottom: Int): PixelRect {
        val sl = (cropRect.left + left * scaleX).roundToInt().coerceIn(0, screenWidth)
        val st = (cropRect.top + top * scaleY).roundToInt().coerceIn(0, screenHeight)
        val sr = (cropRect.left + right * scaleX).roundToInt().coerceIn(sl, screenWidth)
        val sb = (cropRect.top + bottom * scaleY).roundToInt().coerceIn(st, screenHeight)
        return PixelRect(sl, st, sr, sb)
    }

    fun mapWord(word: Word): Word {
        val rect = toScreenRect(word.l, word.t, word.r, word.b)
        return word.copy(l = rect.left, t = rect.top, r = rect.right, b = rect.bottom)
    }

    fun isValidScreenRect(rect: PixelRect): Boolean {
        return rect.isValid &&
            rect.left >= 0 &&
            rect.top >= 0 &&
            rect.right <= screenWidth &&
            rect.bottom <= screenHeight &&
            rect.centerX in 0 until screenWidth &&
            rect.centerY in 0 until screenHeight
    }

    companion object {
        fun computeCropRect(
            region: ScanRegion,
            screenWidth: Int,
            screenHeight: Int
        ): PixelRect {
            val safeW = screenWidth.coerceAtLeast(1)
            val safeH = screenHeight.coerceAtLeast(1)
            val n = region.normalized()
            val l = (n.left * safeW).roundToInt().coerceIn(0, safeW - 1)
            val t = (n.top * safeH).roundToInt().coerceIn(0, safeH - 1)
            val r = (n.right * safeW).roundToInt().coerceIn(l + 1, safeW)
            val b = (n.bottom * safeH).roundToInt().coerceIn(t + 1, safeH)
            return PixelRect(l, t, r, b)
        }

        fun computeScaledSize(
            srcWidth: Int,
            srcHeight: Int,
            scale: Float,
            minDimension: Int = 320
        ): Pair<Int, Int> {
            val clampedScale = scale.coerceIn(0.4f, 1.0f)
            if (clampedScale >= 0.995f || srcWidth <= 0 || srcHeight <= 0) {
                return srcWidth to srcHeight
            }
            val targetW = (srcWidth * clampedScale).roundToInt()
            val targetH = (srcHeight * clampedScale).roundToInt()
            val smallest = minOf(targetW, targetH)
            if (smallest < minDimension && minOf(srcWidth, srcHeight) >= minDimension) {
                val factor = minDimension.toDouble() / minOf(srcWidth, srcHeight).toDouble()
                return (srcWidth * factor).roundToInt().coerceAtLeast(1) to
                    (srcHeight * factor).roundToInt().coerceAtLeast(1)
            }
            return targetW.coerceAtLeast(1) to targetH.coerceAtLeast(1)
        }
    }
}
