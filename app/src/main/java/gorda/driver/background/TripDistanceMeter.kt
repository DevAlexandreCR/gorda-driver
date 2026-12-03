package gorda.driver.background

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin trip distance filter (filter-gps-spikes-in-trip-metering design D1-D3).
 *
 * Each fix is checked against the current anchor (the tentative point if there is one,
 * otherwise the last confirmed point) and, if trustworthy, becomes the new tentative
 * point. A tentative point is confirmed - and its leg billed - only once the next
 * accepted fix arrives and does not expose it as an out-and-back spike, or when
 * [confirmTentative] is called at trip end. There is no forced acceptance: a fix is
 * never accepted merely because earlier fixes were rejected.
 */
class TripDistanceMeter {

    data class Fix(
        val lat: Double,
        val lng: Double,
        val accuracyM: Float?,
        val fixTimeMs: Long,
        val deliveredAtMs: Long,
        val isMock: Boolean,
        // Wall-clock time of the fix (System.currentTimeMillis()); defaults to fixTimeMs so
        // existing callers/tests that only care about elapsed time are unaffected. Needed to
        // rebuild the anchor's elapsed time across a restore (see Snapshot/restore below).
        val wallTimeMs: Long = fixTimeMs
    )

    data class Point(val lat: Double, val lng: Double)

    data class Counters(
        val counted: Int = 0,
        val mock: Int = 0,
        val accuracy: Int = 0,
        val stale: Int = 0,
        val speed: Int = 0,
        val spike: Int = 0
    )

    /**
     * Plain, JSON-friendly snapshot of the meter's state (no Android types), suitable for
     * persistence through `RideRecoveryStore`. [lastConfirmed] and [tentative] each carry their
     * own wall time so [restore] can independently rebuild a comparable elapsed fix time for
     * whichever of the two currently serves as the anchor (the tentative point if present,
     * otherwise the last confirmed point) as well as for the other one, which [restore] still
     * needs for a spike re-evaluation right after restoring.
     */
    data class Snapshot(
        val confirmedPoints: List<Point>,
        val billedDistanceMeters: Double,
        val lastConfirmed: CandidateSnapshot?,
        val tentative: CandidateSnapshot?,
        val counters: Counters
    )

    data class CandidateSnapshot(
        val lat: Double,
        val lng: Double,
        val accuracyM: Float,
        val fixTimeMs: Long,
        val wallTimeMs: Long
    )

    private data class Candidate(
        val point: Point,
        val fixTimeMs: Long,
        val accuracyM: Float,
        val wallTimeMs: Long
    )

    companion object {
        const val MAX_ACCURACY_METERS = 30.0
        const val STATIONARY_THRESHOLD_METERS = 10.0
        const val MAX_DELIVERY_DELAY_MS = 10_000L
        const val MAX_SPEED_KMH = 120.0
        const val SPIKE_MIN_LEG_METERS = 60.0
        const val SPIKE_RATIO = 0.5
        private const val MAX_SPEED_MPS = MAX_SPEED_KMH * 1000.0 / 3600.0
        private const val EARTH_RADIUS_METERS = 6_371_000.0

        /**
         * Synthetic age given to the rebuilt anchor for a legacy session (one persisted before
         * this change, with confirmed points but no `lastConfirmed`/`tentative` candidate - see
         * [restore]). The anchor's elapsed fix time is backdated by this much from [restore]'s
         * `elapsedNow` instead of set to `elapsedNow` itself, which would make the elapsed time to
         * the next real fix tiny and speed-reject it. Backdating keeps the speed rule permissive
         * for a plausible next fix while staying bounded enough to still reject a teleport: any
         * spike over this window would still need to exceed [MAX_SPEED_KMH].
         */
        const val LEGACY_ANCHOR_AGE_MS = 60_000L
    }

    private val confirmedPoints = mutableListOf<Point>()
    private var lastConfirmed: Candidate? = null
    private var tentative: Candidate? = null
    private var billedDistanceMeters = 0.0

    private var counted = 0
    private var mockRejections = 0
    private var accuracyRejections = 0
    private var staleRejections = 0
    private var speedRejections = 0
    private var spikeRejections = 0

