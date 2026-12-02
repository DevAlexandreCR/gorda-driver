package gorda.driver.repositories

import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.Query
import com.google.firebase.database.ValueEventListener
import gorda.driver.BuildConfig
import gorda.driver.interfaces.RouteQuality
import gorda.driver.interfaces.ServiceMetadata
import gorda.driver.models.Service
import gorda.driver.services.firebase.Auth
import gorda.driver.services.firebase.Database
import gorda.driver.services.masterData.MasterDataApiService
import gorda.driver.services.retrofit.DriverAppRequestRunner
import gorda.driver.services.retrofit.MasterDataRetrofit
import gorda.driver.ui.service.ServiceEventListener
import gorda.driver.ui.service.ServicesEventListener
import gorda.driver.utils.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Serializable

object ServiceRepository {

    internal enum class StartTransitionValidation {
        VALID,
        SERVICE_MISSING,
        WRONG_DRIVER,
        NOT_IN_PROGRESS,
        ALREADY_STARTED,
        ALREADY_TERMINATED
    }

    internal enum class EndTransitionValidation {
        VALID,
        SERVICE_MISSING,
        WRONG_DRIVER,
        NOT_IN_PROGRESS,
        NOT_STARTED,
        ALREADY_TERMINATED
    }

    data class StartTransitionPayload(
        val startedAt: Long
    )

    data class EndTransitionPayload(
        val endedAt: Long,
        val route: String,
        val tripDistance: Int,
        val tripFee: Int?,
        val multiplier: Double,
        val routeQuality: RouteQuality? = null
    )

    fun observePendingServices(listener: ServicesEventListener): ServiceObserverHandle {
        val query = pendingServicesQuery()
        query.addValueEventListener(listener)

        return ServiceObserverHandle {
            query.removeEventListener(listener)
        }
    }

    fun observeExactService(
        serviceId: String,
        listener: ServiceEventListener,
        onClosed: () -> Unit = {}
    ): ServiceObserverHandle {
        val ref = Database.dbServices().child(serviceId)
        ref.keepSynced(true)
        listener.setRef(ref)
        listener.setOnClosed(onClosed)
        ref.addValueEventListener(listener)

        return ServiceObserverHandle {
            ref.removeEventListener(listener)
            ref.keepSynced(false)
        }
    }

    fun observeCurrentService(listener: ServiceEventListener): ServiceObserverHandle {
        val driverId = Auth.getCurrentUserUUID() ?: return ServiceObserverHandle.empty()
        val pointerRef = Database.dbDriversAssigned().child(driverId)
        return observeServicePointer(pointerRef, listener)
    }

    fun observeConnectionService(listener: ServiceEventListener): ServiceObserverHandle {
        val driverId = Auth.getCurrentUserUUID() ?: return ServiceObserverHandle.empty()
        val pointerRef = Database.dbServiceConnections().child(driverId)
        return observeServicePointer(pointerRef, listener)
    }

    fun getCurrentServiceObservation(): Task<ServiceObservationResult> {
        val driverId = Auth.getCurrentUserUUID() ?: return Tasks.forResult(ServiceObservationResult.Missing)
        return getServicePointerObservation(Database.dbDriversAssigned().child(driverId))
    }

    fun getConnectionServiceObservation(): Task<ServiceObservationResult> {
        val driverId = Auth.getCurrentUserUUID() ?: return Tasks.forResult(ServiceObservationResult.Missing)
        return getServicePointerObservation(Database.dbServiceConnections().child(driverId))
    }

    fun validateAssignment(serviceId: String): Task<Boolean> {
        val taskCompletionSource = TaskCompletionSource<Boolean>()
        val currentUserId = Auth.getCurrentUserUUID()
        if (currentUserId == null) {
            taskCompletionSource.setResult(false)
            return taskCompletionSource.task
        }

        Database.dbServices().child(serviceId).child(Service.DRIVER_ID)
            .get().addOnSuccessListener { snapshot ->
                if (snapshot.exists()) {
                    val driverId = snapshot.value as? String
                    taskCompletionSource.setResult(driverId == currentUserId)
                } else {
                    taskCompletionSource.setResult(false)
                }
            }.addOnFailureListener { e -> taskCompletionSource.setException(e) }

        return taskCompletionSource.task
    }

