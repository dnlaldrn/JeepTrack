package jeeptrack.driver

/** What the service tells the screen, plus the one switch the screen sets. In-process only. */
object TrackerState {
    @Volatile var running = false
    @Volatile var connected = false
    @Volatile var lastFixSec = 0L
    @Volatile var unsent = 0
    @Volatile var smsToday = 0
    @Volatile var error: String? = null
    @Volatile var deadZone = false // debug: block MQTT without airplane mode
}
