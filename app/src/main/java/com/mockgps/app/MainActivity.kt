package com.mockgps.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusText: TextView
    private lateinit var speedInput: EditText
    private lateinit var startStopBtn: Button
    private lateinit var clearBtn: Button

    private val waypoints = mutableListOf<GeoPoint>()
    private val routeLine = Polyline()
    private var isSimulating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        setContentView(R.layout.activity_main)

        mapView = findViewById(R.id.mapView)
        statusText = findViewById(R.id.statusText)
        speedInput = findViewById(R.id.speedInput)
        startStopBtn = findViewById(R.id.startStopBtn)
        clearBtn = findViewById(R.id.clearBtn)

        requestPermissionsIfNeeded()
        setupMap()

        startStopBtn.setOnClickListener {
            if (!isSimulating) {
                startSimulation()
            } else {
                stopSimulation()
            }
        }

        clearBtn.setOnClickListener {
            stopSimulation()
            waypoints.clear()
            routeLine.setPoints(emptyList())
            mapView.overlays.removeAll { it is Marker }
            mapView.invalidate()
            statusText.text = "Маршрутът е изчистен. Докосни картата за нови точки."
        }
    }

    private fun setupMap() {
        mapView.setTileSource(TileSourceFactory.MAPNIK)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(14.0)
        mapView.controller.setCenter(GeoPoint(42.6977, 23.3219))

        mapView.overlays.add(routeLine)

        val tapOverlay = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                addWaypoint(p)
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean = false
        })
        mapView.overlays.add(tapOverlay)
    }

    private fun addWaypoint(point: GeoPoint) {
        waypoints.add(point)
        val marker = Marker(mapView).apply {
            position = point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = "Точка ${waypoints.size}"
        }
        mapView.overlays.add(marker)
        routeLine.setPoints(waypoints)
        mapView.invalidate()
        statusText.text = "Добавени точки: ${waypoints.size}"
    }

    private fun startSimulation() {
        if (waypoints.size < 2) {
            Toast.makeText(this, "Добави поне 2 точки на картата", Toast.LENGTH_SHORT).show()
            return
        }

        val speedKmh = speedInput.text.toString().toDoubleOrNull() ?: 30.0
        val lats = waypoints.map { it.latitude }.toDoubleArray()
        val lons = waypoints.map { it.longitude }.toDoubleArray()

        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_START
            putExtra("lats", lats)
            putExtra("lons", lons)
            putExtra("speedKmh", speedKmh)
        }

        ContextCompat.startForegroundService(this, intent)
        isSimulating = true
        startStopBtn.text = "Стоп"
        statusText.text = "Симулацията е активна ($speedKmh km/h)"
    }

    private fun stopSimulation() {
        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP
        }
        startService(intent)
        isSimulating = false
        startStopBtn.text = "Старт"
        statusText.text = "Симулацията е спряна. Точки: ${waypoints.size}"
    }

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        mapView.onPause()
    }
}
