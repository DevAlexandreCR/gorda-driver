package gorda.driver.utils

import androidx.core.content.edit
import com.google.android.gms.maps.model.LatLng
import com.google.gson.Gson
import gorda.driver.background.FeesService
import gorda.driver.background.TripDistanceMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideRecoveryStoreTest {

    companion object {
        private val BASE = TripDistanceMeter.Point(4.65, -74.1)
    }

    /** Builds a meter with confirmed points, a pending tentative point and non-zero counters. */
    private fun buildActiveMeter(): TripDistanceMeter {
        val meter = TripDistanceMeter()
        meter.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 0,
                deliveredAtMs = 0,
                isMock = false,
                wallTimeMs = 100_000
            )
        )
        meter.confirmTentative()

        // Rejected (mock) fix: exercises the counters.
        meter.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat + 0.01,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 1000,
                deliveredAtMs = 1000,
                isMock = true,
                wallTimeMs = 101_000
            )
        )

        // Accepted fix, left tentative (unconfirmed) on purpose.
        meter.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat,
                lng = BASE.lng + 0.0005,
                accuracyM = 5f,
                fixTimeMs = 4000,
                deliveredAtMs = 4000,
                isMock = false,
                wallTimeMs = 104_000
            )
        )

        return meter
    }

    private fun persist(preferences: FakeSharedPreferences, meter: TripDistanceMeter) {
        val snapshot = meter.snapshot()
        val pointsJson = Gson().toJson(snapshot.confirmedPoints.map { LatLng(it.lat, it.lng) })
        RideRecoveryStore.persistMeterSnapshot(
            preferences,
            pointsJson = pointsJson,
            totalDistance = snapshot.billedDistanceMeters,
            lastConfirmed = snapshot.lastConfirmed,
            tentative = snapshot.tentative,
            counters = snapshot.counters
        )
    }

    @Test
    fun restoredSessionReportsSameBilledDistanceAndCounters() {
        val preferences = FakeSharedPreferences()
        val meter = buildActiveMeter()
        persist(preferences, meter)

        val snapshot = RideRecoveryStore.getMeterSnapshot(preferences)
        val restored = TripDistanceMeter()
        restored.restore(snapshot, elapsedNow = 4000, wallNow = 104_000)

        assertEquals(meter.getBilledDistanceMeters(), restored.getBilledDistanceMeters(), 0.0)
        assertEquals(meter.getCounters(), restored.getCounters())
        assertEquals(meter.getConfirmedPoints(), restored.getConfirmedPoints())
    }

    @Test
    fun clearingSessionRemovesNewKeys() {
        val preferences = FakeSharedPreferences()
        val meter = buildActiveMeter()
        persist(preferences, meter)

        assertTrue(preferences.contains(Constants.METER_LAST_CONFIRMED))
        assertTrue(preferences.contains(Constants.METER_TENTATIVE))
        assertTrue(preferences.contains(Constants.METER_COUNTERS))

        RideRecoveryStore.clearRideSession(preferences)

        assertFalse(preferences.contains(Constants.METER_LAST_CONFIRMED))
        assertFalse(preferences.contains(Constants.METER_TENTATIVE))
        assertFalse(preferences.contains(Constants.METER_COUNTERS))
        assertFalse(preferences.contains(Constants.POINTS))
        assertFalse(preferences.contains(FeesService.TOTAL_DISTANCE))
    }

    @Test
    fun clearingSessionWithoutTentativeStillRemovesNewKeys() {
        // No pending tentative point at trip end (confirmTentative already ran): only the
        // last-confirmed and counters keys were ever written, never METER_TENTATIVE.
        val preferences = FakeSharedPreferences()
        val meter = buildActiveMeter()
        meter.confirmTentative()
        persist(preferences, meter)

        assertFalse(preferences.contains(Constants.METER_TENTATIVE))

        RideRecoveryStore.clearRideSession(preferences)

        assertFalse(preferences.contains(Constants.METER_LAST_CONFIRMED))
        assertFalse(preferences.contains(Constants.METER_COUNTERS))
    }

    @Test
    fun legacySessionWithoutMeterKeysRestoresWithoutCrashing() {
        val preferences = FakeSharedPreferences()
        val legacyPointsJson = Gson().toJson(
            listOf(
                LatLng(BASE.lat, BASE.lng),
                LatLng(BASE.lat + 0.0005, BASE.lng)
            )
        )

        preferences.edit(commit = true) {
            putString(Constants.POINTS, legacyPointsJson)
            putString(FeesService.TOTAL_DISTANCE, "55.0")
        }

        val snapshot = RideRecoveryStore.getMeterSnapshot(preferences)

        assertEquals(2, snapshot.confirmedPoints.size)
        assertEquals(55.0, snapshot.billedDistanceMeters, 0.0)
        assertNull(snapshot.lastConfirmed)
        assertNull(snapshot.tentative)
        assertEquals(TripDistanceMeter.Counters(), snapshot.counters)

        val restored = TripDistanceMeter()
        restored.restore(snapshot, elapsedNow = 10_000, wallNow = 10_000)

        assertEquals(55.0, restored.getBilledDistanceMeters(), 0.0)
        assertEquals(2, restored.getConfirmedPoints().size)

        // A further fix must not crash despite the missing anchor (no lastConfirmed/tentative).
        restored.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat + 0.001,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 11_000,
                deliveredAtMs = 11_000,
                isMock = false,
                wallTimeMs = 11_000
            )
        )

        assertTrue(restored.getBilledDistanceMeters() >= 55.0)
    }

    @Test
    fun legacySessionAnchorRejectsTeleportAndBillsPlausibleLeg() {
        val preferences = FakeSharedPreferences()
        val legacyPointsJson = Gson().toJson(
            listOf(
                LatLng(BASE.lat, BASE.lng),
                LatLng(BASE.lat + 0.0005, BASE.lng)
            )
        )

        preferences.edit(commit = true) {
            putString(Constants.POINTS, legacyPointsJson)
            putString(FeesService.TOTAL_DISTANCE, "55.0")
        }

        val snapshot = RideRecoveryStore.getMeterSnapshot(preferences)
        val restored = TripDistanceMeter()
        restored.restore(snapshot, elapsedNow = 10_000, wallNow = 10_000)

        // A teleport right after restore (~3.3 km away, 500 ms later) must still be speed
        // rejected thanks to the rebuilt legacy anchor, instead of being accepted outright
        // because lastConfirmed/tentative were both missing from the legacy snapshot.
        restored.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat + 0.03,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 10_500,
                deliveredAtMs = 10_500,
                isMock = false,
                wallTimeMs = 10_500
            )
        )
        assertEquals(1, restored.getCounters().speed)
        assertEquals(55.0, restored.getBilledDistanceMeters(), 0.0)
        assertEquals(2, restored.getConfirmedPoints().size)

        // A plausible next fix (~55 m further along the same heading) is checked against the
        // rebuilt legacy anchor, accepted, and becomes the new tentative point - not yet billed.
        restored.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat + 0.0010,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 15_000,
                deliveredAtMs = 15_000,
                isMock = false,
                wallTimeMs = 15_000
            )
        )
        assertEquals(55.0, restored.getBilledDistanceMeters(), 0.0)
        assertEquals(2, restored.getConfirmedPoints().size)

        // Confirmed by the fix after it: the leg from the last legacy point is finally billed.
        restored.addFix(
            TripDistanceMeter.Fix(
                lat = BASE.lat + 0.0015,
                lng = BASE.lng,
                accuracyM = 5f,
                fixTimeMs = 20_000,
                deliveredAtMs = 20_000,
                isMock = false,
                wallTimeMs = 20_000
            )
        )
        assertEquals(3, restored.getConfirmedPoints().size)
        assertTrue(restored.getBilledDistanceMeters() > 55.0)
    }

    @Test
    fun missingSessionReturnsEmptySnapshot() {
        val preferences = FakeSharedPreferences()

        val snapshot = RideRecoveryStore.getMeterSnapshot(preferences)

        assertEquals(0.0, snapshot.billedDistanceMeters, 0.0)
        assertTrue(snapshot.confirmedPoints.isEmpty())
        assertNull(snapshot.lastConfirmed)
        assertNull(snapshot.tentative)
        assertEquals(TripDistanceMeter.Counters(), snapshot.counters)
    }
}