    fun addFix(fix: Fix) {
        if (fix.isMock) {
            mockRejections++
            return
        }

        val accuracyM = fix.accuracyM
        if (accuracyM == null || accuracyM.toDouble() > MAX_ACCURACY_METERS) {
            accuracyRejections++
            return
        }

        if (fix.deliveredAtMs - fix.fixTimeMs > MAX_DELIVERY_DELAY_MS) {
            staleRejections++
            return
        }

        val point = Point(fix.lat, fix.lng)
        val anchor = tentative ?: lastConfirmed
        if (anchor != null) {
            if (fix.fixTimeMs <= anchor.fixTimeMs) {
                staleRejections++
                return
            }

            val distance = distanceMeters(anchor.point, point)
            val stationaryThreshold = max(STATIONARY_THRESHOLD_METERS, accuracyM.toDouble())
            if (distance < stationaryThreshold) {
                // Stationary drift: ignored, not a rejection and not counted.
                return
            }

            if (speedMps(distance, anchor.fixTimeMs, fix.fixTimeMs) > MAX_SPEED_MPS) {
                speedRejections++
                return
            }
        }

        accept(Candidate(point, fix.fixTimeMs, accuracyM, fix.wallTimeMs))
    }

    /**
     * Confirms the pending tentative point unconditionally, as if the trip just ended:
     * without a following fix a spike cannot be ruled out, so whatever is pending is
     * billed as-is. No-op if there is no pending point.
     */
    fun confirmTentative() {
        val pending = tentative ?: return
        confirm(pending)
        tentative = null
    }

    fun getConfirmedPoints(): List<Point> = confirmedPoints.toList()

    fun getBilledDistanceMeters(): Double = billedDistanceMeters

    fun getCounters(): Counters = Counters(
        counted = counted,
        mock = mockRejections,
        accuracy = accuracyRejections,
        stale = staleRejections,
        speed = speedRejections,
        spike = spikeRejections
    )

    /**
     * Captures the current state as a plain, JSON-friendly [Snapshot]. Billed distance is stored
     * as-is rather than recomputed; it stays derivable from [confirmedPoints] by construction,
     * since [confirm] only ever adds the leg between consecutive confirmed points to it.
     */
    fun snapshot(): Snapshot = Snapshot(
        confirmedPoints = confirmedPoints.toList(),
        billedDistanceMeters = billedDistanceMeters,
        lastConfirmed = lastConfirmed?.toSnapshot(),
        tentative = tentative?.toSnapshot(),
        counters = getCounters()
    )

    /**
     * Restores state from a [Snapshot]. `elapsedRealtime` does not survive a reboot (design D4),
     * so each stored candidate's fix time is rebuilt from its own wall-clock time rather than
     * trusted as-is: `anchorElapsed = elapsedNow - (wallNow - anchorWall)`, clamped to at most
     * [elapsedNow]. [elapsedNow] and [wallNow] are parameters (instead of reading the clock
     * directly) so restore is deterministic and testable.
     *
     * A session persisted before this change has confirmed points but no `lastConfirmed`
     * candidate (see `RideRecoveryStore.getMeterSnapshot`). Without one, the next fix would skip
     * the stale/stationary/speed checks entirely, and the leg from the last legacy point would
     * never be billed (its distance is only added against the in-memory [lastConfirmed], not
     * against [confirmedPoints] directly). So when [snapshot] has confirmed points but no
     * `lastConfirmed`, one is rebuilt from the last confirmed point - see [legacyAnchorFrom].
     */
    fun restore(snapshot: Snapshot, elapsedNow: Long, wallNow: Long) {
        confirmedPoints.clear()
        confirmedPoints.addAll(snapshot.confirmedPoints)
        billedDistanceMeters = snapshot.billedDistanceMeters
        lastConfirmed = snapshot.lastConfirmed?.toCandidate(elapsedNow, wallNow)
            ?: legacyAnchorFrom(snapshot.confirmedPoints, elapsedNow, wallNow)
        tentative = snapshot.tentative?.toCandidate(elapsedNow, wallNow)

        val counters = snapshot.counters
        counted = counters.counted
        mockRejections = counters.mock
        accuracyRejections = counters.accuracy
        staleRejections = counters.stale
        speedRejections = counters.speed
        spikeRejections = counters.spike
    }

