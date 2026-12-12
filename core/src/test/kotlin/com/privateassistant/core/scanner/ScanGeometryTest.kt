package com.privateassistant.core.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanGeometryTest {
    private val full = ScanQuad.FULL

    @Test fun nonFiniteOrOutOfFrameCoordinatesAreRejected() {
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.01, 1.01)) {
            rejects { ScanPoint(number, 0.5) }
            rejects { ScanPoint(0.5, number) }
        }
    }

    @Test fun crossedConcaveAndReverseWindingCropsAreRejected() {
        rejects { ScanQuad(full.topLeft, full.bottomRight, full.topRight, full.bottomLeft) }
        rejects { full.copy(bottomRight = ScanPoint(0.25, 0.25)) }
        rejects { ScanQuad(full.topLeft, full.bottomLeft, full.bottomRight, full.topRight) }
    }

    @Test fun coincidentCollinearAndTinyCropsAreRejected() {
        rejects { full.copy(topRight = full.topLeft) }
        rejects { full.copy(topRight = ScanPoint(0.5, 0.0), bottomRight = full.topRight) }
        rejects {
            ScanQuad(ScanPoint(0.49, 0.49), ScanPoint(0.51, 0.49),
                ScanPoint(0.51, 0.51), ScanPoint(0.49, 0.51))
        }
        rejects { full.copy(topRight = ScanPoint(0.0001, 0.0)) }
    }

    @Test fun draggingClampsOnlyTheSelectedCornerAndLeavesPreviousCropIntact() {
        val crop = full.moved(0, ScanPoint(0.1, 0.2))
        assertEquals(ScanPoint(0.1, 0.2), crop.topLeft)
        assertEquals(full.corners.drop(1), crop.corners.drop(1))
        assertEquals(full, crop.moved(0, -2.0, -0.3))
        assertEquals(ScanPoint(0.1, 0.2), crop.topLeft)
    }

    @Test fun invalidDragRetainsTheLastValidShape() {
        assertSame(full, full.moved(0, 1.0, 1.0))
        assertSame(full, full.moved(0, Double.NaN, 0.5))
        assertSame(full, full.moved(0, 0.5, Double.POSITIVE_INFINITY))
        rejects { full.moved(4, 0.2, 0.2) }
    }

    @Test fun skewDistancesUsePhysicalPixelsAndLongerOpposingEdges() {
        val crop = ScanQuad(ScanPoint(0.1, 0.1), ScanPoint(0.9, 0.2),
            ScanPoint(0.8, 0.9), ScanPoint(0.2, 0.8))
        assertEquals(ScanSize(1603, 728), crop.outputSize(2000, 1000))
    }

    @Test fun quarterTurnsSwapRectifiedDimensionsIncludingNegativeAngles() {
        val crop = ScanQuad(ScanPoint(0.25, 0.25), ScanPoint(0.75, 0.25),
            ScanPoint(0.75, 0.75), ScanPoint(0.25, 0.75))
        for (turns in -4..4) {
            assertEquals(if (turns % 2 == 0) ScanSize(800, 600) else ScanSize(600, 800),
                crop.outputSize(1600, 1200, turns))
        }
    }

    @Test fun largeCapturesFitPixelAndEdgeBudgetsWithoutStretching() {
        val output = full.outputSize(6000, 3000)
        assertTrue(output.pixelCount <= 4_000_000)
        assertEquals(2.0, output.width.toDouble() / output.height, 0.003)
        assertEquals(ScanSize(output.height, output.width), full.outputSize(6000, 3000, 1))
        assertEquals(ScanSize(4096, 256), full.outputSize(16000, 1000))
        assertEquals(ScanSize(300, 200), full.outputSize(300, 200))
    }

    @Test fun roundingAndIntegerOverflowCannotEscapeTheBudget() {
        for (dimension in listOf(1, 37, 1_000_000, Int.MAX_VALUE)) {
            for (limit in listOf(1, 101, 4096, Int.MAX_VALUE)) {
                val size = full.outputSize(Int.MAX_VALUE, dimension, maxPixels = limit, maxEdge = 4096)
                assertTrue(size.pixelCount in 1L..limit.toLong())
                assertTrue(size.width <= 4096 && size.height <= 4096)
            }
        }
    }

    @Test fun invalidDimensionsAndAllocationLimitsFailBeforeSizing() {
        rejects { full.outputSize(0, 100) }
        rejects { full.outputSize(100, -1) }
        rejects { full.outputSize(100, 100, maxPixels = 0) }
        rejects { full.outputSize(100, 100, maxEdge = 0) }
        rejects { ScanSize(0, 1) }
    }

    private fun rejects(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }
}
