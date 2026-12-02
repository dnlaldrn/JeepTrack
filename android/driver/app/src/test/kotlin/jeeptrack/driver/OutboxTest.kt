package jeeptrack.driver

import jeeptrack.protocol.Codec
import jeeptrack.protocol.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TreeMap

class InMemoryOutboxStore : OutboxStore {
    private val rows = TreeMap<Long, Report>()
    override fun add(r: Report) { rows.putIfAbsent(r.seq, r) }
    override fun markSent(seq: Long) { rows.remove(seq) }
    override fun unsent() = rows.values.toList()
}

class OutboxTest {
    private fun report(seq: Long) = Report(1, 202, seq, 1_794_000_000L + seq, 137633000, 1210650000, 500, 9000, 50, 0)
    private fun filled(n: Int) = Outbox(InMemoryOutboxStore()).also { o -> (1L..n).forEach { o.add(report(it)) } }
    private fun decodeAll(b: Batch) = b.payload.toList().chunked(28).map { Codec.decode(it.toByteArray()) }

    @Test
    fun `450 unsent reports split into 200, 200 and 50 in seq order`() {
        val batches = filled(450).batches()
        assertEquals(listOf(200, 200, 50), batches.map { it.seqs.size })
        assertEquals((1L..200).toList(), batches[0].seqs)
        assertEquals(401L, batches[2].seqs.first())
    }

    @Test
    fun `every report in a batch carries the from-buffer flag and the payload is whole reports`() {
        val b = filled(3).batches().single()
        assertEquals(28 * 3, b.payload.size)
        assertTrue(decodeAll(b).all { it.flags and 1 == 1 })
        assertEquals(listOf(1L, 2L, 3L), decodeAll(b).map { it.seq })
    }

    @Test
    fun `sent reports drop out of the next batches`() {
        val o = filled(450)
        (1L..200).forEach { o.markSent(it) }
        assertEquals(201L, decodeAll(o.batches().first()).first().seq)
    }

    @Test
    fun `an empty outbox has no batches`() {
        assertTrue(Outbox(InMemoryOutboxStore()).batches().isEmpty())
    }
}
