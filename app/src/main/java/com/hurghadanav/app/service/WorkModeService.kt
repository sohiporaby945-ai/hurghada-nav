package com.hurghadanav.app.service

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hurghadanav.app.MainActivity
import com.hurghadanav.app.R
import com.hurghadanav.app.data.AppDatabase
import com.hurghadanav.app.data.LatLon
import com.hurghadanav.app.data.LiveLocationState
import com.hurghadanav.app.data.SpeedBump
import com.hurghadanav.app.util.AlertAudioManager
import com.hurghadanav.app.util.GeoMath
import com.hurghadanav.app.util.LocationStabilizer
import com.hurghadanav.app.util.SensorSampleRecorder
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.sin

object WorkModeBus {
    val isWorkModeActive = MutableStateFlow(false)
    val isGpsEnabled = MutableStateFlow(true)
    val locationState = MutableStateFlow(LiveLocationState())
    val bumpCount = MutableStateFlow(0)
    val activeBumpWarningMeters = MutableStateFlow<Int?>(null)
    val bumpLoggedEvent = MutableSharedFlow<SpeedBump>(extraBufferCapacity = 4)
    val serviceMessageEvent = MutableSharedFlow<String>(extraBufferCapacity = 4)
}

class WorkModeService : Service(), LocationListener {

    companion object {
        const val CHANNEL_ID = "hurghada_nav_work_channel"
        const val NOTIF_ID = 701
        const val ACTION_START = "com.hurghadanav.START_WORK"
        const val ACTION_STOP = "com.hurghadanav.STOP_WORK"
        const val ACTION_LOG_BUMP = "com.hurghadanav.LOG_BUMP"
        const val ACTION_REFRESH_BUMPS = "com.hurghadanav.REFRESH_BUMPS"
        const val PREFS_NAME = "hurghada_nav_prefs"
        const val KEY_CALIBRATION_SENSORS = "calibration_sensors"
        private const val NOTIF_THROTTLE_MS = 1500L
    }

    private lateinit var locationManager: LocationManager
    private lateinit var db: AppDatabase
    private lateinit var audio: AlertAudioManager
    private lateinit var sensorRecorder: SensorSampleRecorder

    private var cachedBumps: List<SpeedBump> = emptyList()
    private val lastAlertedBumpMs = HashMap<Long, Long>()
    private val prevDistToBump = HashMap<Long, Float>()

    private var isLowPowerGps = false
    private var stationarySinceMs = 0L
    private var lastNotifUpdateMs = 0L
    private var lastNotifBumpWarn: Int? = null
    private val stabilizer = LocationStabilizer()
    private var providerReceiverRegistered = false

