package com.mockgps.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.net.HttpURLConnection
import java.net.URL

data class Waypoint(
    val point: GeoPoint,
    var pauseSeconds: Int = 0
)

data class RoutePoint(
    val lat: Double,
    val lon: Double,
    val pauseSeconds: Int = 0
)

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusText: TextView
    private lateinit var speedInput: EditText
    private lateinit var startStopBtn: Button
    private lateinit var pauseResumeBtn: Button
    private lateinit var menuBtn: Button

    private val waypoints = mutableListOf<Waypoint>()
    private var calculatedRoute = mutableListOf<RoutePoint>()
    private val routeLine = Polyline()
    private var carMarker: Marker? = null

    private var followRoads = true
    private var isSimulating = false
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var routeJob: Job? = null

    private val prefsName = "mock_gps_routes_prefs"
    private val routesKey = "saved_routes_json"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        setContentView(R.layout.activity_main)

        mapView = findViewById(R.id.mapView)
        statusText = findViewById(R.id.statusText)
        speedInput = findViewById(R.id.speedInput)
        startStopBtn = findViewById(R.id.startStopBtn)
        pauseResumeBtn = findViewById(R.id.pauseResumeBtn)
        menuBtn = findViewById(R.id.menuBtn)

        requestPermissionsIfNeeded()
        setupMap()
        observeCarPosition()

        menuBtn.setOnClickListener { showMainMenu() }

        pauseResumeBtn.setOnClickListener {
            val intent = Intent(this, MockLocationService::class.java).apply {
                action = MockLocationService.ACTION_TOGGLE_PAUSE
            }
            startService(intent)
        }

        startStopBtn.setOnClickListener {
            if (!isSimulating) {
                startSimulation()
            } else {
                stopSimulation()
            }
        }
    }

    private fun observeCarPosition() {
        uiScope.launch {
            MockLocationService.carState.collectLatest { state ->
                if (state == null) {
                    carMarker?.let { mapView.overlays.remove(it) }
                    carMarker = null
                    pauseResumeBtn.visibility = View.GONE
                    mapView.invalidate()
                    return@collectLatest
                }

                val pos = GeoPoint(state.lat, state.lon)
                if (carMarker == null) {
                    carMarker = Marker(mapView).apply {
                        icon = createCarIcon()
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        infoWindow = null
                    }
                    mapView.overlays.add(carMarker)
                }
                carMarker?.position = pos
                mapView.invalidate()

                when {
                    state.finished -> {
                        pauseResumeBtn.visibility = View.GONE
                        startStopBtn.text = "Стоп"
                        statusText.text = if (calculatedRoute.size == 1) {
                            "📍 Фиксирана локация (активна)"
                        } else {
                            "🏁 На финала (задържа позиция)"
                        }
                    }
                    state.isUserPaused -> {
                        pauseResumeBtn.visibility = View.VISIBLE
                        pauseResumeBtn.text = "Продължи"
                        statusText.text = "⏸ Пауза | ${state.progressPercent}%"
                    }
                    state.isPaused -> {
                        pauseResumeBtn.visibility = View.VISIBLE
                        pauseResumeBtn.text = "Пауза"
                        statusText.text = "⏱ Престой на точка | ${state.progressPercent}%"
                    }
                    else -> {
                        pauseResumeBtn.visibility = View.VISIBLE
                        pauseResumeBtn.text = "Пауза"
                        statusText.text = "🚗 ${state.progressPercent}% | ${state.speedKmh.toInt()} km/h"
                    }
                }
            }
        }
    }

    private fun createCarIcon(): BitmapDrawable {
        val size = 44
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2962FF")
            style = Paint.Style.FILL
        }

        val cx = size / 2f
        val cy = size / 2f
        canvas.drawCircle(cx, cy, size / 2f, borderPaint)
        canvas.drawCircle(cx, cy, size / 2f - 6f, fillPaint)
        return BitmapDrawable(resources, bitmap)
    }

    private fun setupMap() {
        mapView.setTileSource(TileSourceFactory.MAPNIK)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(14.0)
        mapView.controller.setCenter(GeoPoint(42.6977, 23.3219))

        routeLine.outlinePaint.color = Color.parseColor("#1976D2")
        routeLine.outlinePaint.strokeWidth = 10f
        mapView.overlays.add(routeLine)

        val tapOverlay = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                if (isSimulating) {
                    Toast.makeText(this@MainActivity, "Спри симулацията, за да променяш маршрута", Toast.LENGTH_SHORT).show()
                    return true
                }
                waypoints.add(Waypoint(p, 0))
                refreshMarkersAndRoute()
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean = false
        })
        mapView.overlays.add(tapOverlay)
    }

    private fun showMainMenu() {
        val roadStatus = if (followRoads) "ВКЛ" else "ИЗКЛ"
        val items = arrayOf(
            "🛣️ Следвай пътища (Кола): $roadStatus",
            "💾 Запази текущия маршрут",
            "📂 Запазени маршрути",
            "↩️ Премахни последната точка",
            "🗑️ Изчисти маршрута"
        )

        AlertDialog.Builder(this)
            .setTitle("Меню")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        followRoads = !followRoads
                        refreshMarkersAndRoute()
                    }
                    1 -> showSaveRouteDialog()
                    2 -> showLoadRoutesDialog()
                    3 -> {
                        if (waypoints.isNotEmpty()) {
                            stopSimulation()
                            waypoints.removeAt(waypoints.size - 1)
                            refreshMarkersAndRoute()
                        }
                    }
                    4 -> {
                        stopSimulation()
                        waypoints.clear()
                        calculatedRoute.clear()
                        refreshMarkersAndRoute()
                    }
                }
            }
            .show()
    }

    private fun refreshMarkersAndRoute() {
        mapView.overlays.removeAll { it is Marker && it != carMarker }

        waypoints.forEachIndexed { index, wp ->
            val marker = Marker(mapView).apply {
                position = wp.point
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = if (wp.pauseSeconds > 0) {
                    "Точка ${index + 1} (⏸ ${wp.pauseSeconds}с)"
                } else {
                    "Точка ${index + 1}"
                }
                setOnMarkerClickListener { _, _ ->
                    showWaypointDialog(wp, index + 1)
                    true
                }
            }
            mapView.overlays.add(marker)
        }

        rebuildRoute()
    }

    private fun showWaypointDialog(wp: Waypoint, number: Int) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Секунди (напр. 15)"
            setText(if (wp.pauseSeconds > 0) wp.pauseSeconds.toString() else "0")
        }

        AlertDialog.Builder(this)
            .setTitle("Точка $number — Престой (секунди)")
            .setMessage("Задай колко секунди да спре на тази точка (0 = без престой):")
            .setView(input)
            .setPositiveButton("Запази") { _, _ ->
                wp.pauseSeconds = input.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0
                refreshMarkersAndRoute()
            }
            .setNegativeButton("Изтрий точката") { _, _ ->
                stopSimulation()
                waypoints.remove(wp)
                refreshMarkersAndRoute()
            }
            .setNeutralButton("Отказ", null)
            .show()
    }

    private fun rebuildRoute() {
        routeJob?.cancel()
        if (waypoints.isEmpty()) {
            calculatedRoute.clear()
            routeLine.setPoints(emptyList())
            mapView.invalidate()
            updateStatusText()
            return
        }

        if (waypoints.size == 1 || !followRoads) {
            calculatedRoute = waypoints.map {
                RoutePoint(it.point.latitude, it.point.longitude, it.pauseSeconds)
            }.toMutableList()
            routeLine.setPoints(calculatedRoute.map { GeoPoint(it.lat, it.lon) })
            mapView.invalidate()
            updateStatusText()
            return
        }

        statusText.text = "Изчисляване на маршрут по пътища..."
        val snapshot = waypoints.map { it.copy() }

        routeJob = uiScope.launch {
            val fullPath = withContext(Dispatchers.IO) {
                fetchOsrmRoute(snapshot)
            }
            calculatedRoute = fullPath.toMutableList()
            routeLine.setPoints(calculatedRoute.map { GeoPoint(it.lat, it.lon) })
            mapView.invalidate()
            updateStatusText()
        }
    }

    private fun fetchOsrmRoute(pts: List<Waypoint>): List<RoutePoint> {
        val result = mutableListOf<RoutePoint>()
        result.add(RoutePoint(pts[0].point.latitude, pts[0].point.longitude, pts[0].pauseSeconds))

        for (i in 0 until pts.size - 1) {
            val a = pts[i].point
            val b = pts[i + 1].point
            val endPause = pts[i + 1].pauseSeconds

            val legPoints = requestOsrmLeg(a, b)
            if (legPoints != null && legPoints.size >= 2) {
                for (j in 1 until legPoints.size) {
                    val isLast = (j == legPoints.size - 1)
                    result.add(
                        RoutePoint(
                            legPoints[j].latitude,
                            legPoints[j].longitude,
                            if (isLast) endPause else 0
                        )
                    )
                }
            } else {
                result.add(RoutePoint(b.latitude, b.longitude, endPause))
            }
        }
        return result
    }

    private fun requestOsrmLeg(a: GeoPoint, b: GeoPoint): List<GeoPoint>? {
        return try {
            val urlStr = "https://router.project-osrm.org/route/v1/driving/" +
                "${a.longitude},${a.latitude};${b.longitude},${b.latitude}" +
                "?overview=full&geometries=geojson"
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", packageName)
            }
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            val routes = json.getJSONArray("routes")
            if (routes.length() == 0) return null
            val coords = routes.getJSONObject(0)
                .getJSONObject("geometry")
                .getJSONArray("coordinates")

            val list = mutableListOf<GeoPoint>()
            for (k in 0 until coords.length()) {
                val c = coords.getJSONArray(k)
                list.add(GeoPoint(c.getDouble(1), c.getDouble(0)))
            }
            list
        } catch (_: Exception) {
            null
        }
    }

    private fun showSaveRouteDialog() {
        if (waypoints.isEmpty()) {
            Toast.makeText(this, "Добави поне 1 точка, за да запазиш", Toast.LENGTH_SHORT).show()
            return
        }

        val input = EditText(this).apply {
            hint = "Име на маршрута (напр. София - Пловдив)"
        }

        AlertDialog.Builder(this)
            .setTitle("Запази маршрут")
            .setView(input)
            .setPositiveButton("Запази") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Маршрут ${System.currentTimeMillis() % 1000}" }
                saveRouteToPrefs(name)
                Toast.makeText(this, "Запазен: $name", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отказ", null)
            .show()
    }

    private fun saveRouteToPrefs(name: String) {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val root = JSONObject(prefs.getString(routesKey, "{}") ?: "{}")

        val wpArray = JSONArray()
        waypoints.forEach { wp ->
            wpArray.put(JSONObject().apply {
                put("lat", wp.point.latitude)
                put("lon", wp.point.longitude)
                put("pause", wp.pauseSeconds)
            })
        }

        val routeObj = JSONObject().apply {
            put("followRoads", followRoads)
            put("speed", speedInput.text.toString())
            put("waypoints", wpArray)
        }

        root.put(name, routeObj)
        prefs.edit().putString(routesKey, root.toString()).apply()
    }

    private fun showLoadRoutesDialog() {
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val root = JSONObject(prefs.getString(routesKey, "{}") ?: "{}")
        val names = root.keys().asSequence().toList()

        if (names.isEmpty()) {
            Toast.makeText(this, "Няма запазени маршрути", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Запазени маршрути")
            .setItems(names.toTypedArray()) { _, which ->
                val selectedName = names[which]
                AlertDialog.Builder(this)
                    .setTitle(selectedName)
                    .setPositiveButton("Зареди") { _, _ -> loadRoute(root.getJSONObject(selectedName)) }
                    .setNegativeButton("Изтрий") { _, _ ->
                        root.remove(selectedName)
                        prefs.edit().putString(routesKey, root.toString()).apply()
                        Toast.makeText(this, "Изтрит: $selectedName", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("Отказ", null)
                    .show()
            }
            .show()
    }

    private fun loadRoute(routeObj: JSONObject) {
        stopSimulation()
        followRoads = routeObj.optBoolean("followRoads", true)
        speedInput.setText(routeObj.optString("speed", "50"))

        waypoints.clear()
        val wpArray = routeObj.getJSONArray("waypoints")
        for (i in 0 until wpArray.length()) {
            val o = wpArray.getJSONObject(i)
            waypoints.add(
                Waypoint(
                    GeoPoint(o.getDouble("lat"), o.getDouble("lon")),
                    o.optInt("pause", 0)
                )
            )
        }

        if (waypoints.isNotEmpty()) {
            mapView.controller.setCenter(waypoints[0].point)
        }
        refreshMarkersAndRoute()
    }

    private fun updateStatusText() {
        val mode = if (followRoads) "Пътища: ВКЛ" else "Пътища: ИЗКЛ"
        statusText.text = if (waypoints.isEmpty()) {
            "$mode | Докосни картата за точки"
        } else {
            "$mode | Точки: ${waypoints.size} (клик на маркер = престой)"
        }
    }

    private fun startSimulation() {
        if (calculatedRoute.isEmpty()) {
            Toast.makeText(this, "Добави поне 1 точка на картата", Toast.LENGTH_SHORT).show()
            return
        }

        val speedKmh = speedInput.text.toString().toDoubleOrNull() ?: 50.0
        val lats = calculatedRoute.map { it.lat }.toDoubleArray()
        val lons = calculatedRoute.map { it.lon }.toDoubleArray()
        val pauses = calculatedRoute.map { it.pauseSeconds }.toIntArray()

        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_START
            putExtra("lats", lats)
            putExtra("lons", lons)
            putExtra("pauses", pauses)
            putExtra("speedKmh", speedKmh)
        }

        ContextCompat.startForegroundService(this, intent)
        isSimulating = true
        startStopBtn.text = "Стоп"
        if (calculatedRoute.size > 1) {
            pauseResumeBtn.visibility = View.VISIBLE
            pauseResumeBtn.text = "Пауза"
            statusText.text = "🚗 0% | ${speedKmh.toInt()} km/h"
        } else {
            pauseResumeBtn.visibility = View.GONE
            statusText.text = "📍 Фиксирана локация (активна)"
        }
    }

    private fun stopSimulation() {
        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP
        }
        startService(intent)
        isSimulating = false
        startStopBtn.text = "Старт"
        pauseResumeBtn.visibility = View.GONE
        updateStatusText()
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

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
