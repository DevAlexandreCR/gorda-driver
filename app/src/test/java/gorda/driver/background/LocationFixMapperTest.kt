package gorda.driver.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationFixMapperTest {

    @Test
    fun fixTimeComesFromElapsedRealtimeNanos() {
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = false,
            hasAccuracy = true,
            accuracyM = 8f,
            elapsedRealtimeNanos = 8_000_000_000L,
            nowElapsedMs = 8_000,
            nowWallMs = 500_000
        )

        assertEquals(8_000L, fix.fixTimeMs)
        assertEquals(8_000L, fix.deliveredAtMs)
    }

    @Test
    fun missingAccuracyMapsToNull() {
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = false,
            hasAccuracy = false,
            accuracyM = 8f,
            elapsedRealtimeNanos = 0L,
            nowElapsedMs = 0,
            nowWallMs = 0
        )

        assertNull(fix.accuracyM)
    }

    @Test
    fun isMockFlagIsPassedThrough() {
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = true,
            hasAccuracy = true,
            accuracyM = 8f,
            elapsedRealtimeNanos = 0L,
            nowElapsedMs = 0,
            nowWallMs = 0
        )

        assertEquals(true, fix.isMock)
    }

    // --- wallTimeMs: device clock, not provider time ---

    @Test
    fun wallTimeIsDerivedFromDeviceClockOffsetByFixAge() {
        // Fix measured at elapsed 8_000ms, delivered "now" at elapsed 10_000ms (2 s old),
        // with the device wall clock reading 500_000 at delivery: the fix's wall time must be
        // the device clock backdated by that same 2 s, not any provider-reported time.
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = false,
            hasAccuracy = true,
            accuracyM = 8f,
            elapsedRealtimeNanos = 8_000_000_000L,
            nowElapsedMs = 10_000,
            nowWallMs = 500_000
        )

        assertEquals(8_000L, fix.fixTimeMs)
        assertEquals(498_000L, fix.wallTimeMs)
    }

    @Test
    fun freshFixHasWallTimeEqualToDeliveryWallClock() {
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = false,
            hasAccuracy = true,
            accuracyM = 8f,
            elapsedRealtimeNanos = 10_000_000_000L,
            nowElapsedMs = 10_000,
            nowWallMs = 777_000
        )

        assertEquals(777_000L, fix.wallTimeMs)
    }

    @Test
    fun negativeAgeIsClampedToZero() {
        // Defensive: a fix whose elapsed time is (unexpectedly) after "now" must not produce a
        // wall time ahead of the delivery clock.
        val fix = LocationFixMapper.toFix(
            lat = 4.65,
            lng = -74.1,
            isMock = false,
            hasAccuracy = true,
            accuracyM = 8f,
            elapsedRealtimeNanos = 12_000_000_000L,
            nowElapsedMs = 10_000,
            nowWallMs = 777_000
        )

        assertEquals(777_000L, fix.wallTimeMs)
    }
}
