package jeeptrack.driver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FakePrefs : SeqPrefs {
    var v = 0L
    override fun get() = v
    override fun put(v: Long) { this.v = v }
}

class SeqStoreTest {
    private val start = 1_794_000_000L

    @Test
    fun `first value is the current time in seconds, then consecutive`() {
        val s = SeqStore(FakePrefs())
        assertEquals(start, s.next(start))
        assertEquals(start + 1, s.next(start + 50))
        assertEquals(start + 2, s.next(start + 60))
    }

    @Test
    fun `a second store on the same prefs continues`() {
        val prefs = FakePrefs()
        SeqStore(prefs).next(start)
        assertEquals(start + 1, SeqStore(prefs).next(start + 99))
    }

    @Test
    fun `after a reinstall the new first value is higher than the old last one`() {
        val old = SeqStore(FakePrefs())
        var last = old.next(start)
        repeat(100) { last = old.next(start + it) } // 100 fixes at one per 10 s fit in 1000 s
        val fresh = SeqStore(FakePrefs()).next(start + 1_000)
        assertTrue(fresh > last)
    }
}
