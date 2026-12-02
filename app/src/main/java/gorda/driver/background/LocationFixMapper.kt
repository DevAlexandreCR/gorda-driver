package gorda.driver.background

/**
 * Pure conversion from raw location primitives to a [TripDistanceMeter.Fix] (design D1),
 * extracted so it can be unit-tested on the JVM without `android.location.Location`.
 *
 * `wallTimeMs` is derived from the device wall clock captured at delivery (`nowWallMs`), offset
 * by the fix's age relative to `nowElapsedMs` - both read from the same `elapsedRealtime` clock -
 * rather than from the location provider's own `Location.time`. Provider time can drift from the
 * device wall clock by minutes (manual time, no NTP, auto-time off). `TripDistanceMeter.restore`
 * rebuilds the anchor's elapsed time as `elapsedNow - (wallNow - anchorWall)`, where `wallNow` at
 * restore is `System.currentTimeMillis()`; unless `wallTimeMs` here comes from that same wall
 * clock, paired with the same `elapsedRealtime` reading used for `fixTimeMs`'s age, the two sides
 * of that formula would compare different clocks - a device clock behind the GPS/NTP time would
 * make the rebuilt gap look near zero (falsely speed-rejecting the first fixes after a restore),
 * and a clock ahead would inflate the gap (loosening the speed bound).
 */
object LocationFixMapper {

    fun toFix(
        lat: Double,
        lng: Double,
        isMock: Boolean,
        hasAccuracy: Boolean,
        accuracyM: Float,
        elapsedRealtimeNanos: Long,
        nowElapsedMs: Long,
        nowWallMs: Long
    ): TripDistanceMeter.Fix {
        val fixTimeMs = elapsedRealtimeNanos / 1_000_000
        val ageMs = (nowElapsedMs - fixTimeMs).coerceAtLeast(0L)

        return TripDistanceMeter.Fix(
            lat = lat,
            lng = lng,
            accuracyM = if (hasAccuracy) accuracyM else null,
            fixTimeMs = fixTimeMs,
            deliveredAtMs = nowElapsedMs,
            isMock = isMock,
            wallTimeMs = nowWallMs - ageMs
        )
    }
}
