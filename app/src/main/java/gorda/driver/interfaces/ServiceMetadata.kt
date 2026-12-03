package gorda.driver.interfaces

import com.google.android.gms.maps.model.LatLng
import com.google.firebase.database.IgnoreExtraProperties
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import gorda.driver.background.TripDistanceMeter
import java.io.Serializable

/**
 * Client-reported route-quality counters (filter-gps-spikes-in-trip-metering design D5). Mirrors
 * [TripDistanceMeter.Counters] one-to-one; kept as a separate type (rather than reusing the meter's
 * own class) so this metadata model has no runtime dependency beyond plain values, matching
 * [ServiceMetadata] itself.
 */
data class RouteQualityClientCounters(
    @SerializedName("counted") var counted: Int = 0,
    @SerializedName("mock") var mock: Int = 0,
    @SerializedName("accuracy") var accuracy: Int = 0,
    @SerializedName("stale") var stale: Int = 0,
    @SerializedName("speed") var speed: Int = 0,
    @SerializedName("spike") var spike: Int = 0
) : Serializable

/**
 * `metadata.route_quality` contract (design D5). The app only ever sets [client]; the
 * server-measured `spikes`/`spike_excess_m` fields exist only in the Postgres history row and are
 * never written by the driver app.
 */
data class RouteQuality(
    @SerializedName("client") var client: RouteQualityClientCounters? = null
) : Serializable

@IgnoreExtraProperties
data class ServiceMetadata(
    @SerializedName("arrived_at") var arrived_at: Long? = null,
    @SerializedName("start_trip_at") var start_trip_at: Long? = null,
    @SerializedName("end_trip_at") var end_trip_at: Long? = null,
    @SerializedName("trip_distance") var trip_distance: Int? = 0,
    @SerializedName("trip_fee") var trip_fee: Int? = 0,
    @SerializedName("trip_multiplier") var trip_multiplier: Double? = 1.0,
    @SerializedName("route") var route: String? = null,
    @SerializedName("route_quality") var route_quality: RouteQuality? = null
): Serializable {

    companion object {
        fun serializeRoute(points: ArrayList<LatLng>): String {
            val serializedMap = HashMap<Int, HashMap<String, Double>>()
            for ((index, latLng) in points.withIndex()) {
                serializedMap[index] = serializeLatLng(latLng)
            }

            return Gson().toJson(serializedMap)
        }

        private fun serializeLatLng(latLng: LatLng): HashMap<String, Double> {
            val map = HashMap<String, Double>()
            map["lat"] = latLng.latitude
            map["lng"] = latLng.longitude
            return map
        }

        /**
         * Builds the `route_quality` value to report at trip end (design D5; spec "Route-quality
         * counters are reported at trip end"). Returns null when [counters] is unavailable (the
         * meter/`FeesService` binding was not there), so the trip-end write simply omits the key
         * rather than failing or blocking completion.
         */
        fun routeQualityFrom(counters: TripDistanceMeter.Counters?): RouteQuality? {
            counters ?: return null
            return RouteQuality(
                client = RouteQualityClientCounters(
                    counted = counters.counted,
                    mock = counters.mock,
                    accuracy = counters.accuracy,
                    stale = counters.stale,
                    speed = counters.speed,
                    spike = counters.spike
                )
            )
        }
    }
}