    fun updateMetadata(serviceId: String, metadata: ServiceMetadata, status: String): Task<Void> {
        val updates = hashMapOf<String, Any>(
            "metadata" to metadata,
            "status" to status
        )

        val taskMetadata = Database.dbServices().child(serviceId).updateChildren(updates)

        return Tasks.whenAll(taskMetadata)
    }

    fun addApplicant(id: String, driverId: String, distance: Int, time: Int, connection: String? = null): Task<Void> {
        return Database.dbServices().child(id).child(Service.APPLICANTS).child(driverId).setValue(object: Serializable {
            val distance = distance
            val time = time
            val connection = connection
        })
    }

    fun cancelApply(id: String, driverId: String): Task<Void> {
        return Database.dbServices().child(id).child(Service.APPLICANTS).child(driverId)
            .removeValue()
    }

    fun validateServiceForApply(serviceId: String, driverId: String): Task<Service> {
        val taskCompletionSource = TaskCompletionSource<Service>()

        Database.dbServices().child(serviceId).get()
            .addOnSuccessListener { snapshot ->
                if (!snapshot.exists()) {
                    taskCompletionSource.setException(Exception("Service does not exist"))
                    return@addOnSuccessListener
                }

                val service = snapshot.getValue(Service::class.java)
                if (service == null) {
                    taskCompletionSource.setException(Exception("Service data is invalid"))
                    return@addOnSuccessListener
                }

                if (service.driver_id != null && service.driver_id!!.isNotEmpty()) {
                    taskCompletionSource.setException(Exception("Service already has a driver assigned"))
                    return@addOnSuccessListener
                }

                if (service.status != Service.STATUS_PENDING) {
                    taskCompletionSource.setException(Exception("Service is no longer available"))
                    return@addOnSuccessListener
                }

                if (isDirectedToAnotherDriver(service, driverId)) {
                    taskCompletionSource.setException(Exception("Service is directed to another driver"))
                    return@addOnSuccessListener
                }

                taskCompletionSource.setResult(service)
            }
            .addOnFailureListener { e ->
                taskCompletionSource.setException(e)
            }

        return taskCompletionSource.task
    }

    fun validateServiceForStart(serviceId: String, driverId: String): Task<Service> {
        val taskCompletionSource = TaskCompletionSource<Service>()

        Database.dbServices().child(serviceId).get()
            .addOnSuccessListener { snapshot ->
                val service = if (snapshot.exists()) {
                    snapshot.getValue(Service::class.java)?.apply {
                        id = snapshot.key.orEmpty()
                    }
                } else {
                    null
                }

                when (validateStartTransition(service, driverId)) {
                    StartTransitionValidation.VALID -> {
                        taskCompletionSource.setResult(service!!)
                    }
                    StartTransitionValidation.SERVICE_MISSING -> {
                        taskCompletionSource.setException(IllegalStateException("Service does not exist"))
                    }
                    StartTransitionValidation.WRONG_DRIVER -> {
                        taskCompletionSource.setException(IllegalStateException("Service belongs to another driver"))
                    }
                    StartTransitionValidation.NOT_IN_PROGRESS -> {
                        taskCompletionSource.setException(IllegalStateException("Service is no longer in progress"))
                    }
                    StartTransitionValidation.ALREADY_STARTED -> {
                        taskCompletionSource.setException(IllegalStateException("Trip already started"))
                    }
                    StartTransitionValidation.ALREADY_TERMINATED -> {
                        taskCompletionSource.setException(IllegalStateException("Service already terminated"))
                    }
                }
            }
            .addOnFailureListener { exception ->
                taskCompletionSource.setException(exception)
            }

        return taskCompletionSource.task
    }

    fun validateObservedServiceForStart(service: Service?, driverId: String): Result<Service> {
        return when (validateStartTransition(service, driverId)) {
            StartTransitionValidation.VALID -> Result.success(service!!)
            StartTransitionValidation.SERVICE_MISSING -> Result.failure(IllegalStateException("Service does not exist"))
            StartTransitionValidation.WRONG_DRIVER -> Result.failure(IllegalStateException("Service belongs to another driver"))
            StartTransitionValidation.NOT_IN_PROGRESS -> Result.failure(IllegalStateException("Service is no longer in progress"))
            StartTransitionValidation.ALREADY_STARTED -> Result.failure(IllegalStateException("Trip already started"))
            StartTransitionValidation.ALREADY_TERMINATED -> Result.failure(IllegalStateException("Service already terminated"))
        }
    }

