package com.privateassistant.core.scanner

import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Position in the upright captured image, after applying camera rotation. */
data class ScanPoint(val x: Double, val y: Double) {
    init { require(x.isFinite() && y.isFinite() && x in 0.0..1.0 && y in 0.0..1.0) }
}

data class ScanQuad(
    val topLeft: ScanPoint,
    val topRight: ScanPoint,
    val bottomRight: ScanPoint,
    val bottomLeft: ScanPoint,
) {
    val corners: List<ScanPoint> get() = listOf(topLeft, topRight, bottomRight, bottomLeft)

    init {
        val points = corners
        var twiceArea = 0.0
        for (index in points.indices) {
            val a = points[index]
            val b = points[(index + 1) % points.size]
            val c = points[(index + 2) % points.size]
            require(hypot(b.x - a.x, b.y - a.y) >= MIN_EDGE)
            // Positive winding is clockwise in downward-positive image Y.
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            require(cross > MIN_CROSS) { "Scan corners must form an ordered convex page" }
            twiceArea += a.x * b.y - a.y * b.x
        }
        require(twiceArea >= 2.0 * MIN_AREA) { "Scan crop is too small" }
    }

    /** Clamp a drag and retain the previous crop if the new shape is invalid. */
    fun moved(corner: Int, x: Double, y: Double): ScanQuad {
        require(corner in 0..3)
        if (!x.isFinite() || !y.isFinite()) return this
        val points = corners.toMutableList()
        points[corner] = ScanPoint(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0))
        return try {
            ScanQuad(points[0], points[1], points[2], points[3])
        } catch (_: IllegalArgumentException) {
            this
        }
    }

    fun moved(corner: Int, point: ScanPoint): ScanQuad = moved(corner, point.x, point.y)

    /**
     * Estimate the rectified aspect ratio from opposing edge lengths in source pixels.
     * User quarter turns happen after perspective correction.
     */
    fun outputSize(
        sourceWidth: Int,
        sourceHeight: Int,
        quarterTurns: Int = 0,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
        maxEdge: Int = DEFAULT_MAX_EDGE,
    ): ScanSize {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(maxPixels > 0 && maxEdge > 0)
        fun distance(a: ScanPoint, b: ScanPoint): Double = hypot(
            a.x * sourceWidth - b.x * sourceWidth,
            a.y * sourceHeight - b.y * sourceHeight,
        )
        val cropWidth = max(distance(topLeft, topRight), distance(bottomLeft, bottomRight))
        val cropHeight = max(distance(topLeft, bottomLeft), distance(topRight, bottomRight))
        val scale = minOf(1.0, maxEdge / max(cropWidth, cropHeight),
            sqrt(maxPixels / (cropWidth * cropHeight)))
        var width = floor(cropWidth * scale).toInt().coerceIn(1, maxEdge)
        var height = floor(cropHeight * scale).toInt().coerceIn(1, maxEdge)
        // Rounding a sub-pixel short edge up to one must not exceed the pixel budget.
        if (width.toLong() * height > maxPixels.toLong()) {
            if (width >= height) width = min(width, maxPixels / height).coerceAtLeast(1)
            else height = min(height, maxPixels / width).coerceAtLeast(1)
        }
        check(width.toLong() * height <= maxPixels.toLong())
        return if (quarterTurns % 2 == 0) ScanSize(width, height) else ScanSize(height, width)
    }

    companion object {
        const val DEFAULT_MAX_PIXELS = 4_000_000
        const val DEFAULT_MAX_EDGE = 4096
        private const val MIN_AREA = 0.005
        private const val MIN_EDGE = 0.01
        private const val MIN_CROSS = 0.000001
        val FULL = ScanQuad(ScanPoint(0.0, 0.0), ScanPoint(1.0, 0.0),
            ScanPoint(1.0, 1.0), ScanPoint(0.0, 1.0))
    }
}

data class ScanSize(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }
    val pixelCount: Long get() = width.toLong() * height
}
