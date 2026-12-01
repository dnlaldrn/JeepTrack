package jeeptrack.driver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsParserTest {
    private val hex = "ab".repeat(32)
    private fun json(
        uri: String = "ssl://192.168.43.77:8883", jeepId: String = "202", token: String? = "tok123",
        smsKey: String = hex, gateway: String = "+639633535638",
    ) = buildString {
        append("""{"uri":"$uri","jeepId":$jeepId,""")
        if (token != null) append(""""token":"$token",""")
        append(""""smsKey":"$smsKey","gateway":"$gateway"}""")
    }

    @Test
    fun `a valid string parses`() {
        val s = SettingsParser.parse(json())
        assertEquals("ssl://192.168.43.77:8883", s.serverUri)
        assertEquals(202, s.jeepId)
        assertEquals("tok123", s.token)
        assertEquals(32, s.smsKey.size)
        assertEquals(0xab.toByte(), s.smsKey[0])
        assertEquals("+639633535638", s.gateway)
    }

    @Test
    fun `an empty gateway is allowed`() {
        assertEquals("", SettingsParser.parse(json(gateway = "")).gateway)
    }

    @Test
    fun `bad input is rejected with IllegalArgumentException`() {
        val bad = listOf(
            json(token = null), json(smsKey = hex.drop(1)), json(smsKey = "zz".repeat(32)),
            json(uri = "http://x:8883"), json(jeepId = "0"), json(jeepId = "70000"),
            json(gateway = "639633535638"), "not json",
        )
        for (input in bad) assertThrows(input, IllegalArgumentException::class.java) { SettingsParser.parse(input) }
    }
}
