package com.juliosotelo.geoposicion

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.location.Geocoder
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.*
import okhttp3.*
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val SERVER_URL = "http://18.217.96.231/applocation/index.php"
    }

    private lateinit var tvLocation: TextView
    private lateinit var tvAddress: TextView
    private lateinit var btnOpenMaps: Button

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationRequest: LocationRequest
    private var locationCallback: LocationCallback? = null
    private var lastLocation: Location? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // OkHttp client
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // Rate limiting: no enviar más a menudo que minSendInterval (ms) a menos que la distancia supere minDistanceMeters
    private var lastSentMillis: Long = 0L
    private var lastSentLat: Double? = null
    private var lastSentLon: Double? = null
    private val minSendInterval = 3_000L // 3 segundos
    private val minDistanceMeters = 5f   // 5 metros

    // device id (user identifier)
    private lateinit var deviceId: String

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
            val fine = perms[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
            val coarse = perms[Manifest.permission.ACCESS_COARSE_LOCATION] ?: false
            if (fine || coarse) {
                startGetLocation() // permission granted -> iniciamos actualizaciones
            } else {
                Toast.makeText(this, "Permiso de ubicación denegado", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvLocation = findViewById(R.id.tvLocation)
        tvAddress = findViewById(R.id.tvAddress)
        btnOpenMaps = findViewById(R.id.btnOpenMaps)

        // Obtener Android ID que usaremos como user_id
        deviceId = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown_device"
        } catch (e: Exception) {
            "unknown_device"
        }
        Log.d(TAG, "deviceId = $deviceId")

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        // Configuración de request: ajusta intervalos según necesites
        locationRequest = LocationRequest.create().apply {
            interval = 10_000L
            fastestInterval = 5_000L
            priority = Priority.PRIORITY_HIGH_ACCURACY
        }

        // Botón para abrir maps sigue disponible (pero ya no hace falta para enviar)
        btnOpenMaps.setOnClickListener { openMapsWithLocation() }

        // Intentamos arrancar automáticamente (pedirá permisos si hace falta)
        ensurePermissionsAndStart()
    }

    private fun ensurePermissionsAndStart() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

        if (fine || coarse) {
            startGetLocation()
        } else {
            // solicita permisos; al concederlos se llama startGetLocation()
            requestPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    private fun startGetLocation() {
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        if (!lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
            Toast.makeText(this, "Activa GPS para mayor precisión", Toast.LENGTH_LONG).show()
        }

        getLastLocationOnce()
        startLocationUpdates()
    }

    private fun getLastLocationOnce() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        fusedLocationClient.lastLocation
            .addOnSuccessListener { location: Location? ->
                if (location != null) {
                    updateLocationUI(location) // esto ya enviará al servidor si corresponde
                } else {
                    tvLocation.text = "Ubicación: no disponible (lastLocation null)"
                }
            }
            .addOnFailureListener { e ->
                tvLocation.text = "Error lastLocation: ${e.message}"
            }
    }

    private fun startLocationUpdates() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return

        if (locationCallback == null) {
            locationCallback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    for (loc in result.locations) {
                        updateLocationUI(loc)
                    }
                }
            }
        }

        fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback!!, mainLooper)
            .addOnSuccessListener {
                Log.d(TAG, "Actualizaciones iniciadas")
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "No se pudo iniciar updates: ${e.message}")
            }
    }

    private fun stopLocationUpdates() {
        locationCallback?.let {
            fusedLocationClient.removeLocationUpdates(it)
            Log.d(TAG, "Actualizaciones detenidas")
        }
    }

    private fun updateLocationUI(location: Location) {
        lastLocation = location

        val lat = location.latitude
        val lon = location.longitude
        val acc = if (location.hasAccuracy()) "${location.accuracy} m" else "—"
        tvLocation.text = "Lat: $lat\nLon: $lon\nAccuracy: $acc\nProvider: ${location.provider}"

        scope.launch {
            val addressText = withContext(Dispatchers.IO) { reverseGeocode(lat, lon) }
            tvAddress.text = "Dirección: $addressText"
        }

        // DECISIÓN: enviar si pasó suficiente tiempo o distancia mínima
        val now = System.currentTimeMillis()
        val shouldSendByTime = (now - lastSentMillis) >= minSendInterval

        val shouldSendByDistance = if (lastSentLat != null && lastSentLon != null) {
            val res = FloatArray(1)
            android.location.Location.distanceBetween(lastSentLat!!, lastSentLon!!, lat, lon, res)
            res[0] >= minDistanceMeters
        } else {
            true // nunca enviado => enviar
        }

        if (shouldSendByTime && shouldSendByDistance) {
            // actualizar variables de control
            lastSentMillis = now
            lastSentLat = lat
            lastSentLon = lon

            // enviar asíncrono incluyendo user_id (deviceId)
            sendLocationToServer(lat, lon)
        } else {
            Log.d(TAG, "Skipping send: shouldSendByTime=$shouldSendByTime shouldSendByDistance=$shouldSendByDistance")
        }
    }

    private fun reverseGeocode(lat: Double, lon: Double): String {
        return try {
            val geocoder = Geocoder(this, Locale.getDefault())
            val list = geocoder.getFromLocation(lat, lon, 1)
            if (list != null && list.isNotEmpty()) {
                val a = list[0]
                val parts = listOfNotNull(a.thoroughfare, a.subThoroughfare, a.locality, a.adminArea, a.countryName)
                parts.joinToString(", ")
            } else "Dirección no encontrada"
        } catch (e: Exception) {
            "Error geocoder: ${e.message}"
        }
    }

    private fun sendLocationToServer(lat: Double, lon: Double) {
        val formBody = FormBody.Builder()
            .add("user_id", deviceId)           // <-- añadimos el identificador del dispositivo
            .add("lat", lat.toString())
            .add("lon", lon.toString())
            .build()

        val request = Request.Builder()
            .url(SERVER_URL)
            .post(formBody)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "Error enviando ubicación: ${e.message}", e)
                // Si quieres, podríamos guardar en cola local y reintentar luego
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        Log.w(TAG, "Respuesta no exitosa del servidor: ${it.code}")
                    } else {
                        Log.d(TAG, "Ubicación enviada correctamente: ${it.code}")
                    }
                }
            }
        })
    }

    private fun openMapsWithLocation() {
        val loc = lastLocation
        if (loc == null) {
            Toast.makeText(this, "Ubicación todavía no disponible.", Toast.LENGTH_SHORT).show()
            return
        }

        val lat = loc.latitude
        val lon = loc.longitude
        val label = Uri.encode("Mi ubicación")
        val geoUri = Uri.parse("geo:$lat,$lon?q=$lat,$lon($label)")
        val mapIntent = Intent(Intent.ACTION_VIEW, geoUri).apply { setPackage("com.google.android.apps.maps") }

        try {
            startActivity(mapIntent)
        } catch (e: ActivityNotFoundException) {
            val webUri = Uri.parse("https://www.google.com/maps/search/?api=1&query=$lat,$lon")
            startActivity(Intent(Intent.ACTION_VIEW, webUri))
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo abrir Maps: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        stopLocationUpdates()
    }
}
