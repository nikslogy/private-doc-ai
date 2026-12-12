package com.privateassistant.platform.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.privateassistant.core.scanner.ScanPoint
import com.privateassistant.core.scanner.ScanQuad
import com.privateassistant.platform.documents.MemoryDocumentParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic camera frames only. Exercises Android's raster pipeline and native PDF decoder in memory. */
@RunWith(AndroidJUnit4::class)
class ScanProcessorInstrumentedTest {
    @Test fun skewedPageFillsTheCropAndRotatesClockwise() = runBlocking {
        val quad = ScanQuad(ScanPoint(.25, .125), ScanPoint(.75, .125),
            ScanPoint(.9375, .875), ScanPoint(.0625, .875))
        val page = jpeg { canvas ->
            canvas.drawColor(Color.BLACK)
            val shape = Path().apply {
                moveTo(80f, 20f)
                lineTo(240f, 20f)
                lineTo(300f, 140f)
                lineTo(20f, 140f)
                close()
            }
            canvas.drawPath(shape, paint(Color.WHITE))
            canvas.clipPath(shape)
            canvas.drawRect(0f, 0f, 320f, 70f, paint(Color.RED))
        }
        ScanProcessor.preview(ScanPage(page, quad = quad, quarterTurns = 1)).inspect { image ->
            assertEquals(134, image.width)
            assertEquals(280, image.height)
            // An axis-aligned bounding box would leave black wedges in the two red corners.
            for (y in listOf(28, 252)) {
                assertNear(Color.RED, image.getPixel(120, y))
                assertNear(Color.WHITE, image.getPixel(13, y))
            }
        }
    }

    @Test fun cameraRotationOverridesExifExactlyOnceAndPreservesMirroring() = runBlocking {
        val frame = quadrants()
        val tagged = tagOrientation(frame, 6)
        val rotated = listOf(Color.GREEN, Color.RED, Color.YELLOW, Color.BLUE)
        for (angle in listOf(null, 90)) {
            ScanProcessor.sourcePreview(tagged, angle).inspect {
                assertEquals(160, it.width)
                assertEquals(320, it.height)
                assertCorners(it, rotated)
            }
        }
        ScanProcessor.sourcePreview(tagged, 0).inspect {
            assertCorners(it, listOf(Color.RED, Color.BLUE, Color.GREEN, Color.YELLOW))
        }
        ScanProcessor.sourcePreview(tagOrientation(frame, 2), 0).inspect {
            assertCorners(it, listOf(Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN))
        }
    }

    @Test fun cropUsesUprightCoordinatesBeforeApplyingUserTurns() = runBlocking {
        val crop = ScanQuad(ScanPoint(0.0, 0.0), ScanPoint(1.0, 0.0),
            ScanPoint(1.0, .5), ScanPoint(0.0, .5))
        val page = ScanPage(quadrants(), rotationDegrees = 90, quad = crop, quarterTurns = -1)
        ScanProcessor.preview(page).inspect {
            assertEquals(160, it.width)
            assertEquals(160, it.height)
            assertCorners(it, listOf(Color.RED, Color.RED, Color.GREEN, Color.GREEN))
        }
    }

    @Test fun grayscaleAndBlackWhiteProduceDifferentRealPixels() = runBlocking {
        val page = ScanPage(quadrants())
        ScanProcessor.preview(page.copy(filter = ScanFilter.GRAYSCALE)).inspect {
            val pixel = it.getPixel(80, 40)
            assertTrue(Color.red(pixel) in 10..245)
            assertTrue(abs(Color.red(pixel) - Color.green(pixel)) <= 1)
            assertTrue(abs(Color.green(pixel) - Color.blue(pixel)) <= 1)
        }
        ScanProcessor.preview(page.copy(filter = ScanFilter.BLACK_WHITE)).inspect {
            assertEquals(Color.BLACK, it.getPixel(240, 40))
            assertEquals(Color.WHITE, it.getPixel(240, 120))
        }
    }

