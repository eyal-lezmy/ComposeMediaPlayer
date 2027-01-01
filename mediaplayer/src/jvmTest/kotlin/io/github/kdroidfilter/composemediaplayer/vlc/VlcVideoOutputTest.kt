package io.github.kdroidfilter.composemediaplayer.vlc

import com.sun.jna.Pointer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VlcVideoOutputTest {
    @Test
    fun planesMeetTheLockAlignmentContractEvenWithTheSubtitleMargin() {
        for (planar in listOf(false, true)) {
            val pool = VlcVideoOutput.Pool(642, 362, planar)
            for (picture in pool.frames) {
                val planes = picture.planes
                assertEquals(if (planar) 3 else 1, planes.size)
                planes.forEachIndexed { index, plane ->
                    val divisor = if (index == 0) 1 else 2
                    assertEquals(642 / divisor, plane.bitmap.width)
                    assertEquals(362 / divisor, plane.bitmap.height)
                    assertEquals(0L, Pointer.nativeValue(plane.address) % 32)
                    assertEquals(0, plane.bitmap.rowBytes % 32)
                    assertEquals(0, plane.lines % 32)
                    assertTrue(plane.lines >= plane.bitmap.height)
                }
            }
        }
    }

    @Test
    fun slowMainThreadKeepsThePublishedFrameAndGetsTheLatestCompletePicture() {
        val pool = VlcVideoOutput.Pool(32, 32, false)
        val visible = pool.writable()
        assertTrue(pool.offer(visible))
        assertSame(visible, pool.publish())
        var pending = pool.writable()
        assertTrue(pool.offer(pending))
        repeat(100) {
            val fresh = pool.writable()
            assertNotSame(visible, fresh)
            assertNotSame(pending, fresh)
            assertFalse(pool.offer(fresh))
            pending = fresh
        }
        assertSame(pending, pool.publish())
        assertNotSame(pending, pool.writable())
    }

    @Test
    fun aRetiredPoolFreesEverythingButThePicturesStillInUse() {
        val pool = VlcVideoOutput.Pool(32, 32, true)
        val visible = pool.writable()
        pool.offer(visible)
        pool.publish()
        val pending = pool.writable()
        pool.offer(pending)

        pool.retire()

        for (frame in pool.frames) {
            val kept = frame === visible || frame === pending
            frame.planes.forEach { assertEquals(!kept, it.bitmap.isNull, "kept=$kept") }
        }
        // Main had not run yet when the stream ended: it still publishes a picture with its pixels.
        assertSame(pending, pool.publish())
    }
}
