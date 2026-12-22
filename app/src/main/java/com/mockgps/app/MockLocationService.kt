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

class MockLocationService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        private const val CHANNEL_ID = "mock_gps_channel"
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var simJob: Job? = null
    private lateinit var locationManager: LocationManager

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
                val speedKmh = intent.getDoubleExtra("speedKmh", 30.0)
                startForegroundService()
                startMocking(lats, lons, speedKmh)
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
            .setContentText("Симулацията на GPS маршрут е активна")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupTestProvider(): Boolean {
        val provider = LocationManager.GPS_PROVIDER
        return try {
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
            true
        } catch (e: SecurityException) {
            HandlerToast("Избери MockGPS Route в Опции за програмисти -> Фиктивно местоположение!")
            false
        } catch (e: Exception) {
            HandlerToast("Грешка: ${e.message}")
            false
        }
    }

    private fun startMocking(lats: DoubleArray, lons: DoubleArray, speedKmh: Double) {
        simJob?.cancel()
        if (!setupTestProvider()) {
            stopSelf()
            return
        }

        val speedMs = (speedKmh / 3.6).coerceAtLeast(0.5)
        val intervalMs = 500L

        simJob = scope.launch {
            for (i in 0 until lats.size - 1) {
                val startLoc = Location(LocationManager.GPS_PROVIDER).apply {
                    latitude = lats[i]
                    longitude = lons[i]
                }
                val endLoc = Location(LocationManager.GPS_PROVIDER).apply {
                    latitude = lats[i + 1]
                    longitude = lons[i + 1]
                }

                val distance = startLoc.distanceTo(endLoc)
                val bearing = startLoc.bearingTo(endLoc)
                val durationSec = distance / speedMs
                val steps = ((durationSec * 1000) / intervalMs).toInt().coerceAtLeast(1)

                for (step in 0..steps) {
                    if (!isActive) return@launch
                    val fraction = step.toDouble() / steps
                    val curLat = lats[i] + (lats[i + 1] - lats[i]) * fraction
                    val curLon = lons[i] + (lons[i + 1] - lons[i]) * fraction

                    pushLocation(curLat, curLon, speedMs.toFloat(), bearing)
                    delay(intervalMs)
                }
            }
        }
    }

    private fun pushLocation(lat: Double, lon: Double, speed: Float, bearing: Float) {
        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = lat
            longitude = lon
            altitude = 550.0
            accuracy = 3.0f
            this.speed = speed
            this.bearing = bearing
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        try {
            locationManager.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc)
        } catch (_: Exception) {}
    }

    private fun stopMocking() {
        simJob?.cancel()
        try {
            locationManager.removeTestProvider(LocationManager.GPS_PROVIDER)
        } catch (_: Exception) {}
    }

    private fun HandlerToast(msg: String) {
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
