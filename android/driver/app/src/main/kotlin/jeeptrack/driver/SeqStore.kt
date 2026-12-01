package jeeptrack.driver

interface SeqPrefs {
    fun get(): Long
    fun put(v: Long)
}

/**
 * Per-device report sequence number. The very first value is the current Unix time, so a reinstalled app (whose
 * stored counter is gone) still starts above anything the server already holds; after that it is +1 per fix.
 */
class SeqStore(private val prefs: SeqPrefs) {
    fun next(nowSec: Long): Long {
        val stored = prefs.get()
        val v = if (stored == 0L) nowSec else stored + 1
        prefs.put(v) // persisted before the caller uses it
        return v
    }
}
