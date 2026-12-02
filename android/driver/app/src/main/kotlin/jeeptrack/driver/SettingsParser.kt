package jeeptrack.driver

import org.json.JSONException
import org.json.JSONObject

class DriverSettings(
    val serverUri: String,
    val jeepId: Int,
    val token: String,
    val smsKey: ByteArray,
    val gateway: String,
)

/** Parses the one-line settings JSON pasted from the clipboard; every problem is an IllegalArgumentException with a short message. */
object SettingsParser {
    fun parse(json: String): DriverSettings {
        val o = try { JSONObject(json) } catch (e: JSONException) { throw IllegalArgumentException("not valid JSON") }
        val uri = o.optString("uri")
        require(uri.startsWith("ssl://") || uri.startsWith("tcp://")) { "uri must start with ssl:// or tcp://" }
        val jeepId = o.optInt("jeepId", 0)
        require(jeepId in 1..65535) { "jeepId must be 1..65535" }
        val token = o.optString("token")
        require(token.isNotBlank()) { "token is missing" }
        val hex = o.optString("smsKey")
        require(Regex("[0-9a-fA-F]{64}").matches(hex)) { "smsKey must be 64 hex characters" }
        val gateway = o.optString("gateway")
        require(gateway.isEmpty() || Regex("""\+[0-9]{6,15}""").matches(gateway)) { "gateway must look like +639171234567" }
        return DriverSettings(uri, jeepId, token, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), gateway)
    }
}
