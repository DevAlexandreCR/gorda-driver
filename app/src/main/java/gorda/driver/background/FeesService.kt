package gorda.driver.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager
import java.util.concurrent.atomic.AtomicLong
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.google.android.gms.maps.model.LatLng
import com.google.gson.Gson
import gorda.driver.R
import gorda.driver.activity.StartActivity
import gorda.driver.interfaces.RideFees
import gorda.driver.location.LocationHandler
import gorda.driver.utils.Constants
import gorda.driver.utils.MeterSessionPolicy
import gorda.driver.utils.NumberHelper
import gorda.driver.utils.RideRecoveryPolicy
import gorda.driver.utils.RideRecoveryStore
import gorda.driver.utils.ServiceHelper

class FeesService: Service() {

    companion object {
        const val ORIGIN = "ORIGIN"
        const val CURRENT_FEES = "CURRENT_FEES"
        const val FEE_MULTIPLIER = "FEE_MULTIPLIER"
        const val RESUME_RIDE = "RESUME_RIDE"
        const val SERVICE_ID = "SERVICE_ID"
        const val TOTAL_DISTANCE = "TOTAL_DISTANCE"
        const val TRIP_STARTED_AT_SEC = "TRIP_STARTED_AT_SEC"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "FeesServiceChannel"
        private const val UPDATE_INTERVAL = 1000L // Update every second
        private val sessionTokenGenerator = AtomicLong(0)

        /**
         * Single entry point to (re)start [FeesService]: stops a running instance first so the
         * new one always starts from a fresh session token and baseline (design D3). Callers that
         * are bound to the previous instance must unbind before calling this.
         */
        fun launch(context: Context, intent: Intent) {
            if (ServiceHelper.isServiceRunning(context, FeesService::class.java)) {
                context.stopService(Intent(context, FeesService::class.java))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val binder = ChronometerBinder()
    private var meter = TripDistanceMeter()
    private var startTime: Long = 0
    private var name: String = ""
    private var serviceId: String = ""
    private var multiplier = 1.0
    private lateinit var sharedPreferences: SharedPreferences
    private var rideFees: RideFees = RideFees()
    private lateinit var locationHandler: LocationHandler
    private var sessionToken: Long = 0

    // Periodic fee update mechanism
    private val updateHandler = Handler(Looper.getMainLooper())
    private val ticker = MeterTicker(
        post = { runnable, delayMs -> updateHandler.postDelayed(runnable, delayMs) },
        cancel = { runnable -> updateHandler.removeCallbacks(runnable) },
        intervalMs = UPDATE_INTERVAL
    )
    private var feeUpdateCallback: ((Double, Double, Double, Double, Long, Long) -> Unit)? = null

    inner class ChronometerBinder : Binder() {
        fun getService(): FeesService = this@FeesService
        fun getSessionToken(): Long = this@FeesService.sessionToken
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        rideFees = RideFees()
        sessionToken = sessionTokenGenerator.incrementAndGet()
        createNotificationChannel()
        locationHandler = LocationHandler.getInstance(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            val trackedServiceId = RideRecoveryStore.getTrackedServiceId(sharedPreferences)
            val hasRecoverableSession = trackedServiceId != null &&
                RideRecoveryStore.hasRecoverableSession(sharedPreferences, trackedServiceId)

            when (MeterSessionPolicy.resolveNullIntentStart(trackedServiceId, hasRecoverableSession)) {
                MeterSessionPolicy.NullIntentStartAction.STOP -> {
                    Log.w("FeesService", "Null-intent restart with no recoverable session, stopping")
                    stopSelf()
                    return START_NOT_STICKY
                }
                MeterSessionPolicy.NullIntentStartAction.RESTORE -> {
                    // The origin name is not persisted, so the restored notification uses a
                    // generic label instead of the original caller's description.
                    val storedFees = RideRecoveryStore.getRideFeesSnapshot(sharedPreferences)
                    if (!RideRecoveryPolicy.isValidRideFeesSnapshot(storedFees)) {
                        Log.w("FeesService", "Recoverable session for $trackedServiceId has no valid fees snapshot, stopping")
                        stopSelf()
                        return START_NOT_STICKY
                    }

                    serviceId = trackedServiceId!!
                    name = getString(R.string.restored_service_notification_label)
                    rideFees = storedFees!!
                    restoreRideData()
                    startLocationTracking()
                }
            }
        } else {
            name = intent.getStringExtra(ORIGIN) ?: ""
            serviceId = intent.getStringExtra(SERVICE_ID).orEmpty()
            multiplier = intent.getDoubleExtra(FEE_MULTIPLIER, 1.0)
            val resumeRide = intent.getBooleanExtra(RESUME_RIDE, false)

            if (serviceId.isNotBlank()) {
                RideRecoveryStore.attachToService(sharedPreferences, serviceId)
            }

            // Load fees from SharedPreferences with validation
            val storedFees = RideRecoveryStore.getRideFeesSnapshot(sharedPreferences)
            if (storedFees != null) {
                rideFees = storedFees
                Log.d("FeesService", "Loaded fees: base=${rideFees.feesBase}, km=${rideFees.priceKm}, min=${rideFees.priceMin}")
            } else {
                Log.w("FeesService", "No fees found in SharedPreferences, using defaults")
            }

            if (resumeRide && serviceId.isNotBlank() &&
                RideRecoveryStore.hasRecoverableSession(sharedPreferences, serviceId)
            ) {
                restoreRideData()
            } else {
                val tripStartedAtSec = intent.getLongExtra(TRIP_STARTED_AT_SEC, 0L)
                startTime = if (tripStartedAtSec > 0) {
                    SystemClock.elapsedRealtime() -
                        MeterSessionPolicy.elapsedOffsetMs(tripStartedAtSec, System.currentTimeMillis())
                } else {
                    SystemClock.elapsedRealtime()
                }
                meter = TripDistanceMeter()
                saveStartTime()
                RideRecoveryStore.persistMultiplier(sharedPreferences, multiplier)
                persistMeterState()
            }
            startLocationTracking()
        }

        startForeground()
        ticker.start { publishFeeUpdate() }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_ID,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = CHANNEL_ID
                setShowBadge(false)
            }

            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun startForeground() {
        val notificationIntent = Intent(this, StartActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.service_from, name))
            .setSmallIcon(R.drawable.ic_baseline_info_24)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun saveStartTime() {
        if (serviceId.isBlank()) {
            return
        }

        RideRecoveryStore.persistStart(sharedPreferences, serviceId, startTime, multiplier)
    }

    /**
     * Rebuilds the meter from the persisted snapshot (design D4). `TripDistanceMeter.restore`
     * rebuilds the anchor's elapsed time from its wall-clock time, so this is safe across a
     * process/reboot where `SystemClock.elapsedRealtime()` resets. A session persisted before
     * this change (no meter keys, points/distance only) restores through the same snapshot with
     * no anchor/tentative and zero counters - see `RideRecoveryStore.getMeterSnapshot`.
     */
    private fun restoreRideData() {
        startTime = sharedPreferences.getLong(Constants.START_TIME, SystemClock.elapsedRealtime())
        val savedMultiplier = sharedPreferences.getString(Constants.MULTIPLIER, "1.0")?.toDoubleOrNull() ?: 1.0
        multiplier = if (savedMultiplier < 1.0) 1.0 else savedMultiplier

        val snapshot = RideRecoveryStore.getMeterSnapshot(sharedPreferences)
        meter = TripDistanceMeter()
        meter.restore(snapshot, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        Log.d(
            "FeesService",
            "Restored ride data: ${meter.getConfirmedPoints().size} points, distance: ${meter.getBilledDistanceMeters()} m"
        )
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(locationResult: LocationResult) {
            super.onLocationResult(locationResult)
            locationResult.lastLocation?.let { location ->
                addLocationFix(location)
            }
        }
    }

    private fun startLocationTracking() {
        locationHandler.addListener(locationCallback)
        Log.d("FeesService", "Started location tracking")
    }

    private fun stopLocationTracking() {
        locationHandler.removeListener(locationCallback)
        Log.d("FeesService", "Stopped location tracking")
    }

    /**
     * Builds a [TripDistanceMeter.Fix] from the delivered [Location] and delegates to the meter
     * (design D1). `isMock` uses the version-appropriate check. The elapsed/wall clock pair is
     * captured together, right here at delivery, and handed to the pure [LocationFixMapper] -
     * see its doc for why `wallTimeMs` must come from the device clock and not `Location.time`.
     */
    private fun addLocationFix(location: Location) {
        val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }

        val fix = LocationFixMapper.toFix(
            lat = location.latitude,
            lng = location.longitude,
            isMock = isMock,
            hasAccuracy = location.hasAccuracy(),
            accuracyM = location.accuracy,
            elapsedRealtimeNanos = location.elapsedRealtimeNanos,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            nowWallMs = System.currentTimeMillis()
        )

        meter.addFix(fix)
        persistMeterState()
        Log.d(
            "FeesService",
            "Processed location fix. Confirmed points: ${meter.getConfirmedPoints().size}, " +
                "billed distance: ${meter.getBilledDistanceMeters()} m"
        )
    }

    /** Persists the meter's full state in one commit (design D4). */
    private fun persistMeterState() {
        val snapshot = meter.snapshot()
        val pointsJson = Gson().toJson(snapshot.confirmedPoints.map { LatLng(it.lat, it.lng) })
        RideRecoveryStore.persistMeterSnapshot(
            sharedPreferences,
            pointsJson = pointsJson,
            totalDistance = snapshot.billedDistanceMeters,
            lastConfirmed = snapshot.lastConfirmed,
            tentative = snapshot.tentative,
            counters = snapshot.counters
        )
    }

    fun getBaseTime(): Long = startTime

    fun setMultiplier(newMultiplier: Double) {
        this.multiplier = if (newMultiplier < 1.0) 1.0 else newMultiplier
        RideRecoveryStore.persistMultiplier(sharedPreferences, multiplier)
    }

    fun getMultiplier(): Double = multiplier

    fun getTotalFee(): Double {
        val timeFee = getTimeFee()
        val distanceFee = getDistanceFee()
        val baseFee = rideFees.feesBase
        val total = (baseFee + timeFee + distanceFee + rideFees.priceAddFee) * multiplier
        val minFeeWithMultiplier = NumberHelper.roundToMultipleOf500(rideFees.priceMinFee * multiplier)
        val finalFee = maxOf(total, minFeeWithMultiplier)

        return finalFee
    }

    fun getTimeFee(): Double {
        val currentTime = SystemClock.elapsedRealtime()
        val elapsedMinutes = ((currentTime - startTime) / 1000.0 / 60.0)
        return elapsedMinutes * rideFees.priceMin
    }

    fun getDistanceFee(): Double {
        return (getTotalDistance() / 1000) * rideFees.priceKm
    }

    fun getTotalDistance(): Double = meter.getBilledDistanceMeters()

    fun getPoints(): ArrayList<LatLng> = ArrayList(meter.getConfirmedPoints().map { LatLng(it.lat, it.lng) })

    fun getMeterCounters(): TripDistanceMeter.Counters = meter.getCounters()

    /**
     * Confirms the pending tentative point unconditionally, as the trip is ending (design D3),
     * and persists the result. Safe to call even without a pending point.
     */
    fun finishMetering(): TripDistanceMeter.Counters {
        meter.confirmTentative()
        persistMeterState()
        return meter.getCounters()
    }

    override fun onDestroy() {
        ticker.stop()
        updateHandler.removeCallbacksAndMessages(null)
        feeUpdateCallback = null
        stopLocationTracking()
        super.onDestroy()
    }

    fun getElapsedSeconds(): Long {
        return (SystemClock.elapsedRealtime() - startTime) / 1000
    }

    private fun publishFeeUpdate() {
        val totalFee = getTotalFee()
        val timeFee = getTimeFee()
        val distanceFee = getDistanceFee()
        val currentTotalDistance = getTotalDistance()
        val elapsedSeconds = getElapsedSeconds()

        // Pass totalDistance instead of baseFee
        feeUpdateCallback?.invoke(totalFee, timeFee, distanceFee, currentTotalDistance, elapsedSeconds, sessionToken)
    }

    fun setFeeUpdateCallback(callback: (Double, Double, Double, Double, Long, Long) -> Unit) {
        this.feeUpdateCallback = callback
    }
}