    fun validateServiceForEnd(serviceId: String, driverId: String): Task<Service> {
        val taskCompletionSource = TaskCompletionSource<Service>()

        Database.dbServices().child(serviceId).get()
            .addOnSuccessListener { snapshot ->
                val service = if (snapshot.exists()) {
                    snapshot.getValue(Service::class.java)?.apply {
                        id = snapshot.key.orEmpty()
                    }
                } else {
                    null
                }

                when (validateEndTransition(service, driverId)) {
                    EndTransitionValidation.VALID -> {
                        taskCompletionSource.setResult(service!!)
                    }
                    EndTransitionValidation.SERVICE_MISSING -> {
                        taskCompletionSource.setException(IllegalStateException("Service does not exist"))
                    }
                    EndTransitionValidation.WRONG_DRIVER -> {
                        taskCompletionSource.setException(IllegalStateException("Service belongs to another driver"))
                    }
                    EndTransitionValidation.NOT_IN_PROGRESS -> {
                        taskCompletionSource.setException(IllegalStateException("Service is no longer in progress"))
                    }
                    EndTransitionValidation.NOT_STARTED -> {
                        taskCompletionSource.setException(IllegalStateException("Trip has not started yet"))
                    }
                    EndTransitionValidation.ALREADY_TERMINATED -> {
                        taskCompletionSource.setException(IllegalStateException("Service already terminated"))
                    }
                }
            }
            .addOnFailureListener { exception ->
                taskCompletionSource.setException(exception)
            }

        return taskCompletionSource.task
    }

    fun validateObservedServiceForEnd(service: Service?, driverId: String): Result<Service> {
        return when (validateEndTransition(service, driverId)) {
            EndTransitionValidation.VALID -> Result.success(service!!)
            EndTransitionValidation.SERVICE_MISSING -> Result.failure(IllegalStateException("Service does not exist"))
            EndTransitionValidation.WRONG_DRIVER -> Result.failure(IllegalStateException("Service belongs to another driver"))
            EndTransitionValidation.NOT_IN_PROGRESS -> Result.failure(IllegalStateException("Service is no longer in progress"))
            EndTransitionValidation.NOT_STARTED -> Result.failure(IllegalStateException("Trip has not started yet"))
            EndTransitionValidation.ALREADY_TERMINATED -> Result.failure(IllegalStateException("Service already terminated"))
        }
    }

    fun submitTripStart(service: Service, payload: StartTransitionPayload): Task<Void> {
        val metadata = service.metadata.copy(start_trip_at = payload.startedAt)
        return updateMetadata(service.id, metadata, service.status)
    }

    fun submitTripEnd(service: Service, payload: EndTransitionPayload): Task<Void> {
        val metadata = service.metadata.copy(
            end_trip_at = payload.endedAt,
            route = payload.route,
            trip_distance = payload.tripDistance,
            trip_fee = payload.tripFee,
            trip_multiplier = payload.multiplier,
            route_quality = payload.routeQuality
        )
        return updateMetadata(service.id, metadata, Service.STATUS_TERMINATED)
    }

    fun onStatusChange(serviceId: String, listener: ValueEventListener) {
        getStatusReference(serviceId).addValueEventListener(listener)
    }

    fun getStatusReference(serviceId: String): DatabaseReference {
        return Database.dbServices().child(serviceId).child(Service.STATUS)
    }

    internal fun isDirectedToAnotherDriver(service: Service, driverId: String): Boolean {
        return !service.directed_to.isNullOrEmpty() && service.directed_to != driverId
    }

