package jeeptrack.driver

import jeeptrack.protocol.Codec
import jeeptrack.protocol.Report
import java.io.ByteArrayOutputStream

interface OutboxStore {
    fun add(r: Report)
    fun markSent(seq: Long)
    /** Reports not yet acknowledged by the broker, oldest seq first. */
    fun unsent(): List<Report>
}

/** [payload] = concatenated 28-byte reports (flags bit0 set), [seqs] = the reports it holds, for markSent after the ack. */
class Batch(val payload: ByteArray, val seqs: List<Long>)

/** Every fix is added here before it is published; a report leaves the unsent list only after the broker acked it. */
class Outbox(private val store: OutboxStore, private val maxBatch: Int = 200) {
    fun add(r: Report) = store.add(r)
    fun markSent(seq: Long) = store.markSent(seq)
    fun pendingCount(): Int = store.unsent().size

    fun batches(): List<Batch> = store.unsent().chunked(maxBatch).map { chunk ->
        val out = ByteArrayOutputStream()
        chunk.forEach { out.write(Codec.encode(it.copy(flags = it.flags or 1))) } // bit0 = from the offline buffer
        Batch(out.toByteArray(), chunk.map { it.seq })
    }
}