    private val gpsProviderReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != LocationManager.PROVIDERS_CHANGED_ACTION) return
            handleGpsProviderStateChange()
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        db = AppDatabase.getInstance(this)
        audio = AlertAudioManager(this)
        sensorRecorder = SensorSampleRecorder(this)
        refreshCachedBumps()
        createNotificationChannel()
    }

    private fun refreshCachedBumps() {
        cachedBumps = db.getAllBumps()
        WorkModeBus.bumpCount.value = cachedBumps.size
    }

    private fun hasAnyLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWorkMode()
                return START_NOT_STICKY
            }
            ACTION_LOG_BUMP -> {
                logManualBumpBehindRider()
                return START_STICKY
            }
            ACTION_REFRESH_BUMPS -> {
                refreshCachedBumps()
                return START_STICKY
            }
            else -> {
                if (!hasAnyLocationPermission()) {
                    WorkModeBus.serviceMessageEvent.tryEmit("اسمح بصلاحية الموقع (GPS) عشان وضع الشغل يبدأ")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startWorkMode()
                return START_STICKY
            }
        }
    }

    private fun startWorkMode() {
        val notif = buildNotification("وضع الشغل شغال • جاري تحديد الموقع...")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: SecurityException) {
            WorkModeBus.serviceMessageEvent.tryEmit("اسمح بصلاحية الموقع لتشغيل الخدمة في الخلفية")
            stopSelf()
            return
        }
        WorkModeBus.isWorkModeActive.value = true
        refreshCachedBumps()
        prevDistToBump.clear()
        lastNotifUpdateMs = System.currentTimeMillis()

        if (!providerReceiverRegistered) {
            val filter = IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(gpsProviderReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(gpsProviderReceiver, filter)
            }
            providerReceiverRegistered = true
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_CALIBRATION_SENSORS, false)) {
            sensorRecorder.start()
        }

        stabilizer.reset()
        requestGpsUpdates(lowPower = false, acceptCachedLastKnown = true)
    }

    private fun stopWorkMode() {
        try { locationManager.removeUpdates(this) } catch (_: Exception) { }
        if (providerReceiverRegistered) {
            try { unregisterReceiver(gpsProviderReceiver) } catch (_: Exception) { }
            providerReceiverRegistered = false
        }
        sensorRecorder.stop()
        WorkModeBus.isWorkModeActive.value = false
        WorkModeBus.activeBumpWarningMeters.value = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleGpsProviderStateChange() {
        val gpsOn = try { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        val netOn = try { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
        val anyOn = gpsOn || netOn
        WorkModeBus.isGpsEnabled.value = anyOn

        if (!anyOn) {
            stabilizer.reset()
            stationarySinceMs = 0L
            prevDistToBump.clear()
            WorkModeBus.activeBumpWarningMeters.value = null
            WorkModeBus.locationState.value = WorkModeBus.locationState.value.copy(
                hasGpsFix = false,
                speedKmh = 0f,
                timestampMs = System.currentTimeMillis()
            )
            updateNotificationMessage("الـ GPS مقفول — فعّل الموقع عشان التوجيه يشتغل", force = true)
        } else {
            stabilizer.reset()
            stationarySinceMs = 0L
            prevDistToBump.clear()
            WorkModeBus.locationState.value = WorkModeBus.locationState.value.copy(
                hasGpsFix = false,
                speedKmh = 0f
            )
            requestGpsUpdates(lowPower = false, acceptCachedLastKnown = false)
            updateNotificationMessage("تم تفعيل الموقع • جاري تحديث مكانك...", force = true)
        }
    }

    private fun requestGpsUpdates(lowPower: Boolean, acceptCachedLastKnown: Boolean) {
        if (!hasAnyLocationPermission()) return

        try {
            locationManager.removeUpdates(this)
            isLowPowerGps = lowPower
            // Faster low-power wake-up (3s / 5m) so bump alerts never wake up late after starting from a stop!
            val minTimeMs = if (lowPower) 3000L else 600L
            val minDistM = if (lowPower) 5f else 1f

            val gpsOn = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val netOn = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            WorkModeBus.isGpsEnabled.value = gpsOn || netOn

            if (gpsOn) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTimeMs, minDistM, this)
            }
            if (netOn) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4000L, 8f, this)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (gpsOn || netOn)) {
                try {
                    locationManager.requestLocationUpdates(LocationManager.FUSED_PROVIDER, minTimeMs, minDistM, this)
                } catch (_: Exception) { }
            }

            if (acceptCachedLastKnown && !WorkModeBus.locationState.value.hasGpsFix) {
                val bestLast = pickFreshLastKnown(locationManager)
                if (bestLast != null) onLocationChanged(bestLast)
            }
        } catch (_: Exception) { }
    }

    private fun pickFreshLastKnown(lm: LocationManager): Location? {
        val now = System.currentTimeMillis()
        val providers = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            providers.add(0, LocationManager.FUSED_PROVIDER)
        }
        var best: Location? = null
        for (p in providers) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (now - l.time > 2 * 60 * 1000L) continue
                if (best == null || l.time > best.time) best = l
            } catch (_: Exception) { }
        }
        return best
    }

    override fun onLocationChanged(loc: Location) {
        val now = System.currentTimeMillis()
        val prev = WorkModeBus.locationState.value
        val filtered = stabilizer.filter(loc, prev) ?: return

        val isHighAccFix = loc.provider == LocationManager.GPS_PROVIDER ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && loc.provider == LocationManager.FUSED_PROVIDER && loc.accuracy <= 25f)
        if (isHighAccFix) {
            if (filtered.speedKmh < 4f) {
                if (stationarySinceMs == 0L) stationarySinceMs = now
                if (!isLowPowerGps && (now - stationarySinceMs) > 20_000L) {
                    requestGpsUpdates(lowPower = true, acceptCachedLastKnown = false)
                }
            } else {
                stationarySinceMs = 0L
                if (isLowPowerGps) {
                    requestGpsUpdates(lowPower = false, acceptCachedLastKnown = false)
                }
            }
        }

        WorkModeBus.isGpsEnabled.value = true
        val state = filtered.copy(isAdaptiveLowPower = isLowPowerGps)
        WorkModeBus.locationState.value = state

        checkUpcomingBumps(state)
        updateNotification(state)
    }

    override fun onProviderEnabled(provider: String) {
        handleGpsProviderStateChange()
    }

    override fun onProviderDisabled(provider: String) {
        handleGpsProviderStateChange()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    /**
     * Proactive, approach-only speed bump alerting:
     * - Speed-scaled early warning radius (65m at city speed up to 120m on fast roads -> 5 to 7 seconds notice!)
     * - Mathematically verifies rider is APPROACHING (distance decreasing) and bump is strictly AHEAD ->
     *   NEVER fires a late alert after you already passed the bump!
     */
    private fun checkUpcomingBumps(state: LiveLocationState) {
        if (cachedBumps.isEmpty() || !state.hasGpsFix) {
            WorkModeBus.activeBumpWarningMeters.value = null
            return
        }
        val now = System.currentTimeMillis()
        var closestAheadM: Int? = null
        var triggerBumpId: Long? = null

        val alertRadiusM = (state.speedKmh * 1.9f).coerceIn(65f, 120f)
        val trackRadiusM = alertRadiusM + 45f

        for (b in cachedBumps) {
            val d = GeoMath.fastDistanceMeters(state.lat, state.lon, b.lat, b.lon)
            if (d > trackRadiusM) {
                prevDistToBump.remove(b.id)
                continue
            }

            val prevD = prevDistToBump[b.id]
            prevDistToBump[b.id] = d

            if (state.speedKmh < 5f || d > alertRadiusM || d < 10f) continue

            // Approach verification: if distance increased meaningfully, rider already passed it
            if (prevD != null && d > prevD + 1.5f) continue

            // 1. Must be strictly ahead of rider (within ±45 deg cone)
            val bearingToBump = GeoMath.bearingDegrees(state.lat, state.lon, b.lat, b.lon)
            val delta = abs(GeoMath.angleDelta(state.bearing, bearingToBump))
            if (delta > 45f) continue

            // 2. Lateral cross-track filter: ignore bumps on opposite carriageway or parallel street (>15m sideways)
            val lateralM = d * sin(Math.toRadians(delta.toDouble())).toFloat()
            if (lateralM > 15f) continue

            // 3. Travel direction filter: if bump was logged while riding one way, don't alert on opposite lane
            if (b.bearing >= 0f) {
                val dirDiff = abs(GeoMath.angleDelta(state.bearing, b.bearing))
                if (dirDiff > 75f) continue
            }

            val dm = d.toInt()
            if (closestAheadM == null || dm < closestAheadM) {
                closestAheadM = dm
                triggerBumpId = b.id
            }
        }

        WorkModeBus.activeBumpWarningMeters.value = closestAheadM

        if (triggerBumpId != null) {
            val lastMs = lastAlertedBumpMs[triggerBumpId] ?: 0L
            if (now - lastMs > 45_000L) {
                lastAlertedBumpMs[triggerBumpId] = now
                audio.play(AlertAudioManager.AlertKind.BUMP, vibrate = true)
            }
        }
    }

    private fun logManualBumpBehindRider() {
        val st = WorkModeBus.locationState.value
        if (!st.hasGpsFix) {
            WorkModeBus.serviceMessageEvent.tryEmit("لسه مفيش إشارة GPS — استنى لحظة عشان المطب يتسجل في مكانه الصح")
            return
        }
        // Compensate for rider reaction time (~1.8s) scaled by speed (10m..24m behind) so pin lands ON the bump!
        val targetPos = if (st.speedKmh >= 6f) {
            val speedMs = st.speedKmh / 3.6
            val backOffsetM = (speedMs * 1.8).coerceIn(10.0, 24.0)
            GeoMath.offsetPoint(st.lat, st.lon, (st.bearing + 180f) % 360f, backOffsetM)
        } else {
            LatLon(st.lat, st.lon)
        }

        val savedBearing = if (st.speedKmh >= 5f) st.bearing else -1f
        val bump = SpeedBump(
            lat = targetPos.lat,
            lon = targetPos.lon,
            bearing = savedBearing,
            note = "مطب يدوي",
            confirmed = true
        )
        val id = db.insertBump(bump)
        val saved = bump.copy(id = id)
        refreshCachedBumps()
        lastAlertedBumpMs[id] = System.currentTimeMillis()
        sensorRecorder.saveSnapshotForBump(targetPos.lat, targetPos.lon, st.speedKmh)
        audio.play(AlertAudioManager.AlertKind.LOGGED, vibrate = true)
        WorkModeBus.bumpLoggedEvent.tryEmit(saved)
    }

    private fun updateNotification(state: LiveLocationState) {
        val warn = WorkModeBus.activeBumpWarningMeters.value
        val warnChanged = (warn != null) != (lastNotifBumpWarn != null) ||
            (warn != null && lastNotifBumpWarn != null && abs(warn - lastNotifBumpWarn!!) >= 10)
        val now = System.currentTimeMillis()
        if (!warnChanged && (now - lastNotifUpdateMs) < NOTIF_THROTTLE_MS) return

        lastNotifBumpWarn = warn
        val text = if (warn != null) {
            "⚠️ مطب قدامك بعد $warn متر!"
        } else {
            val modeTag = when {
                !state.hasGpsFix -> "بانتظار GPS..."
                state.isCoarseNetworkFix -> "تقريبي (بانتظار GPS)"
                state.isAdaptiveLowPower -> "توفير GPS"
                else -> "GPS دقيق"
            }
            "السرعة ${state.speedKmh.toInt()} كم/س • $modeTag • ${cachedBumps.size} مطب"
        }
        updateNotificationMessage(text, force = warnChanged)
    }

    private fun updateNotificationMessage(text: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotifUpdateMs) < NOTIF_THROTTLE_MS) return
        lastNotifUpdateMs = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val bumpIntent = Intent(this, WorkModeService::class.java).apply { action = ACTION_LOG_BUMP }
        val bumpPi = PendingIntent.getService(this, 1, bumpIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val stopIntent = Intent(this, WorkModeService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 2, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_nav)
            .setContentTitle("خريطة الغردقة — وضع الشغل")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "+ مطب", bumpPi)
            .addAction(0, "إنهاء الشغل", stopPi)
            .build()
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "وضع الشغل (خريطة الغردقة)", NotificationManager.IMPORTANCE_LOW)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(ch)
    }

    override fun onDestroy() {
        try { locationManager.removeUpdates(this) } catch (_: Exception) { }
        if (providerReceiverRegistered) {
            try { unregisterReceiver(gpsProviderReceiver) } catch (_: Exception) { }
            providerReceiverRegistered = false
        }
        sensorRecorder.stop()
        audio.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
