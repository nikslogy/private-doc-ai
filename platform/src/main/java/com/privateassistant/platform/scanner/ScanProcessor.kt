package com.privateassistant.platform.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.privateassistant.core.scanner.ScanQuad
import com.privateassistant.core.tools.JpegPdfWriter
import com.privateassistant.platform.documents.DocumentParseException
import com.privateassistant.platform.documents.HeavyWorkGate
import com.privateassistant.platform.documents.MemoryImageDecoder
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class ScanFilter { COLOR, GRAYSCALE, BLACK_WHITE }

/** Caller-owned capture in memory. The crop is in upright coordinates before manual turns. */
data class ScanPage(
    val jpeg: ByteArray,
    val rotationDegrees: Int? = null,
    val quad: ScanQuad = ScanQuad.FULL,
    val quarterTurns: Int = 0,
    val filter: ScanFilter = ScanFilter.COLOR,
) {
    override fun toString() = "ScanPage"
}

class ScanException(val reason: Reason) : Exception(reason.name) {
    enum class Reason { INVALID_INPUT, INPUT_LIMIT, OUTPUT_LIMIT }
}

object ScanProcessor {
    const val MAX_PAGES = 12
    const val MAX_INPUT_BYTES = 32 * 1024 * 1024
    const val MAX_JPEG_BYTES = 25 * 1024 * 1024
    const val MAX_PDF_BYTES = 25 * 1024 * 1024
    const val MAX_WORKING_PIXELS = ScanQuad.DEFAULT_MAX_PIXELS
    private const val MAX_EDGE = ScanQuad.DEFAULT_MAX_EDGE
    private const val PDF_RESERVED_BYTES = 32 * 1024

    suspend fun sourcePreview(jpeg: ByteArray, rotationDegrees: Int? = null, maxEdge: Int = 1200,
        cancelled: () -> Boolean = { false }): Bitmap =
        preview(ScanPage(jpeg, rotationDegrees), maxEdge, cancelled)

    /** Returned bitmap belongs to the caller. Recycle if cancellation prevents delivery. */
    suspend fun preview(page: ScanPage, maxEdge: Int = 1200, cancelled: () -> Boolean = { false }): Bitmap {
        require(maxEdge in 1..MAX_EDGE)
        var pending: Bitmap? = null
        try {
            val result = worker(cancelled) { check ->
                validatePages(listOf(page))
                render(page, maxEdge, check).also { pending = it }
            }
            pending = null
            return result
        } finally { pending?.recycle() }
    }

    /** Compress one page at a time, and never return a partial PDF on failure or cancellation. */
    suspend fun createPdf(pages: List<ScanPage>, cancelled: () -> Boolean = { false }): ByteArray {
        if (pages.size !in 1..MAX_PAGES) throw ScanException(ScanException.Reason.INPUT_LIMIT)
        val snapshot = pages.toList()
        var pending: ByteArray? = null
        try {
            val result = worker(cancelled) { check ->
                validatePages(snapshot)
                val pdfPages = ArrayList<JpegPdfWriter.Page>()
                try {
                    var remaining = MAX_PDF_BYTES - PDF_RESERVED_BYTES
                    for (page in snapshot) {
                        check()
                        val output = render(page, MAX_EDGE, check)
                        val stream = LimitedBytes(remaining)
                        try {
                            check()
                            val compressed = output.compress(Bitmap.CompressFormat.JPEG, 88, stream)
                            if (stream.overflow) throw ScanException(ScanException.Reason.OUTPUT_LIMIT)
                            if (!compressed) throw ScanException(ScanException.Reason.INVALID_INPUT)
                            check()
                            val jpeg = stream.toByteArray()
                            remaining -= jpeg.size
                            pdfPages += JpegPdfWriter.a4Fit(jpeg, output.width, output.height)
                        } finally {
                            stream.clear()
                            output.recycle()
                        }
                    }
                    check()
                    JpegPdfWriter.write(pdfPages).also {
                        pending = it
                        if (it.size > MAX_PDF_BYTES) throw ScanException(ScanException.Reason.OUTPUT_LIMIT)
                        check()
                    }
                } finally {
                    pdfPages.forEach { it.jpeg.fill(0) }
                }
            }
            pending = null
            return result
        } finally { pending?.fill(0) }
    }

