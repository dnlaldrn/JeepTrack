package jeeptrack.driver

enum class SmsAction { NONE, SEND }

/**
 * Decides when the driver phone texts its position. Down for [downAfterMs] -> one SMS per [everyMs] with the newest
 * fix, never the same fix twice, never a fix older than [maxFixAgeMs] (the server rejects SMS older than 15 min),
 * at most [dailyCap] per UTC day. `SEND` means the caller sends fix `fixSeq` now; the policy records it.
 */
class FallbackPolicy(
    private val downAfterMs: Long = 20_000,
    private val everyMs: Long = 60_000,
    private val dailyCap: Int = 200,
    private val maxFixAgeMs: Long = 600_000,
) {
    private var downSince: Long? = null
    private var lastSmsAt: Long? = null
    private var lastSmsSeq: Long? = null
    private var day = -1L
    private var sentToday = 0

    fun onTick(nowMs: Long, mqttConnected: Boolean, fixSeq: Long?, fixTsMs: Long?): SmsAction {
        if (mqttConnected) {
            downSince = null
            return SmsAction.NONE
        }
        val since = downSince ?: nowMs.also { downSince = it }
        if (nowMs - since < downAfterMs) return SmsAction.NONE
        if (fixSeq == null || fixTsMs == null || nowMs - fixTsMs > maxFixAgeMs) return SmsAction.NONE
        if (fixSeq == lastSmsSeq) return SmsAction.NONE
        lastSmsAt?.let { if (nowMs - it < everyMs) return SmsAction.NONE }
        val today = nowMs / 86_400_000L
        if (today != day) {
            day = today
            sentToday = 0
        }
        if (sentToday >= dailyCap) return SmsAction.NONE
        sentToday++
        lastSmsAt = nowMs
        lastSmsSeq = fixSeq
        return SmsAction.SEND
    }
}