    /**
     * Rebuilds a synthetic anchor for a legacy session from its last confirmed point. Accuracy is
     * set to 0 (best case, so it never itself inflates the stationary threshold) and the anchor's
     * elapsed fix time is backdated by [LEGACY_ANCHOR_AGE_MS] from [elapsedNow] - see that
     * constant's doc. Returns null when there are no confirmed points to anchor against, matching
     * a fresh session with nothing stored yet.
     */
    private fun legacyAnchorFrom(confirmedPoints: List<Point>, elapsedNow: Long, wallNow: Long): Candidate? {
        val lastPoint = confirmedPoints.lastOrNull() ?: return null
        return Candidate(
            point = lastPoint,
            fixTimeMs = elapsedNow - LEGACY_ANCHOR_AGE_MS,
            accuracyM = 0f,
            wallTimeMs = wallNow - LEGACY_ANCHOR_AGE_MS
        )
    }

    private fun accept(candidate: Candidate) {
        val pendingTentative = tentative
        if (pendingTentative == null) {
            tentative = candidate
            return
        }

        val confirmedAnchor = lastConfirmed
        if (confirmedAnchor == null) {
            // No confirmed point yet, so a spike cannot be evaluated: confirm unconditionally.
            confirm(pendingTentative)
            tentative = candidate
            return
        }

        val distAB = distanceMeters(confirmedAnchor.point, pendingTentative.point)
        val distBC = distanceMeters(pendingTentative.point, candidate.point)
        val distAC = distanceMeters(confirmedAnchor.point, candidate.point)
        val isSpike = distAB >= SPIKE_MIN_LEG_METERS &&
            distBC >= SPIKE_MIN_LEG_METERS &&
            distAC < SPIKE_RATIO * min(distAB, distBC)

        if (isSpike) {
            spikeRejections++
            reevaluateAgainstConfirmedAnchor(confirmedAnchor, candidate)
        } else {
            confirm(pendingTentative)
            tentative = candidate
        }
    }

    /**
     * After discarding a spike, the surviving candidate was only checked against the
     * discarded point: redo the stationary and speed checks against the last confirmed
     * point before letting it become the new tentative point.
     */
    private fun reevaluateAgainstConfirmedAnchor(anchor: Candidate, candidate: Candidate) {
        val distance = distanceMeters(anchor.point, candidate.point)
        val stationaryThreshold = max(STATIONARY_THRESHOLD_METERS, candidate.accuracyM.toDouble())
        if (distance < stationaryThreshold) {
            tentative = null
            return
        }

        if (speedMps(distance, anchor.fixTimeMs, candidate.fixTimeMs) > MAX_SPEED_MPS) {
            speedRejections++
            tentative = null
            return
        }

        tentative = candidate
    }

    private fun confirm(candidate: Candidate) {
        val previous = lastConfirmed
        val addedDistance = if (previous != null) distanceMeters(previous.point, candidate.point) else 0.0
        confirmedPoints.add(candidate.point)
        billedDistanceMeters += addedDistance
        counted++
        lastConfirmed = candidate
    }

    private fun Candidate.toSnapshot(): CandidateSnapshot = CandidateSnapshot(
        lat = point.lat,
        lng = point.lng,
        accuracyM = accuracyM,
        fixTimeMs = fixTimeMs,
        wallTimeMs = wallTimeMs
    )

    private fun CandidateSnapshot.toCandidate(elapsedNow: Long, wallNow: Long): Candidate {
        val rebuiltElapsed = min(elapsedNow, elapsedNow - (wallNow - wallTimeMs))
        return Candidate(
            point = Point(lat, lng),
            fixTimeMs = rebuiltElapsed,
            accuracyM = accuracyM,
            wallTimeMs = wallTimeMs
        )
    }

    private fun speedMps(distanceMeters: Double, fromFixTimeMs: Long, toFixTimeMs: Long): Double {
        return distanceMeters / ((toFixTimeMs - fromFixTimeMs) / 1000.0)
    }

    private fun distanceMeters(from: Point, to: Point): Double {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLat = Math.toRadians(to.lat - from.lat)
        val dLng = Math.toRadians(to.lng - from.lng)
        val a = sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLng / 2).pow(2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_METERS * c
    }
}
