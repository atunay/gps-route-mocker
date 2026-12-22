package com.mockgps.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

data class CarState(
    val lat: Double,
    val lon: Double,
    val bearing: Float,
    val speedKmh: Float,
    val isPaused: Boolean,
    val isUserPaused: Boolean,
    val progressPercent: Int,
    val finished: Boolean = false
)

class MockLocationService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "ACTION_TOGGLE_PAUSE"
        private const val CHANNEL_ID = "mock_gps_channel"
        val carState = MutableStateFlow<CarState?>(null)
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var simJob: Job? = null
    private lateinit var locationManager: LocationManager
    private val userPaused = AtomicBoolean(false)
    private val activeProviders = mutableListOf<String>()

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val lats = intent.getDoubleArrayExtra("lats") ?: return START_NOT_STICKY
                val lons = intent.getDoubleArrayExtra("lons") ?: return START_NOT_STICKY
                val pauses = intent.getIntArrayExtra("pauses") ?: IntArray(lats.size)
                val speedKmh = intent.getDoubleExtra("speedKmh", 50.0)
                userPaused.set(false)
                startForegroundService()
                startMocking(lats, lons, pauses, speedKmh)
            }
            ACTION_TOGGLE_PAUSE -> {
                userPaused.set(!userPaused.get())
            }
            ACTION_STOP -> {
                stopMocking()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundService() {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MockGPS Route")
            .setContentText("Симулацията на GPS локация е активна")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupTestProviders(): Boolean {
        activeProviders.clear()
        val providersToTry = mutableListOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            providersToTry.add(LocationManager.FUSED_PROVIDER)
        }

        var securityFailed = false
        for (provider in providersToTry) {
            try {
                try {
                    locationManager.removeTestProvider(provider)
                } catch (_: Exception) {}

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val props = ProviderProperties.Builder()
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build()
                    locationManager.addTestProvider(provider, props)
                } else {
                    @Suppress("DEPRECATION")
                    locationManager.addTestProvider(
                        provider, false, false, false, false,
                        true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE
                    )
                }
                locationManager.setTestProviderEnabled(provider, true)
                activeProviders.add(provider)
            } catch (e: SecurityException) {
                securityFailed = true
            } catch (_: Exception) {
            }
        }

        if (activeProviders.isEmpty()) {
            if (securityFailed) {
                showToast("Избери MockGPS Route в Опции за програмисти -> Фиктивно местоположение!")
            } else {
                showToast("Неуспешно стартиране на mock локация")
            }
            return false
        }
        return true
    }

    private fun startMocking(lats: DoubleArray, lons: DoubleArray, pauses: IntArray, speedKmh: Double) {
        simJob?.cancel()
        if (lats.isEmpty() || !setupTestProviders()) {
            stopSelf()
            return
        }

        val intervalMs = 500L

        // Режим за само 1 точка (статична локация)
        if (lats.size == 1) {
            simJob = scope.launch {
                while (isActive) {
                    pushLocation(lats[0], lons[0], 0f, 0f)
                    carState.value = CarState(lats[0], lons[0], 0f, 0f, false, false, 100, true)
                    delay(intervalMs)
                }
            }
            return
        }

        val speedMs = (speedKmh / 3.6).coerceAtLeast(0.5)
        val stepDist = speedMs * (intervalMs / 1000.0)

        var totalDist = 0.0
        for (i in 0 until lats.size - 1) {
            totalDist += makeGeoLoc(lats[i], lons[i]).distanceTo(makeGeoLoc(lats[i + 1], lons[i + 1])).toDouble()
        }

        simJob = scope.launch {
            var traveledDist = 0.0

            if (pauses[0] > 0) {
                holdAtPoint(lats[0], lons[0], pauses[0], intervalMs, 0)
            }

            var idx = 0
            var distAlongSeg = 0.0

            while (idx < lats.size - 1 && isActive) {
                val p1 = makeGeoLoc(lats[idx], lons[idx])
                val p2 = makeGeoLoc(lats[idx + 1], lons[idx + 1])
                val segDist = p1.distanceTo(p2).toDouble()
                val bearing = p1.bearingTo(p2)

                if (segDist < 0.1) {
                    idx++
                    distAlongSeg = 0.0
                    val pct = calcPercent(traveledDist, totalDist)
                    if (pauses[idx] > 0) {
                        holdAtPoint(lats[idx], lons[idx], pauses[idx], intervalMs, pct)
                    }
                    continue
                }

                val fraction = (distAlongSeg / segDist).coerceIn(0.0, 1.0)
                val curLat = lats[idx] + (lats[idx + 1] - lats[idx]) * fraction
                val curLon = lons[idx] + (lons[idx + 1] - lons[idx]) * fraction
                val pct = calcPercent(traveledDist, totalDist)

                // Ако потребителят е натиснал Пауза — задържаме на текущата позиция
                if (userPaused.get()) {
                    pushLocation(curLat, curLon, 0f, bearing)
                    carState.value = CarState(curLat, curLon, bearing, 0f, true, true, pct, false)
                    delay(intervalMs)
                    continue
                }

                pushLocation(curLat, curLon, speedMs.toFloat(), bearing)
                carState.value = CarState(curLat, curLon, bearing, speedKmh.toFloat(), false, false, pct, false)
                delay(intervalMs)

                var remaining = stepDist
                while (remaining > 0.0 && idx < lats.size - 1 && isActive) {
                    val curP1 = makeGeoLoc(lats[idx], lons[idx])
                    val curP2 = makeGeoLoc(lats[idx + 1], lons[idx + 1])
                    val curSegDist = curP1.distanceTo(curP2).toDouble()
                    val distLeft = curSegDist - distAlongSeg

                    if (remaining < distLeft) {
                        distAlongSeg += remaining
                        traveledDist += remaining
                        remaining = 0.0
                    } else {
                        remaining -= distLeft
                        traveledDist += distLeft
                        idx++
                        distAlongSeg = 0.0
                        if (pauses[idx] > 0) {
                            val pausePct = calcPercent(traveledDist, totalDist)
                            holdAtPoint(lats[idx], lons[idx], pauses[idx], intervalMs, pausePct)
                            remaining = 0.0
                        }
                    }
                }
            }

            // След достигане на последната точка — остава там и продължава да излъчва
            while (isActive) {
                pushLocation(lats.last(), lons.last(), 0f, 0f)
                carState.value = CarState(lats.last(), lons.last(), 0f, 0f, false, false, 100, true)
                delay(intervalMs)
            }
        }
    }

    private fun calcPercent(traveled: Double, total: Double): Int {
        if (total <= 0.0) return 100
        return ((traveled / total) * 100.0).toInt().coerceIn(0, 100)
    }

    private suspend fun holdAtPoint(lat: Double, lon: Double, seconds: Int, intervalMs: Long, pct: Int) {
        val ticks = ((seconds * 1000L) / intervalMs).toInt().coerceAtLeast(1)
        var t = 0
        while (t < ticks && currentCoroutineContext().isActive) {
            pushLocation(lat, lon, 0f, 0f)
            val isManual = userPaused.get()
            carState.value = CarState(lat, lon, 0f, 0f, true, isManual, pct, false)
            delay(intervalMs)
            if (!isManual) t++
        }
    }

    private fun makeGeoLoc(lat: Double, lon: Double): Location {
        return Location(LocationManager.GPS_PROVIDER).apply {
            latitude = lat
            longitude = lon
        }
    }

    private fun pushLocation(lat: Double, lon: Double, speed: Float, bearing: Float) {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtimeNanos()
        for (provider in activeProviders) {
            val loc = Location(provider).apply {
                latitude = lat
                longitude = lon
                altitude = 550.0
                accuracy = 3.0f
                verticalAccuracyMeters = 3.0f
                speedAccuracyMetersPerSecond = 0.5f
                bearingAccuracyDegrees = 5.0f
                this.speed = speed
                this.bearing = bearing
                time = now
                elapsedRealtimeNanos = elapsed
            }
            try {
                locationManager.setTestProviderLocation(provider, loc)
            } catch (_: Exception) {}
        }
    }

    private fun stopMocking() {
        simJob?.cancel()
        userPaused.set(false)
        carState.value = null
        for (provider in activeProviders) {
            try {
                locationManager.removeTestProvider(provider)
            } catch (_: Exception) {}
        }
        activeProviders.clear()
    }

    private fun showToast(msg: String) {
        CoroutineScope(Dispatchers.Main).launch {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Mock GPS Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        stopMocking()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
