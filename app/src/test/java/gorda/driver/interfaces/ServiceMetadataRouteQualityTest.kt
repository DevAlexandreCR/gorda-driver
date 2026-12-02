package gorda.driver.interfaces

import gorda.driver.background.TripDistanceMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ServiceMetadata.routeQualityFrom] is the pure builder trip end relies on
 * (filter-gps-spikes-in-trip-metering tasks 2.4/2.5, design D5, spec "Route-quality counters are
 * reported at trip end"): it must report the meter's counters when available and omit the whole
 * key, without failing, when they are not.
 */
class ServiceMetadataRouteQualityTest {

    @Test
    fun `counters are carried into client fields when the meter is bound`() {
        val counters = TripDistanceMeter.Counters(
            counted = 400,
            mock = 0,
            accuracy = 3,
            stale = 1,
            speed = 0,
            spike = 1
        )

        val routeQuality = ServiceMetadata.routeQualityFrom(counters)

        assertEquals(400, routeQuality?.client?.counted)
        assertEquals(0, routeQuality?.client?.mock)
        assertEquals(3, routeQuality?.client?.accuracy)
        assertEquals(1, routeQuality?.client?.stale)
        assertEquals(0, routeQuality?.client?.speed)
        assertEquals(1, routeQuality?.client?.spike)
    }

    @Test
    fun `missing counters produce no route_quality value`() {
        val routeQuality = ServiceMetadata.routeQualityFrom(null)

        assertNull(routeQuality)
    }

    @Test
    fun `mock rejections are visible after the fact`() {
        val counters = TripDistanceMeter.Counters(mock = 25)

        val routeQuality = ServiceMetadata.routeQualityFrom(counters)

        assertEquals(25, routeQuality?.client?.mock)
    }
}
