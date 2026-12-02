package jeeptrack.driver

import jeeptrack.protocol.Codec
import jeeptrack.protocol.Report
import org.junit.Test
import org.junit.Assert.assertEquals

class CodecSmokeTest {
    @Test
    fun `protocol codec is compiled into the app`() {
        val r = Report(1, 202, 5L, 1_794_000_000L, 137633000, 1210650000, 500, 9000, 50, 0)
        assertEquals(28, Codec.encode(r).size)
    }
}
