package jeeptrack.driver

import org.junit.Assert.assertEquals
import org.junit.Test

class ReportBuilderTest {
    private fun build(speed: Float = 5f, bearing: Float = 90f, acc: Float = 5f) =
        buildReport(202, 7L, 1_794_000_000L, 13.7633, 121.065, speed, bearing, acc)

    @Test
    fun `converts to wire units`() {
        val r = build()
        assertEquals(1, r.version)
        assertEquals(202, r.jeepId)
        assertEquals(7L, r.seq)
        assertEquals(1_794_000_000L, r.ts)
        assertEquals(137633000, r.latE7)
        assertEquals(1210650000, r.lonE7)
        assertEquals(500, r.speedCms)
        assertEquals(9000, r.headingCdeg)
        assertEquals(50, r.accuracyDm)
        assertEquals(0, r.flags)
    }

    @Test
    fun `bearing wraps into 0 to 35999`() {
        assertEquals(27000, build(bearing = -90f).headingCdeg)
        assertEquals(0, build(bearing = 360f).headingCdeg)
    }

    @Test
    fun `speed and accuracy are clamped to u16`() {
        assertEquals(65535, build(speed = 1000f).speedCms)
        assertEquals(0, build(speed = -3f).speedCms)
        assertEquals(65535, build(acc = 10000f).accuracyDm)
    }
}