    internal fun validateStartTransition(
        service: Service?,
        driverId: String
    ): StartTransitionValidation {
        service ?: return StartTransitionValidation.SERVICE_MISSING

        if (service.status == Service.STATUS_TERMINATED) {
            return StartTransitionValidation.ALREADY_TERMINATED
        }

        if (service.driver_id != driverId) {
            return StartTransitionValidation.WRONG_DRIVER
        }

        if (!service.isInProgress()) {
            return StartTransitionValidation.NOT_IN_PROGRESS
        }

        if (service.metadata.start_trip_at != null) {
            return StartTransitionValidation.ALREADY_STARTED
        }

        return StartTransitionValidation.VALID
    }

    internal fun validateEndTransition(
        service: Service?,
        driverId: String
    ): EndTransitionValidation {
        service ?: return EndTransitionValidation.SERVICE_MISSING

        if (service.status == Service.STATUS_TERMINATED) {
            return EndTransitionValidation.ALREADY_TERMINATED
        }

        if (service.driver_id != driverId) {
            return EndTransitionValidation.WRONG_DRIVER
        }

        if (!service.isInProgress()) {
            return EndTransitionValidation.NOT_IN_PROGRESS
        }

        if (service.metadata.start_trip_at == null) {
            return EndTransitionValidation.NOT_STARTED
        }

        return EndTransitionValidation.VALID
    }

    private fun pendingServicesQuery(): Query {
        return Database.dbServices()
            .orderByChild(Service.STATUS)
            .equalTo(Service.STATUS_PENDING)
            .limitToLast(Constants.PENDING_SERVICES_LIMIT)
    }

    private fun observeServicePointer(
        pointerRef: DatabaseReference,
        listener: ServiceEventListener
    ): ServiceObserverHandle {
        pointerRef.keepSynced(true)
        val pointerObserver = ServicePointerObserver(
            observeService = { serviceId, onClosed ->
                observeExactService(serviceId, listener, onClosed)
            },
            onMissing = { listener.setMissing() }
        )

        val valueEventListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                pointerObserver.onPointerChanged(snapshot.getValue(String::class.java))
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e(this.javaClass.toString(), error.message)
                pointerObserver.onPointerChanged(null)
            }
        }

        pointerRef.addValueEventListener(valueEventListener)

        return ServiceObserverHandle {
            pointerRef.removeEventListener(valueEventListener)
            pointerRef.keepSynced(false)
            pointerObserver.dispose()
        }
    }

    private fun getServicePointerObservation(pointerRef: DatabaseReference): Task<ServiceObservationResult> {
        val taskCompletionSource = TaskCompletionSource<ServiceObservationResult>()

        pointerRef.get()
            .addOnSuccessListener { pointerSnapshot ->
                val serviceId = pointerSnapshot.getValue(String::class.java)
                if (serviceId.isNullOrBlank()) {
                    taskCompletionSource.setResult(ServiceObservationResult.Missing)
                    return@addOnSuccessListener
                }

                Database.dbServices().child(serviceId).get()
                    .addOnSuccessListener { serviceSnapshot ->
                        taskCompletionSource.setResult(
                            ServiceObservationResult.fromSnapshot(serviceSnapshot)
                        )
                    }
                    .addOnFailureListener { exception ->
                        taskCompletionSource.setException(exception)
                    }
            }
            .addOnFailureListener { exception ->
                taskCompletionSource.setException(exception)
            }

        return taskCompletionSource.task
    }

    fun getHistoryFromDriver(): Task<MutableList<Service>> {
        val taskCompletionSource = TaskCompletionSource<MutableList<Service>>()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val service = MasterDataRetrofit.getRetrofit()
                    .create(MasterDataApiService::class.java)
                val response = DriverAppRequestRunner.execute("/driver-app/me/history") { authorization ->
                    service.getDriverHistory(authorization)
                }

                withContext(Dispatchers.Main) {
                    val services = response.body()?.data?.services?.toMutableList() ?: mutableListOf()
                    taskCompletionSource.setResult(services)
                }
            } catch (exception: Exception) {
                Log.e(
                    ServiceRepository::class.java.toString(),
                    "History request failed baseUrl=${BuildConfig.BASE_URL} hasCurrentUser=${Auth.isUserSignedIn()}",
                    exception
                )
                withContext(Dispatchers.Main) {
                    taskCompletionSource.setException(exception)
                }
            }
        }

        return taskCompletionSource.task
    }
}
