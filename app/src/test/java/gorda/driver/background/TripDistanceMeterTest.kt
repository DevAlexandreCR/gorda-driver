package gorda.driver.background

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TripDistanceMeterTest {

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0
        private val BASE = TripDistanceMeter.Point(4.65, -74.1)
    }

    /** Spherical direct geodesic: the exact inverse of the production haversine formula. */
    private fun destinationPoint(
        from: TripDistanceMeter.Point,
        bearingDeg: Double,
        distanceM: Double
    ): TripDistanceMeter.Point {
        val angularDistance = distanceM / EARTH_RADIUS_METERS
        val bearing = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(from.lat)
        val lng1 = Math.toRadians(from.lng)

        val lat2 = Math.asin(
            sin(lat1) * cos(angularDistance) + cos(lat1) * sin(angularDistance) * cos(bearing)
        )
        val lng2 = lng1 + atan2(
            sin(bearing) * sin(angularDistance) * cos(lat1),
            cos(angularDistance) - sin(lat1) * sin(lat2)
        )

        return TripDistanceMeter.Point(Math.toDegrees(lat2), Math.toDegrees(lng2))
    }

    /** Independent reimplementation of the production haversine formula, for cross-checking. */
    private fun haversineMeters(from: TripDistanceMeter.Point, to: TripDistanceMeter.Point): Double {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLat = Math.toRadians(to.lat - from.lat)
        val dLng = Math.toRadians(to.lng - from.lng)
        val a = sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLng / 2).pow(2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_METERS * c
    }

    private fun fix(
        point: TripDistanceMeter.Point,
        fixTimeMs: Long,
        accuracyM: Float? = 5f,
        deliveredAtMs: Long = fixTimeMs,
        isMock: Boolean = false,
        wallTimeMs: Long = fixTimeMs
    ): TripDistanceMeter.Fix = TripDistanceMeter.Fix(
        lat = point.lat,
        lng = point.lng,
        accuracyM = accuracyM,
        fixTimeMs = fixTimeMs,
        deliveredAtMs = deliveredAtMs,
        isMock = isMock,
        wallTimeMs = wallTimeMs
    )

    // --- Only trustworthy location fixes are accepted by the meter ---

    @Test
    fun lowAccuracyFixIsIgnored() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        val far = destinationPoint(BASE, 0.0, 300.0)
        meter.addFix(fix(far, fixTimeMs = 3000, accuracyM = 60f))

        assertEquals(1, meter.getCounters().accuracy)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
    }

    @Test
    fun mockFixIsIgnored() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        val far = destinationPoint(BASE, 0.0, 300.0)
        meter.addFix(fix(far, fixTimeMs = 3000, isMock = true))

        assertEquals(1, meter.getCounters().mock)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
    }

    @Test
    fun outOfOrderFixIsIgnored() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 5000))
        val nearby = destinationPoint(BASE, 90.0, 40.0)
        meter.addFix(fix(nearby, fixTimeMs = 4000))

        assertEquals(1, meter.getCounters().stale)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
    }

    @Test
    fun fixDeliveredMoreThanTenSecondsLateIsRejectedAsStale() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0, deliveredAtMs = 11_000))

        assertEquals(1, meter.getCounters().stale)
        assertEquals(0, meter.getConfirmedPoints().size)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
    }

    @Test
    fun fixDeliveredUnderTenSecondsLateIsAccepted() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0, deliveredAtMs = 9_000))

        assertEquals(0, meter.getCounters().stale)
        meter.confirmTentative()
        assertEquals(1, meter.getConfirmedPoints().size)
    }

    @Test
    fun goodFixIsAccepted() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        val next = destinationPoint(BASE, 90.0, 40.0)
        meter.addFix(fix(next, fixTimeMs = 3000, accuracyM = 8f))

        val counters = meter.getCounters()
        assertEquals(0, counters.accuracy)
        assertEquals(0, counters.mock)
        assertEquals(0, counters.stale)
        assertEquals(0, counters.speed)
        assertEquals(0, counters.spike)

        meter.confirmTentative()
        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(40.0, meter.getBilledDistanceMeters(), 0.5)
    }

    // --- An accepted fix is billed once it is confirmed ---

    @Test
    fun legIsBilledWhenNextFixConfirmsIt() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 0))
        meter.confirmTentative()

        val b = destinationPoint(a, 90.0, 40.0)
        meter.addFix(fix(b, fixTimeMs = 3000))
        assertEquals(1, meter.getConfirmedPoints().size)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)

        val c = destinationPoint(b, 90.0, 40.0)
        meter.addFix(fix(c, fixTimeMs = 6000))

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(40.0, meter.getBilledDistanceMeters(), 0.5)
    }

    @Test
    fun lastAcceptedFixIsBilledAtTripEnd() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        meter.confirmTentative()

        val b = destinationPoint(BASE, 45.0, 70.0)
        meter.addFix(fix(b, fixTimeMs = 3000))
        meter.confirmTentative()

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(b, meter.getConfirmedPoints().last())
        assertEquals(70.0, meter.getBilledDistanceMeters(), 0.5)
    }

    // --- Implausible speed is never accepted and never force-accepted ---

    @Test
    fun teleportIsRejected() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        val far = destinationPoint(BASE, 0.0, 350.0)
        meter.addFix(fix(far, fixTimeMs = 2000))

        assertEquals(1, meter.getCounters().speed)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
        assertEquals(0, meter.getConfirmedPoints().size)
    }

    @Test
    fun repeatedRejectionsDoNotForceAcceptance() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))

        var time = 0L
        repeat(6) { i ->
            time += 2000
            val far = destinationPoint(BASE, 45.0 * i, 450.0)
            meter.addFix(fix(far, fixTimeMs = time))
        }

        assertEquals(6, meter.getCounters().speed)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
        assertEquals(0, meter.getConfirmedPoints().size)
    }

    @Test
    fun forceDeliveredFixFromLocationHandlerIsStillRejectedByMeter() {
        // Mirrors LocationHandler's own consecutive-rejection force-accept
        // (MAX_CONSECUTIVE_INVALID_LOCATIONS = 5): the four fixes it rejects via its own
        // isValidLocation checks are never delivered to the meter at all, so they are simply
        // never added below. Only the fifth, force-delivered fix reaches addFix, and it gets
        // no special treatment here: it is evaluated like any other candidate against the
        // meter's own anchor and rules.
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))

        // The fifth fix: implausible (also well past LocationHandler's own 200 km/h and
        // 500 m jump checks), but LocationHandler force-delivers it anyway.
        val forceDelivered = destinationPoint(BASE, 0.0, 450.0)
        meter.addFix(fix(forceDelivered, fixTimeMs = 2000))

        assertEquals(1, meter.getCounters().speed)
        assertEquals(0, meter.getConfirmedPoints().size)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
    }

    // --- Out-and-back spikes are not billed ---

    @Test
    fun singlePointSpikeIsDiscarded() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 0))
        meter.confirmTentative()

        val b = destinationPoint(a, 90.0, 150.0)
        meter.addFix(fix(b, fixTimeMs = 6000))

        val c = destinationPoint(a, 0.0, 15.0)
        meter.addFix(fix(c, fixTimeMs = 12000))

        assertEquals(1, meter.getCounters().spike)
        assertEquals(1, meter.getConfirmedPoints().size)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)

        val d = destinationPoint(c, 90.0, 40.0)
        meter.addFix(fix(d, fixTimeMs = 17000))

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(15.0, meter.getBilledDistanceMeters(), 0.5)
        assertTrue(meter.getConfirmedPoints().none { it == b })
    }

    @Test
    fun billedDistanceEqualsSumOfHaversineLegsBetweenConfirmedPoints() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 0))
        meter.confirmTentative()

        // b is discarded as an out-and-back spike and must never appear in the confirmed
        // points nor contribute to the billed distance.
        val b = destinationPoint(a, 90.0, 150.0)
        meter.addFix(fix(b, fixTimeMs = 6000))

        val c = destinationPoint(a, 0.0, 15.0)
        meter.addFix(fix(c, fixTimeMs = 12000))
        assertEquals(1, meter.getCounters().spike)

        val d = destinationPoint(c, 90.0, 40.0)
        meter.addFix(fix(d, fixTimeMs = 17000))
        meter.confirmTentative()

        val points = meter.getConfirmedPoints()
        assertEquals(3, points.size)
        assertTrue(points.none { it == b })

        val sumOfLegs = points.zipWithNext { from, to -> haversineMeters(from, to) }.sum()
        assertEquals(sumOfLegs, meter.getBilledDistanceMeters(), 0.5)
    }

    @Test
    fun realTurnIsKept() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 0))
        meter.confirmTentative()

        val b = destinationPoint(a, 0.0, 80.0)
        meter.addFix(fix(b, fixTimeMs = 3000))

        val c = destinationPoint(b, 90.0, 80.0)
        meter.addFix(fix(c, fixTimeMs = 6000))

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(80.0, meter.getBilledDistanceMeters(), 0.5)

        val d = destinationPoint(c, 90.0, 80.0)
        meter.addFix(fix(d, fixTimeMs = 9000))

        assertEquals(3, meter.getConfirmedPoints().size)
        assertEquals(160.0, meter.getBilledDistanceMeters(), 0.5)
        assertEquals(0, meter.getCounters().spike)
    }

    // --- Stationary drift is not billed ---

    @Test
    fun waitingAtTrafficLightIsNotBilled() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))

        var time = 0L
        repeat(10) { i ->
            time += 12000
            val wander = destinationPoint(BASE, 30.0 * i, 8.0)
            meter.addFix(fix(wander, fixTimeMs = time))
        }

        val counters = meter.getCounters()
        assertEquals(0, counters.mock)
        assertEquals(0, counters.accuracy)
        assertEquals(0, counters.stale)
        assertEquals(0, counters.speed)
        assertEquals(0, counters.spike)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)
        assertEquals(0, meter.getConfirmedPoints().size)
    }

    @Test
    fun slowMovementIsEventuallyBilled() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        meter.confirmTentative()

        val creep = destinationPoint(BASE, 0.0, 12.0)
        meter.addFix(fix(creep, fixTimeMs = 5000, accuracyM = 5f))
        assertEquals(1, meter.getConfirmedPoints().size)
        assertEquals(0.0, meter.getBilledDistanceMeters(), 0.0)

        val confirming = destinationPoint(creep, 0.0, 40.0)
        meter.addFix(fix(confirming, fixTimeMs = 8000))

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(12.0, meter.getBilledDistanceMeters(), 0.5)
    }

    // --- Metering resumes after a signal gap with bounded distance ---

    @Test
    fun signalReturnsAfterGap() {
        val meter = TripDistanceMeter()
        meter.addFix(fix(BASE, fixTimeMs = 0))
        meter.confirmTentative()

        // No acceptable fix for 61 seconds, then a trustworthy fix 700 m away (~41 km/h,
        // well under the speed cap given the real elapsed time).
        val far = destinationPoint(BASE, 90.0, 700.0)
        meter.addFix(fix(far, fixTimeMs = 61_000))
        meter.confirmTentative()

        assertEquals(2, meter.getConfirmedPoints().size)
        assertEquals(700.0, meter.getBilledDistanceMeters(), 1.0)
        assertEquals(0, meter.getCounters().speed)
    }

    @Test
    fun recoveryAfterProcessDeathKeepsMeterState() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 1000, wallTimeMs = 100_000))
        meter.confirmTentative()

        // Accepted but unconfirmed when the process is killed: 40 m, 3 s after the anchor.
        val b = destinationPoint(a, 90.0, 40.0)
        meter.addFix(fix(b, fixTimeMs = 4000, wallTimeMs = 103_000))

        val billedBeforeKill = meter.getBilledDistanceMeters()
        val countersBeforeKill = meter.getCounters()
        val snapshot = meter.snapshot()

        // Simulated reboot: elapsedRealtime resets to a small value, well below the pre-kill
        // anchor's own fixTimeMs (4000), while the wall clock keeps advancing normally: 30 s of
        // real time passed since the anchor fix (wallTimeMs = 103_000).
        val elapsedNow = 2000L
        val wallNow = 133_000L
        val restored = TripDistanceMeter()
        restored.restore(snapshot, elapsedNow = elapsedNow, wallNow = wallNow)

        assertEquals(billedBeforeKill, restored.getBilledDistanceMeters(), 0.0)
        assertEquals(countersBeforeKill, restored.getCounters())

        // The next fix arrives in the new, post-reboot elapsed-time domain: 60 m further
        // along, 35 s of real time after the pre-kill anchor (wallTimeMs 138_000 - 103_000),
        // which is bounded by the speed cap. Its fixTimeMs is chosen so the elapsed-time delta
        // from the restore point (elapsedNow = 2000) matches the wall-time delta from the
        // restore point (wallNow = 133_000: 138_000 - 133_000 = 5000), as a real device's
        // elapsedRealtime and wall clock advance together within the same boot session. A naive
        // comparison against the raw pre-kill fixTimeMs (4000) would see a much smaller gap and
        // wrongly reject it for speed; the restored anchor's rebuilt elapsed time reflects the
        // real 35 s gap instead.
        val c = destinationPoint(b, 90.0, 60.0)
        restored.addFix(fix(c, fixTimeMs = 7000, wallTimeMs = 138_000))

        assertEquals(0, restored.getCounters().speed)
        assertEquals(2, restored.getConfirmedPoints().size)
        assertEquals(40.0, restored.getBilledDistanceMeters(), 0.5)
    }

    @Test
    fun snapshotRestoreRoundTripPreservesDistanceAndCounters() {
        val meter = TripDistanceMeter()
        val a = BASE
        meter.addFix(fix(a, fixTimeMs = 0))
        meter.confirmTentative()

        meter.addFix(fix(destinationPoint(a, 0.0, 300.0), fixTimeMs = 2000, isMock = true))
        meter.addFix(fix(destinationPoint(a, 0.0, 300.0), fixTimeMs = 3000, accuracyM = 60f))
        meter.addFix(fix(destinationPoint(a, 0.0, 350.0), fixTimeMs = 4000))

        val b = destinationPoint(a, 90.0, 40.0)
        meter.addFix(fix(b, fixTimeMs = 9000))

        val c = destinationPoint(b, 90.0, 45.0)
        meter.addFix(fix(c, fixTimeMs = 14000))

        val snapshot = meter.snapshot()
        val restored = TripDistanceMeter()
        restored.restore(snapshot, elapsedNow = 14000, wallNow = 14000)

        assertEquals(meter.getConfirmedPoints(), restored.getConfirmedPoints())
        assertEquals(meter.getBilledDistanceMeters(), restored.getBilledDistanceMeters(), 0.0)
        assertEquals(meter.getCounters(), restored.getCounters())

        // Keep processing identically on both instances to confirm the restored meter is not
        // just snapshot-equal but behaviorally equivalent going forward.
        val d = destinationPoint(c, 90.0, 50.0)
        meter.addFix(fix(d, fixTimeMs = 20000))
        restored.addFix(fix(d, fixTimeMs = 20000))

        assertEquals(meter.getConfirmedPoints(), restored.getConfirmedPoints())
        assertEquals(meter.getBilledDistanceMeters(), restored.getBilledDistanceMeters(), 0.0)
        assertEquals(meter.getCounters(), restored.getCounters())
    }

    // --- Randomized sequence: billed distance is monotonic ---

    @Test
    fun billedDistanceNeverDecreasesAcrossRandomSequence() {
        val random = Random(42)
        val meter = TripDistanceMeter()
        var point = BASE
        var time = 0L
        var previousBilled = 0.0

        repeat(2000) {
            val bearing = random.nextDouble(0.0, 360.0)
            val distance = random.nextDouble(0.0, 500.0)
            val nextPoint = destinationPoint(point, bearing, distance)
            time += random.nextLong(1, 5000)
            val accuracyM = if (random.nextInt(10) == 0) null else random.nextDouble(1.0, 50.0).toFloat()
            val isMock = random.nextInt(50) == 0
            val deliveryDelayMs = if (random.nextInt(20) == 0) random.nextLong(0, 20_000) else 0L

            meter.addFix(
                TripDistanceMeter.Fix(
                    lat = nextPoint.lat,
                    lng = nextPoint.lng,
                    accuracyM = accuracyM,
                    fixTimeMs = time,
                    deliveredAtMs = time + deliveryDelayMs,
                    isMock = isMock
                )
            )

            val billed = meter.getBilledDistanceMeters()
            assertTrue(
                "billed distance decreased: $previousBilled -> $billed",
                billed >= previousBilled - 1e-9
            )
            previousBilled = billed
            point = nextPoint
        }

        meter.confirmTentative()
        assertTrue(meter.getBilledDistanceMeters() >= previousBilled - 1e-9)
    }
}
