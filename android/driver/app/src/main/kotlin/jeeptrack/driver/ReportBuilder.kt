package jeeptrack.driver

import jeeptrack.protocol.Report
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** One GPS fix in the protocol's wire units (protocol/SPEC.md). Takes plain numbers so it stays unit-testable. */
fun buildReport(
    jeepId: Int, seq: Long, tsSec: Long, lat: Double, lon: Double,
    speedMps: Float, bearingDeg: Float, accuracyM: Float, flags: Int = 0,
) = Report(
    version = 1,
    jeepId = jeepId,
    seq = seq,
    ts = tsSec,
    latE7 = (lat * 1e7).roundToLong().toInt(),
    lonE7 = (lon * 1e7).roundToLong().toInt(),
    speedCms = (speedMps * 100).roundToInt().coerceIn(0, 65535),
    headingCdeg = (((bearingDeg * 100).roundToInt() % 36000) + 36000) % 36000,
    accuracyDm = (accuracyM * 10).roundToInt().coerceIn(0, 65535),
    flags = flags,
)