    @Test fun pdfRendersEditedPagesInChosenOrderAndFlagsBothForOcr() = runBlocking {
        val frame = jpeg { canvas ->
            canvas.drawColor(Color.WHITE)
            canvas.drawRect(0f, 0f, 160f, 160f, paint(Color.BLACK))
        }
        val left = ScanQuad(ScanPoint(0.0, 0.0), ScanPoint(.5, 0.0),
            ScanPoint(.5, 1.0), ScanPoint(0.0, 1.0))
        val right = ScanQuad(ScanPoint(.5, 0.0), ScanPoint(1.0, 0.0),
            ScanPoint(1.0, 1.0), ScanPoint(.5, 1.0))
        val bytes = ScanProcessor.createPdf(listOf(ScanPage(frame, quad = right), ScanPage(frame, quad = left)))
        try {
            val parser = MemoryDocumentParser()
            val parsed = parser.parse("application/pdf", bytes)
            assertEquals(2, parsed.pageCount)
            assertEquals(setOf(1, 2), parsed.pagesRequiringOcr)
            listOf(Color.WHITE, Color.BLACK).forEachIndexed { index, expected ->
                parser.withRenderedPdfPage(bytes, index + 1, longestEdge = 512) { bitmap ->
                    assertNear(expected, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
                }
            }
        } finally { bytes.fill(0) }
    }

    @Test fun previewIsBoundedAndAllProcessingLeavesCaptureBytesUntouched() = runBlocking {
        val frame = quadrants()
        val original = frame.copyOf()
        val page = ScanPage(frame, quarterTurns = 1)
        ScanProcessor.preview(page, maxEdge = 100).inspect {
            assertEquals(50, it.width)
            assertEquals(100, it.height)
        }
        val pdf = ScanProcessor.createPdf(listOf(page))
        assertTrue(pdf.size in 1..ScanProcessor.MAX_PDF_BYTES)
        pdf.fill(0)
        assertArrayEquals(original, frame)
    }

    @Test fun malformedFramesAndOutOfBudgetBatchesNeverProducePartialPdfs() = runBlocking {
        val valid = ScanPage(quadrants())
        rejects(ScanException.Reason.INVALID_INPUT, listOf(valid, ScanPage(valid.jpeg.copyOf(valid.jpeg.size - 2))))
        rejects(ScanException.Reason.INVALID_INPUT, listOf(valid.copy(rotationDegrees = 45)))
        rejects(ScanException.Reason.INPUT_LIMIT, emptyList())
        rejects(ScanException.Reason.INPUT_LIMIT, List(ScanProcessor.MAX_PAGES + 1) { valid })
        // Reuse a single buffer to test the aggregate limit without allocating a full batch.
        val repeated = ScanPage(ByteArray(ScanProcessor.MAX_INPUT_BYTES / ScanProcessor.MAX_PAGES + 1))
        rejects(ScanException.Reason.INPUT_LIMIT, List(ScanProcessor.MAX_PAGES) { repeated })
    }

    @Test fun revocationDuringProcessingDoesNotReturnPartialBytesOrHoldTheGate() = runBlocking {
        val page = ScanPage(quadrants(), filter = ScanFilter.BLACK_WHITE)
        var checks = 0
        try {
            ScanProcessor.createPdf(listOf(page, page), cancelled = { ++checks >= 5 })
            fail("A revoked scan must not publish any output")
        } catch (_: CancellationException) {
            assertTrue(checks >= 5)
        }
        ScanProcessor.preview(page).inspect { assertTrue(it.width > 0) }
    }

    private suspend fun rejects(reason: ScanException.Reason, pages: List<ScanPage>) {
        try {
            ScanProcessor.createPdf(pages)
            fail("Invalid scan batch was accepted")
        } catch (failure: ScanException) {
            assertEquals(reason, failure.reason)
        }
    }

    private fun Bitmap.inspect(block: (Bitmap) -> Unit) {
        try { block(this) } finally { recycle() }
    }

    private fun paint(value: Int) = Paint().apply { color = value }

    private fun jpeg(draw: (Canvas) -> Unit): ByteArray {
        val image = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        return try {
            draw(Canvas(image))
            val output = ByteArrayOutputStream()
            check(image.compress(Bitmap.CompressFormat.JPEG, 100, output))
            output.toByteArray()
        } finally { image.recycle() }
    }

    private fun quadrants() = jpeg { canvas ->
        canvas.drawRect(0f, 0f, 160f, 80f, paint(Color.RED))
        canvas.drawRect(160f, 0f, 320f, 80f, paint(Color.BLUE))
        canvas.drawRect(0f, 80f, 160f, 160f, paint(Color.GREEN))
        canvas.drawRect(160f, 80f, 320f, 160f, paint(Color.YELLOW))
    }

    private fun tagOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        val payload = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .put("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
            .put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
            .putShort(1).putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0).putInt(0).array()
        return jpeg.copyOfRange(0, 2) + byteArrayOf(0xff.toByte(), 0xe1.toByte(), 0, 34) +
            payload + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun assertCorners(bitmap: Bitmap, expected: List<Int>) {
        expected.forEachIndexed { index, color ->
            val x = if (index % 2 == 0) bitmap.width / 4 else bitmap.width * 3 / 4
            val y = if (index < 2) bitmap.height / 4 else bitmap.height * 3 / 4
            assertNear(color, bitmap.getPixel(x, y))
        }
    }

    private fun assertNear(expected: Int, actual: Int) {
        for (shift in listOf(0, 8, 16)) {
            assertTrue("Expected RGB $expected but saw $actual",
                abs(((expected shr shift) and 255) - ((actual shr shift) and 255)) < 40)
        }
    }
}
