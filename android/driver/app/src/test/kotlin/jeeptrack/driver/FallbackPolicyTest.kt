package jeeptrack.driver

import org.junit.Assert.assertEquals
import org.junit.Test

class FallbackPolicyTest {
    private val t0 = 1_794_000_000_000L
    private fun FallbackPolicy.tick(t: Long, connected: Boolean = false, seq: Long? = 1, fixTs: Long? = t) =
        onTick(t, connected, seq, fixTs)

    @Test
    fun `no SMS while connected`() {
        val p = FallbackPolicy()
        for (i in 0..5) assertEquals(SmsAction.NONE, p.tick(t0 + i * 30_000L, connected = true))
    }

    @Test
    fun `waits 20 s after the first disconnected tick`() {
        val p = FallbackPolicy()
        assertEquals(SmsAction.NONE, p.tick(t0))
        assertEquals(SmsAction.NONE, p.tick(t0 + 19_999))
        assertEquals(SmsAction.SEND, p.tick(t0 + 20_000))
    }

    @Test
    fun `one per 60 s and only with a new fix`() {
        val p = FallbackPolicy()
        p.tick(t0)
        val s = t0 + 20_000
        assertEquals(SmsAction.SEND, p.tick(s, seq = 1))
        assertEquals(SmsAction.NONE, p.tick(s + 30_000, seq = 2))
        assertEquals(SmsAction.SEND, p.tick(s + 60_000, seq = 2))
        assertEquals(SmsAction.NONE, p.tick(s + 120_000, seq = 2)) // same fix again
    }

    @Test
    fun `reconnecting restarts the 20 s timer`() {
        val p = FallbackPolicy()
        p.tick(t0)
        assertEquals(SmsAction.NONE, p.tick(t0 + 10_000, connected = true))
        assertEquals(SmsAction.NONE, p.tick(t0 + 15_000))
        assertEquals(SmsAction.NONE, p.tick(t0 + 34_999))
        assertEquals(SmsAction.SEND, p.tick(t0 + 35_000))
    }

    @Test
    fun `a fix older than 10 min is never sent`() {
        val p = FallbackPolicy()
        p.tick(t0)
        val t = t0 + 20_000
        assertEquals(SmsAction.NONE, p.tick(t, fixTs = t - 600_001))
        assertEquals(SmsAction.NONE, p.tick(t, seq = null, fixTs = null))
        assertEquals(SmsAction.SEND, p.tick(t, fixTs = t - 600_000))
    }

    @Test
    fun `daily cap resets at midnight UTC`() {
        val p = FallbackPolicy(dailyCap = 2)
        val day = 86_400_000L
        val midnight = (t0 / day + 1) * day
        p.tick(midnight - 200_000)
        assertEquals(SmsAction.SEND, p.tick(midnight - 180_000, seq = 1))
        assertEquals(SmsAction.SEND, p.tick(midnight - 120_000, seq = 2))
        assertEquals(SmsAction.NONE, p.tick(midnight - 60_000, seq = 3))
        assertEquals(SmsAction.SEND, p.tick(midnight + 1_000, seq = 4))
    }
}