    private fun validatePages(pages: List<ScanPage>) {
        var total = 0L
        for (page in pages) {
            if (page.jpeg.isEmpty() || (page.rotationDegrees != null && page.rotationDegrees !in setOf(0, 90, 180, 270))) {
                throw ScanException(ScanException.Reason.INVALID_INPUT)
            }
            total += page.jpeg.size
            if (page.jpeg.size > MAX_JPEG_BYTES || total > MAX_INPUT_BYTES) {
                throw ScanException(ScanException.Reason.INPUT_LIMIT)
            }
        }
    }

    private fun render(page: ScanPage, maxEdge: Int, check: () -> Unit): Bitmap =
        MemoryImageDecoder.withDecodedImage(page.jpeg, "image/jpeg", page.rotationDegrees) { source, _ ->
            check()
            val turns = Math.floorMod(page.quarterTurns, 4)
            val size = page.quad.outputSize(source.width, source.height, turns, MAX_WORKING_PIXELS, maxEdge)
            val width = size.width.toFloat()
            val height = size.height.toFloat()
            val corners = floatArrayOf(0f, 0f, width, 0f, width, height, 0f, height)
            val target = FloatArray(8) { corners[(it + 2 * turns) % 8] }
            val original = FloatArray(8)
            page.quad.corners.forEachIndexed { index, point ->
                original[index * 2] = (point.x * source.width).toFloat()
                original[index * 2 + 1] = (point.y * source.height).toFloat()
            }
            val matrix = Matrix()
            if (!matrix.setPolyToPoly(original, 0, target, 0, 4)) throw ScanException(ScanException.Reason.INVALID_INPUT)
            val output = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                if (page.filter == ScanFilter.GRAYSCALE) {
                    paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                }
                Canvas(output).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(source, matrix, paint)
                }
                check()
                if (page.filter == ScanFilter.BLACK_WHITE) threshold(output, check)
                output
            } catch (failure: Throwable) {
                output.recycle()
                throw failure
            }
        }

    private fun threshold(bitmap: Bitmap, check: () -> Unit) {
        val row = IntArray(bitmap.width)
        try {
            for (y in 0 until bitmap.height) {
                if (y % 16 == 0) check()
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (x in row.indices) {
                    val pixel = row[x]
                    val luminance = (77 * Color.red(pixel) + 150 * Color.green(pixel) + 29 * Color.blue(pixel)) shr 8
                    row[x] = if (luminance < 160) Color.BLACK else Color.WHITE
                }
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
        } finally { row.fill(0) }
    }

    private suspend fun <T> worker(cancelled: () -> Boolean, block: (() -> Unit) -> T): T =
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            val check: () -> Unit = {
                context.ensureActive()
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("Scan revoked")
            }
            try {
                check()
                HeavyWorkGate.run { check(); block(check) }
            } catch (failure: CancellationException) { throw failure }
            catch (failure: ScanException) { throw failure }
            catch (_: DocumentParseException) { throw ScanException(ScanException.Reason.INVALID_INPUT) }
            catch (_: IllegalArgumentException) { throw ScanException(ScanException.Reason.INVALID_INPUT) }
            catch (_: OutOfMemoryError) { throw ScanException(ScanException.Reason.INPUT_LIMIT) }
        }

    // Do not throw through the native Bitmap encoder. Discard overflow and reject its result.
    private class LimitedBytes(private val limit: Int) : ByteArrayOutputStream(minOf(limit, 64 * 1024)) {
        var overflow = false
            private set
        override fun write(value: Int) {
            if (count >= limit) overflow = true
            if (!overflow) super.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > limit - count) overflow = true
            if (!overflow) super.write(bytes, offset, length)
        }
        fun clear() { buf.fill(0); reset() }
    }
}
