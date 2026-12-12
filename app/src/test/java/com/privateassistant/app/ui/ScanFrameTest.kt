package com.privateassistant.app.ui

import com.privateassistant.platform.scanner.ScanFilter
import com.privateassistant.platform.scanner.ScanPage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.concurrent.thread

class ScanFrameTest {
    @Test fun removalDuringPreviewDefersWipeUntilReaderExits() {
        val bytes = byteArrayOf(1, 2, 3)
        val frame = ScanFrame(ScanPage(bytes))
        frame.retain()
        frame.release()
        assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
        frame.release()
        assertArrayEquals(ByteArray(3), bytes)
        assertThrows(IllegalStateException::class.java) { frame.retain() }
    }

    @Test fun cancelledSaveKeepsEditableOriginalAndDoubleCloseIsHarmless() {
        val frame = ScanFrame(ScanPage(byteArrayOf(9)))
        val batch = listOf(frame).acquireBatch()
        batch.close()
        batch.close()
        assertEquals(9, frame.page.jpeg.single().toInt())
        frame.release()
        assertEquals(0, frame.page.jpeg.single().toInt())
    }

    @Test fun savePinsPageOrderAndEditsUntilLastOwnerReleases() {
        val first = ScanFrame(ScanPage(byteArrayOf(1)))
        val second = ScanFrame(ScanPage(byteArrayOf(2)))
        second.edit(second.page.copy(quarterTurns = 1, filter = ScanFilter.GRAYSCALE))
        val frames = mutableListOf(second, first)
        val batch = frames.acquireBatch()
        frames.reverse()
        second.edit(second.page.copy(quarterTurns = 2))
        first.release()
        second.release()
        assertEquals(listOf(2, 1), batch.pages.map { it.jpeg.single().toInt() })
        assertEquals(1, batch.pages.first().quarterTurns)
        assertEquals(ScanFilter.GRAYSCALE, batch.pages.first().filter)
        batch.close()
        assertEquals(listOf(0, 0), batch.pages.map { it.jpeg.single().toInt() })
    }

    @Test fun concurrentSaveCancellationAndLockWaitForDecoder() {
        val frame = ScanFrame(ScanPage(byteArrayOf(42)))
        val batch = listOf(frame).acquireBatch()
        frame.retain()
        val cancel = thread { batch.close() }
        frame.release()
        cancel.join()
        assertEquals(42, frame.page.jpeg.single().toInt())
        frame.release()
        assertEquals(0, frame.page.jpeg.single().toInt())
    }
}
