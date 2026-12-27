package com.hurghadanav.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hurghadanav.app.data.*
import com.hurghadanav.app.map.HurghadaMapData
import com.hurghadanav.app.map.HurghadaMapView
import com.hurghadanav.app.map.HurghadaRouter
import com.hurghadanav.app.service.WorkModeBus
import com.hurghadanav.app.service.WorkModeService
import com.hurghadanav.app.util.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var db: AppDatabase
    private lateinit var audio: AlertAudioManager
    private lateinit var mapView: HurghadaMapView

    private lateinit var topIdleBar: View
    private lateinit var viewGpsDot: View
    private lateinit var tvMapStatus: TextView
    private lateinit var tvSpeedValue: TextView
    private lateinit var tvBumpCountChip: TextView
    private lateinit var navBanner: View
    private lateinit var tvTurnArrow: TextView
    private lateinit var tvTurnInstruction: TextView
    private lateinit var tvRouteMeta: TextView
    private lateinit var tvBumpAlert: TextView
    private lateinit var tvVoiceBanner: TextView
    private lateinit var btnWorkMode: Button
    private lateinit var btnHeadingMode: Button

    private lateinit var powerSaveOverlay: View
    private lateinit var tvPsBumpAlert: TextView
    private lateinit var tvPsArrow: TextView
    private lateinit var tvPsInstruction: TextView
    private lateinit var tvPsMeta: TextView

    private var mapData: HurghadaMapData? = null
    private var activeRoute: NavRoute? = null
    private var activeRouteJob: Job? = null
    private var routePointCumDist: FloatArray = FloatArray(0)
    private var routeProgressSegIdx: Int = 0
    private var currentManeuverIdx: Int = 0
    private var activeDest: LatLon? = null
    private var activeDestName: String = ""
    private var lastAnnouncedManeuverIdx = -1
    private var lastRerouteMs = 0L
    private var isPowerSaveScreen = false
    private var cachedBumpCount = 0
    private var searchJob: Job? = null
    private lateinit var btnVoiceToggle: ImageButton
    private lateinit var voiceManager: VoiceCommandManager
    private var activeSearchDialog: AlertDialog? = null
    private var activeSearchEditText: EditText? = null
    private var activeSearchStatusTv: TextView? = null
    private var startMapVoiceAfterMicPerm = false
    private var startSingleVoiceAfterMicPerm = false
    private var openVoiceRecorderAfterMicPerm = false
    private var fgProviderReceiverRegistered = false
    private var activeResolverWebView: WebView? = null

    private val etaClockFormat = SimpleDateFormat("HH:mm", Locale.US)

    private val fgGpsProviderReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != LocationManager.PROVIDERS_CHANGED_ACTION) return
            if (WorkModeBus.isWorkModeActive.value) return
            handleForegroundGpsToggle()
        }
    }
    private var pendingIntentToHandle: Intent? = null
    private lateinit var fgLocationManager: LocationManager
    private val fgStabilizer = LocationStabilizer()
    private lateinit var compassHelper: CompassHelper
    private var startWorkAfterPermission = false
    private val speedDecayHandler = Handler(Looper.getMainLooper())
    private val speedZeroRunnable = Runnable {
        tvSpeedValue.text = "0"
        val cur = WorkModeBus.locationState.value
        if (cur.speedKmh > 0f && (System.currentTimeMillis() - cur.timestampMs) >= 4800L) {
            WorkModeBus.locationState.value = cur.copy(speedKmh = 0f)
        }
    }

    private val fgLocationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (WorkModeBus.isWorkModeActive.value) return
            val prev = WorkModeBus.locationState.value
            val next = fgStabilizer.filter(loc, prev) ?: return
            WorkModeBus.locationState.value = next
        }
        override fun onProviderEnabled(provider: String) {
            if (!WorkModeBus.isWorkModeActive.value) handleForegroundGpsToggle()
        }
        override fun onProviderDisabled(provider: String) {
            if (!WorkModeBus.isWorkModeActive.value) handleForegroundGpsToggle()
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val backupCreateLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            uiScope.launch {
                try {
                    val json = withContext(Dispatchers.IO) { BackupManager.exportToJson(db) }
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }
                    toast("تم حفظ النسخة الاحتياطية بنجاح ✓")
                } catch (e: Exception) {
                    toast("خطأ في الحفظ: ${e.message}")
                }
            }
        }
    }

    private val backupOpenLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            uiScope.launch {
                try {
                    val json = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    } ?: return@launch
                    val res = withContext(Dispatchers.IO) { BackupManager.importFromJson(db, json) }
                    refreshDbOnMap()
                    notifyServiceRefreshBumps()
                    val extraAvoid = if (res.avoidedAdded > 0) " و ${res.avoidedAdded} شارع متجنّب" else ""
                    val extraSkip = if (res.skippedInvalid > 0) " (تجاهل ${res.skippedInvalid} غير صالح)" else ""
                    toast("تم استرجاع ${res.bumpsAdded} مطب و ${res.placesAdded} مكان$extraAvoid$extraSkip ✓")
                } catch (e: Exception) {
                    toast("ملف غير صالح: ${e.message}")
                }
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val granted = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            if (startWorkAfterPermission) {
                startWorkAfterPermission = false
                startWorkService()
            } else {
                startForegroundPassiveLocation()
            }
        } else {
            startWorkAfterPermission = false
            toast("اسمح بصلاحية الموقع (GPS) عشان الخريطة تجيب مكانك صح")
        }
    }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            when {
                openVoiceRecorderAfterMicPerm -> {
                    openVoiceRecorderAfterMicPerm = false
                    showVoiceRecorderDialog()
                }
                startMapVoiceAfterMicPerm -> {
                    startMapVoiceAfterMicPerm = false
                    voiceManager.startMapVoiceCommand()
                }
                startSingleVoiceAfterMicPerm -> {
                    startSingleVoiceAfterMicPerm = false
                    voiceManager.startSearchDictation()
                }
            }
        } else {
            openVoiceRecorderAfterMicPerm = false
            startMapVoiceAfterMicPerm = false
            startSingleVoiceAfterMicPerm = false
            toast("صلاحية الميكروفون مطلوبة للأوامر والبحث والتسجيل الصوتي")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        db = AppDatabase.getInstance(this)
        audio = AlertAudioManager(this)
        bindViews()
        setupListeners()
        observeServiceBus()

        fgLocationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        compassHelper = CompassHelper(this) { headingDeg ->
            val cur = WorkModeBus.locationState.value
            // Matches LocationStabilizer's 5.5 km/h GPS bearing handoff threshold
            if (cur.hasGpsFix && cur.speedKmh < 5.5f) {
                WorkModeBus.locationState.value = cur.copy(bearing = headingDeg)
            }
        }
        voiceManager = VoiceCommandManager(
            context = this,
            onListeningStateChanged = { active, bannerText ->
                btnVoiceToggle.setBackgroundResource(
                    if (active) R.drawable.bg_fab_mic_on else R.drawable.bg_fab_mic_off
                )
                if (active && !bannerText.isNullOrBlank()) {
                    tvVoiceBanner.text = bannerText
                    tvVoiceBanner.visibility = View.VISIBLE
                } else {
                    tvVoiceBanner.visibility = View.GONE
                }
            },
            onBumpCommand = {
                triggerQuickBumpLog()
            },
            onSearchCommand = { query ->
                if (query.isNullOrBlank()) {
                    showOfflineSearchDialog(autoStartVoice = true)
                } else {
                    showOfflineSearchDialog(initialQuery = query, autoRouteIfStrongMatch = true)
                }
            },
            onCloseSearchCommand = {
                activeSearchDialog?.dismiss()
            },
            onCancelRouteCommand = {
                if (activeRoute != null) {
                    clearRoute()
                    toast("تم إلغاء الطريق بالصوت ✓")
                }
            },
            onSearchDictationPartial = { preview ->
                activeSearchStatusTv?.text = preview
            },
            onSearchDictationResult = { spoken ->
                val et = activeSearchEditText
                if (et != null) {
                    et.setText(spoken)
                    et.setSelection(spoken.length)
                    activeSearchStatusTv?.text = "سمعتك: $spoken"
                } else {
                    showOfflineSearchDialog(initialQuery = spoken, autoRouteIfStrongMatch = true)
                }
            },
            onStatusMessage = { msg ->
                activeSearchStatusTv?.text = msg
                toast(msg)
            }
        )
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            pendingIntentToHandle = intent
        }
        loadOfflineHurghadaMap()
        if (!hasLocationPermission()) {
            startWorkAfterPermission = false
            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isPowerSaveScreen) {
            compassHelper.start()
        }
        if (!fgProviderReceiverRegistered) {
            val filter = IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(fgGpsProviderReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(fgGpsProviderReceiver, filter)
            }
            fgProviderReceiverRegistered = true
        }
        if (hasLocationPermission() && !WorkModeBus.isWorkModeActive.value) {
            startForegroundPassiveLocation(acceptCached = true)
        }
    }

    override fun onPause() {
        super.onPause()
        compassHelper.stop()
        voiceManager.stop()
        if (fgProviderReceiverRegistered) {
            try { unregisterReceiver(fgGpsProviderReceiver) } catch (_: Exception) { }
            fgProviderReceiverRegistered = false
        }
        stopForegroundPassiveLocation()
    }

    private fun handleForegroundGpsToggle() {
        val gpsOn = try { fgLocationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        val netOn = try { fgLocationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
        val anyOn = gpsOn || netOn
        WorkModeBus.isGpsEnabled.value = anyOn
        fgStabilizer.reset()
        WorkModeBus.locationState.value = WorkModeBus.locationState.value.copy(
            hasGpsFix = false,
            speedKmh = 0f
        )
        updateStatusText(WorkModeBus.locationState.value)
        if (anyOn) {
            startForegroundPassiveLocation(acceptCached = false)
            toast("جاري تحديث موقعك الجديد...")
        } else {
            stopForegroundPassiveLocation()
        }
    }

    private fun startForegroundPassiveLocation(acceptCached: Boolean = true) {
        if (!hasLocationPermission()) return
        try {
            val gpsOn = fgLocationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val netOn = fgLocationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            WorkModeBus.isGpsEnabled.value = gpsOn || netOn
            if (!gpsOn && !netOn) {
                updateStatusText(WorkModeBus.locationState.value)
                toast("فعّل الـ GPS (الموقع) من شريط التليفون عشان نجيب مكانك")
                return
            }
            fgLocationManager.removeUpdates(fgLocationListener)
            if (gpsOn) fgLocationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 2f, fgLocationListener)
            if (netOn) fgLocationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3500L, 5f, fgLocationListener)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    fgLocationManager.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 1500L, 2f, fgLocationListener)
                } catch (_: Exception) { }
            }

            if (acceptCached) {
                val providers = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) providers.add(0, LocationManager.FUSED_PROVIDER)
                var best: Location? = null
                for (p in providers) {
                    try {
                        val l = fgLocationManager.getLastKnownLocation(p) ?: continue
                        if (best == null || l.time > best.time) best = l
                    } catch (_: Exception) { }
                }
                if (best != null && (System.currentTimeMillis() - best.time) < 2 * 60 * 1000L) {
                    fgLocationListener.onLocationChanged(best)
                }
            }
        } catch (_: Exception) { }
    }

    private fun stopForegroundPassiveLocation() {
        try { fgLocationManager.removeUpdates(fgLocationListener) } catch (_: Exception) { }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (mapData != null) {
            handleIncomingLocationIntent(intent)
        } else {
            pendingIntentToHandle = intent
        }
    }

    private fun bindViews() {
        topIdleBar = findViewById(R.id.topIdleBar)
        mapView = findViewById(R.id.mapView)
        viewGpsDot = findViewById(R.id.viewGpsDot)
        tvMapStatus = findViewById(R.id.tvMapStatus)
        tvSpeedValue = findViewById(R.id.tvSpeedValue)
        tvBumpCountChip = findViewById(R.id.tvBumpCountChip)
        navBanner = findViewById(R.id.navBanner)
        tvTurnArrow = findViewById(R.id.tvTurnArrow)
        tvTurnInstruction = findViewById(R.id.tvTurnInstruction)
        tvRouteMeta = findViewById(R.id.tvRouteMeta)
        tvBumpAlert = findViewById(R.id.tvBumpAlert)
        tvVoiceBanner = findViewById(R.id.tvVoiceBanner)
        btnWorkMode = findViewById(R.id.btnWorkMode)
        btnHeadingMode = findViewById(R.id.btnHeadingMode)
        btnVoiceToggle = findViewById(R.id.btnVoiceToggle)

        powerSaveOverlay = findViewById(R.id.powerSaveOverlay)
        tvPsBumpAlert = findViewById(R.id.tvPsBumpAlert)
        tvPsArrow = findViewById(R.id.tvPsArrow)
        tvPsInstruction = findViewById(R.id.tvPsInstruction)
        tvPsMeta = findViewById(R.id.tvPsMeta)
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnZoomIn).setOnClickListener { mapView.zoomIn() }
        findViewById<View>(R.id.btnZoomOut).setOnClickListener { mapView.zoomOut() }
        findViewById<View>(R.id.btnRecenter).setOnClickListener {
            if (!hasLocationPermission()) {
                startWorkAfterPermission = false
                permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                return@setOnClickListener
            }
            mapView.followUser = true
            if (!WorkModeBus.locationState.value.hasGpsFix) {
                startForegroundPassiveLocation()
                toast("جاري تحديد موقعك الحالي...")
            }
        }
        btnHeadingMode.setOnClickListener {
            mapView.headingUp = !mapView.headingUp
            btnHeadingMode.text = if (mapView.headingUp) "▲" else "N"
            btnHeadingMode.setTextColor(
                ContextCompat.getColor(this, if (mapView.headingUp) R.color.accent_cyan else R.color.text_secondary)
            )
            toast(if (mapView.headingUp) "الخريطة بتلف مع اتجاهك" else "الشمال لفوق ثابت")
        }

        // Quick tap on top status pill opens Location Settings if GPS is turned off
        topIdleBar.setOnClickListener {
            if (!WorkModeBus.isGpsEnabled.value) {
                try {
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } catch (_: Exception) {
                    toast("فعّل الـ GPS من إعدادات الجهاز")
                }
            }
        }
        // Quick tap on bump counter opens bump manager
        tvBumpCountChip.setOnClickListener { showManageBumpsDialog() }

        // Quick tap on nav banner arrow/meta fits the entire route overview
        val overviewClick = View.OnClickListener {
            activeRoute?.let { mapView.fitRouteOverview(it) }
        }
        tvTurnArrow.setOnClickListener(overviewClick)
        tvRouteMeta.setOnClickListener(overviewClick)

        btnWorkMode.setOnClickListener {
            if (WorkModeBus.isWorkModeActive.value) {
                stopWorkService()
            } else {
                ensurePermissionsAndStartWork()
            }
        }

        findViewById<View>(R.id.btnAddBump).setOnClickListener { triggerQuickBumpLog() }
        findViewById<View>(R.id.btnPsAddBump).setOnClickListener { triggerQuickBumpLog() }

        findViewById<View>(R.id.btnCancelRoute).setOnClickListener { clearRoute() }
        findViewById<View>(R.id.btnSaveDest).setOnClickListener {
            val dest = activeDest ?: return@setOnClickListener
            promptSavePlace(dest, prefillName = activeDestName)
        }
        btnVoiceToggle.setOnClickListener { toggleHandsFreeVoice() }
        findViewById<View>(R.id.btnSearch).setOnClickListener { showOfflineSearchDialog() }
        findViewById<View>(R.id.btnPowerSave).setOnClickListener { setPowerSaveMode(true) }
        findViewById<View>(R.id.btnExitPowerSave).setOnClickListener { setPowerSaveMode(false) }
        findViewById<View>(R.id.btnAvoidRoad).setOnClickListener { avoidCurrentStreet() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettingsMenu() }

        val btnRecenterView = findViewById<View>(R.id.btnRecenter)
        mapView.onFollowChanged = { following ->
            btnRecenterView.alpha = if (following) 1.0f else 0.65f
        }
        mapView.onMapLongPress = { ll -> showLongPressOptions(ll) }
    }

    private fun loadOfflineHurghadaMap() {
        uiScope.launch {
            tvMapStatus.text = "جاري تحميل خريطة الغردقة الأوفلاين..."
            try {
                val data = withContext(Dispatchers.IO) { HurghadaMapData.loadFromAssets(this@MainActivity) }
                mapData = data
                mapView.setMapData(data)
                refreshDbOnMap()
                updateStatusText(WorkModeBus.locationState.value)
                pendingIntentToHandle?.let {
                    handleIncomingLocationIntent(it)
                    pendingIntentToHandle = null
                }
            } catch (e: Exception) {
                tvMapStatus.text = "خطأ في تحميل ملف الخريطة: ${e.message}"
            }
        }
    }

    private fun observeServiceBus() {
        uiScope.launch {
            WorkModeBus.isWorkModeActive.collectLatest { active ->
                if (active) {
                    btnWorkMode.text = "■  إنهاء الشغل"
                    btnWorkMode.setBackgroundResource(R.drawable.bg_work_stop)
                    btnWorkMode.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_red))
                } else {
                    btnWorkMode.text = "▶  ابدأ الشغل"
                    btnWorkMode.setBackgroundResource(R.drawable.bg_work_start)
                    btnWorkMode.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))
                }
            }
        }

        uiScope.launch {
            WorkModeBus.bumpCount.collectLatest { count ->
                cachedBumpCount = count
                tvBumpCountChip.text = "$count مطب"
            }
        }

        uiScope.launch {
            WorkModeBus.locationState.collectLatest { loc ->
                if (!isPowerSaveScreen) {
                    mapView.updateUserLocation(loc)
                }
                val spd = loc.speedKmh.roundToInt().coerceAtLeast(0)
                tvSpeedValue.text = spd.toString()
                speedDecayHandler.removeCallbacks(speedZeroRunnable)
                if (spd > 0) {
                    speedDecayHandler.postDelayed(speedZeroRunnable, 5000L)
                }
                updateStatusText(loc)
                updateNavigationProgress(loc)
            }
        }

        uiScope.launch {
            WorkModeBus.activeBumpWarningMeters.collectLatest { meters ->
                if (meters != null) {
                    val msg = if (meters <= 25) {
                        "⚠️ مطب حالاً! — $meters متر"
                    } else {
                        "⚠️ مطب قدامك — $meters متر"
                    }
                    tvBumpAlert.text = msg
                    tvBumpAlert.visibility = View.VISIBLE
                    tvPsBumpAlert.text = msg
                    tvPsBumpAlert.visibility = View.VISIBLE
                } else {
                    tvBumpAlert.visibility = View.GONE
                    tvPsBumpAlert.visibility = View.INVISIBLE
                }
            }
        }

        uiScope.launch {
            WorkModeBus.bumpLoggedEvent.collectLatest {
                refreshDbOnMap()
                toast("تم تسجيل المطب ✓ ($cachedBumpCount)")
            }
        }

        uiScope.launch {
            WorkModeBus.serviceMessageEvent.collectLatest { msg ->
                toast(msg)
            }
        }
    }

    private fun triggerQuickBumpLog() {
        if (WorkModeBus.isWorkModeActive.value) {
            val intent = Intent(this, WorkModeService::class.java).apply {
                action = WorkModeService.ACTION_LOG_BUMP
            }
            startService(intent)
        } else {
            val st = WorkModeBus.locationState.value
            val pos = when {
                st.hasGpsFix && st.speedKmh >= 6f -> {
                    val backM = ((st.speedKmh / 3.6) * 1.8).coerceIn(10.0, 24.0)
                    GeoMath.offsetPoint(st.lat, st.lon, (st.bearing + 180f) % 360f, backM)
                }
                st.hasGpsFix -> LatLon(st.lat, st.lon)
                else -> LatLon(mapView.centerLat, mapView.centerLon)
            }
            val bBearing = if (st.hasGpsFix && st.speedKmh >= 5f) st.bearing else -1f
            db.insertBump(SpeedBump(lat = pos.lat, lon = pos.lon, bearing = bBearing, note = "مطب يدوي"))
            audio.play(AlertAudioManager.AlertKind.LOGGED, vibrate = true)
            refreshDbOnMap()
            toast(if (st.hasGpsFix) "تم تسجيل مطب في موقعك الحالي ✓" else "تم تسجيل مطب في مركز الخريطة ✓")
        }
    }

    private fun startRouteTo(dest: LatLon, label: String) {
        val data = mapData ?: run {
            toast("استنى لحظة، الخريطة لسه بتحمل")
            return
        }
        activeDest = dest
        activeDestName = label
        lastAnnouncedManeuverIdx = -1

        val loc = WorkModeBus.locationState.value
        val startLat = if (loc.hasGpsFix) loc.lat else mapView.centerLat
        val startLon = if (loc.hasGpsFix) loc.lon else mapView.centerLon

        activeRouteJob?.cancel()
        activeRouteJob = uiScope.launch {
            val route = withContext(Dispatchers.Default) {
                HurghadaRouter.computeRoute(
                    map = data,
                    startLat = startLat,
                    startLon = startLon,
                    endLat = dest.lat,
                    endLon = dest.lon,
                    destinationName = label,
                    avoidedWayIds = db.getActiveAvoidedWayIds(),
                    startBearing = if (loc.hasGpsFix) loc.bearing else -1f,
                    hasReliableHeading = loc.hasGpsFix && loc.speedKmh >= 5.5f
                )
            }
            if (!isActive) return@launch
            if (route == null) {
                toast("ملقتش طريق متوصل للنقطة دي جوه حدود الغردقة")
                return@launch
            }
            activeRoute = route
            routeProgressSegIdx = 0
            currentManeuverIdx = 0
            val cum = FloatArray(route.points.size)
            for (i in 1 until route.points.size) {
                val a = route.points[i - 1]
                val b = route.points[i]
                cum[i] = cum[i - 1] + GeoMath.fastDistanceMeters(a.lat, a.lon, b.lat, b.lon)
            }
            routePointCumDist = cum
            mapView.setRoute(route, dest)
            navBanner.visibility = View.VISIBLE
            updateNavigationProgress(WorkModeBus.locationState.value)
            if (!WorkModeBus.isWorkModeActive.value && hasLocationPermission()) {
                startWorkService()
            }
        }
    }

    private fun updateNavigationProgress(loc: LiveLocationState) {
        val route = activeRoute
        if (route == null || route.points.size < 2 || routePointCumDist.size != route.points.size) {
            if (isPowerSaveScreen) {
                tvPsArrow.text = "●"
                tvPsInstruction.text = "وضع توفير البطارية"
                tvPsMeta.text = "${loc.speedKmh.toInt()} كم/س • $cachedBumpCount مطب"
            }
            return
        }

        val segCount = route.points.size - 1
        var bestSegIdx = routeProgressSegIdx.coerceIn(0, segCount - 1)
        var bestScore = Float.MAX_VALUE
        var bestRawDist = Float.MAX_VALUE
        var bestProj = GeoMath.projectOntoSegment(
            loc.lat, loc.lon,
            route.points[bestSegIdx].lat, route.points[bestSegIdx].lon,
            route.points[bestSegIdx + 1].lat, route.points[bestSegIdx + 1].lon
        )

        val searchFrom = (routeProgressSegIdx - 2).coerceAtLeast(0)
        val searchTo = (routeProgressSegIdx + 18).coerceAtMost(segCount - 1)

        fun scanRange(from: Int, to: Int) {
            for (i in from..to) {
                val a = route.points[i]
                val b = route.points[i + 1]
                val proj = GeoMath.projectOntoSegment(loc.lat, loc.lon, a.lat, a.lon, b.lat, b.lon)
                var score = proj.distM
                if (i < routeProgressSegIdx) score += 18f
                if (loc.hasGpsFix && loc.speedKmh >= 5.5f) {
                    val segBearing = GeoMath.bearingDegrees(a.lat, a.lon, b.lat, b.lon)
                    val diff = abs(GeoMath.angleDelta(loc.bearing, segBearing))
                    if (diff > 105f) score += 28f
                }
                if (score < bestScore) {
                    bestScore = score
                    bestRawDist = proj.distM
                    bestSegIdx = i
                    bestProj = proj
                }
            }
        }

        scanRange(searchFrom, searchTo)
        if (bestRawDist > 30f) {
            scanRange(0, segCount - 1)
        }

        val now = System.currentTimeMillis()
        if (loc.hasGpsFix && bestRawDist > 38f && (now - lastRerouteMs) > 3500L) {
            lastRerouteMs = now
            activeDest?.let { startRouteTo(it, activeDestName) }
            return
        }

        if (bestSegIdx >= routeProgressSegIdx || bestRawDist < 16f) {
            routeProgressSegIdx = bestSegIdx
        }

        val segLen = routePointCumDist[bestSegIdx + 1] - routePointCumDist[bestSegIdx]
        val totalPolyDistM = routePointCumDist.last().coerceAtLeast(1f)
        val traveledM = (routePointCumDist[bestSegIdx] + (bestProj.t * segLen).toFloat()).coerceIn(0f, totalPolyDistM)
        val remainingM = (totalPolyDistM - traveledM).coerceAtLeast(0f)

        while (currentManeuverIdx < route.maneuvers.lastIndex) {
            val m = route.maneuvers[currentManeuverIdx]
            val distToM = m.distanceFromStartM - traveledM
            val directDistToTurnPt = GeoMath.fastDistanceMeters(loc.lat, loc.lon, m.lat, m.lon)
            val passedByProgress = distToM <= 4f
            val passedByProximity = distToM <= 14f && directDistToTurnPt > 16f && loc.speedKmh >= 6f
            if (passedByProgress || passedByProximity) {
                currentManeuverIdx++
            } else {
                break
            }
        }

        val nextIdx = currentManeuverIdx.coerceIn(0, route.maneuvers.lastIndex)
        val nextM = route.maneuvers[nextIdx]
        val turnDotPt = if (nextM.turnType != TurnType.ARRIVED) LatLon(nextM.lat, nextM.lon) else null
        mapView.updateRouteProgressTrim(bestSegIdx, LatLon(bestProj.projLat, bestProj.projLon), turnDotPt)

        val rawDistToTurn = (nextM.distanceFromStartM - traveledM).coerceAtLeast(0f)
        val distToTurn = rawDistToTurn.roundToInt()

        val distLabel = GeoMath.formatDistanceMeters(rawDistToTurn)
        val remLabel = GeoMath.formatDistanceMeters(remainingM)
        val exitLabel = if (nextM.exitNumber > 0) " (المخرج ${nextM.exitNumber})" else ""

        val (arrow, text) = when (nextM.turnType) {
            TurnType.RIGHT -> "↱" to if (distToTurn <= 18) "لف يمين دلوقتي" else "لف يمين بعد $distLabel"
            TurnType.SLIGHT_RIGHT -> "↗" to if (distToTurn <= 18) "اميل يمين دلوقتي" else "اميل يمين بعد $distLabel"
            TurnType.LEFT -> "↰" to if (distToTurn <= 18) "لف شمال دلوقتي" else "لف شمال بعد $distLabel"
            TurnType.SLIGHT_LEFT -> "↖" to if (distToTurn <= 18) "اميل شمال دلوقتي" else "اميل شمال بعد $distLabel"
            TurnType.UTURN -> "↺" to if (distToTurn <= 20) "اعمل يوتيرن دلوقتي" else "يوتيرن وارجع بعد $distLabel"
            TurnType.ROUNDABOUT_UTURN -> "↺" to "لف الصينية وارجع بعد $distLabel"
            TurnType.ROUNDABOUT_RIGHT -> "↱" to "الصينية ← يمين$exitLabel بعد $distLabel"
            TurnType.ROUNDABOUT_LEFT -> "↰" to "الصينية ← شمال$exitLabel بعد $distLabel"
            TurnType.ROUNDABOUT_STRAIGHT -> "↑" to "عدّي الصينية طوالي$exitLabel بعد $distLabel"
            TurnType.STRAIGHT -> "↑" to "كمل طوالي $distLabel"
            TurnType.ARRIVED -> "★" to if (remainingM < 30f) "وصلت: ${route.destinationName}" else "كمل طوالي • الوصول بعد $remLabel"
        }

        val streetSuffix = if (nextM.streetName.isNotBlank() && nextM.turnType != TurnType.ARRIVED) " • ${nextM.streetName}" else ""
        val scaledEtaMin = if (totalPolyDistM > 50f) {
            ((remainingM / totalPolyDistM) * route.estimatedMinutes).roundToInt().coerceAtLeast(1)
        } else {
            1
        }
        val arrivalTime = etaClockFormat.format(Date(now + scaledEtaMin * 60_000L))

        tvTurnArrow.text = arrow
        tvTurnInstruction.text = "$text$streetSuffix"
        tvRouteMeta.text = "باقي $remLabel • $scaledEtaMin د (وصول $arrivalTime) • ${route.destinationName}"

        if (isPowerSaveScreen) {
            tvPsArrow.text = arrow
            tvPsInstruction.text = "$text$streetSuffix"
            tvPsMeta.text = "باقي $remLabel ($scaledEtaMin د • $arrivalTime) • ${loc.speedKmh.toInt()} كم/س"
        }

        if (loc.hasGpsFix && nextIdx != lastAnnouncedManeuverIdx) {
            if (nextM.turnType == TurnType.ARRIVED && remainingM < 28f) {
                lastAnnouncedManeuverIdx = nextIdx
                audio.play(AlertAudioManager.AlertKind.ARRIVED)
            } else if (distToTurn in 12..55) {
                when (nextM.turnType) {
                    TurnType.RIGHT, TurnType.SLIGHT_RIGHT, TurnType.ROUNDABOUT_RIGHT -> {
                        lastAnnouncedManeuverIdx = nextIdx
                        audio.play(AlertAudioManager.AlertKind.RIGHT)
                    }
                    TurnType.LEFT, TurnType.SLIGHT_LEFT, TurnType.UTURN,
                    TurnType.ROUNDABOUT_LEFT, TurnType.ROUNDABOUT_UTURN -> {
                        lastAnnouncedManeuverIdx = nextIdx
                        audio.play(AlertAudioManager.AlertKind.LEFT)
                    }
                    else -> {}
                }
            }
        }
    }

    private fun clearRoute() {
        activeRouteJob?.cancel()
        activeRouteJob = null
        activeRoute = null
        activeDest = null
        activeDestName = ""
        routePointCumDist = FloatArray(0)
        routeProgressSegIdx = 0
        currentManeuverIdx = 0
        lastAnnouncedManeuverIdx = -1
        navBanner.visibility = View.GONE
        mapView.setRoute(null, null)
        if (isPowerSaveScreen) {
            updateNavigationProgress(WorkModeBus.locationState.value)
        }
    }

    private fun handleIncomingLocationIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_MAIN) return
        val hasSharedPayload = intent.action == Intent.ACTION_SEND || intent.data != null
        if (!hasSharedPayload) return

        toast("جاري استخراج الموقع من الرابط...")
        uiScope.launch {
            val parsed = withContext(Dispatchers.IO) { LocationIntentParser.parseIntent(intent) }
            when (parsed) {
                is ParsedLocationIntent.Coordinates -> {
                    toast("تم استلام اللوكيشن: ${parsed.label} ✓")
                    startRouteTo(parsed.latLon, parsed.label)
                }
                is ParsedLocationIntent.NeedsWebView -> {
                    resolveGoogleLinkViaWebView(parsed.url, parsed.hintLabel)
                }
                is ParsedLocationIntent.SearchText -> {
                    parsed.networkHint?.let { toast(it) }
                    if (parsed.query.isNotBlank()) {
                        showOfflineSearchDialog(initialQuery = parsed.query, autoRouteIfStrongMatch = true)
                    }
                }
                null -> {
                    toast("ملقتش إحداثيات في الرابط ده — اتأكد إن النت مفتوح")
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveGoogleLinkViaWebView(url: String, hintLabel: String?) {
        destroyResolverWebView()
        if (isFinishing || isDestroyed) return
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        val wv = WebView(this)
        activeResolverWebView = wv

        fun complete(coords: LatLon?, label: String?) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            destroyResolverWebView()
            if (isFinishing || isDestroyed) return
            if (coords != null) {
                val finalLabel = LocationIntentParser.shortenAddressLabel(label) ?: hintLabel ?: "الموقع المستلم"
                toast("تم استلام اللوكيشن: $finalLabel ✓")
                startRouteTo(coords, finalLabel)
            } else if (!hintLabel.isNullOrBlank()) {
                uiScope.launch {
                    val geo = withContext(Dispatchers.IO) { LocationIntentParser.geocodeInHurghadaOnline(hintLabel) }
                    if (geo != null) {
                        toast("تم تحديد الموقع: $hintLabel ✓")
                        startRouteTo(geo, hintLabel)
                    } else {
                        showOfflineSearchDialog(initialQuery = hintLabel, autoRouteIfStrongMatch = true)
                    }
                }
            } else {
                toast("تعذر فك رابط جوجل — اتأكد من النت أو انسخ الإحداثيات")
            }
        }

        fun inspectUrl(u: String?) {
            if (finished || u.isNullOrBlank()) return
            LocationIntentParser.extractEgyptCoords(u)?.let { ll ->
                complete(ll, hintLabel)
            }
        }

        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.loadsImagesAutomatically = false
        wv.settings.userAgentString =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString() ?: return false
                inspectUrl(target)
                return target.startsWith("intent:") || target.startsWith("geo:") || target.startsWith("market:")
            }

            override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: android.graphics.Bitmap?) {
                inspectUrl(pageUrl)
            }

            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                inspectUrl(pageUrl)
                if (!finished && view != null) {
                    view.evaluateJavascript(
                        "(function(){return window.location.href + ' || ' + document.documentElement.innerHTML.slice(0,250000);})()"
                    ) { jsRes ->
                        if (!finished && !jsRes.isNullOrBlank()) {
                            LocationIntentParser.extractCoordsFromAnyUrlOrHtml(jsRes)?.let { ll ->
                                complete(ll, hintLabel)
                            }
                        }
                    }
                }
            }
        }

        val pollRunnable = object : Runnable {
            override fun run() {
                if (finished) return
                inspectUrl(wv.url)
                wv.evaluateJavascript("window.location.href") { href ->
                    inspectUrl(href?.trim('"'))
                }
                if (!finished) handler.postDelayed(this, 350L)
            }
        }
        handler.postDelayed(pollRunnable, 400L)
        handler.postDelayed({ complete(null, hintLabel) }, 7500L)

        wv.loadUrl(url)
    }

    private fun destroyResolverWebView() {
        try {
            activeResolverWebView?.stopLoading()
            activeResolverWebView?.destroy()
        } catch (_: Exception) { }
        activeResolverWebView = null
    }

    private fun showLongPressOptions(ll: LatLon) {
        val options = arrayOf(
            "🧭 أقصر طريق لهنا (توجيه)",
            "⚠️ إضافة مطب هنا",
            "⭐ حفظ المكان ده بالاسم",
            "🚫 تجنّب الشارع ده (7 أيام)"
        )
        mapView.setAutoFollowPaused(true)
        AlertDialog.Builder(this)
            .setTitle("نقطة على الخريطة")
            .setOnDismissListener { mapView.setAutoFollowPaused(false) }
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startRouteTo(ll, "نقطة مختارة")
                    1 -> {
                        db.insertBump(SpeedBump(lat = ll.lat, lon = ll.lon, note = "مطب على الخريطة"))
                        refreshDbOnMap()
                        notifyServiceRefreshBumps()
                        toast("تم إضافة المطب ✓")
                    }
                    2 -> promptSavePlace(ll)
                    3 -> {
                        val wid = mapData?.findNearestWayId(ll.lat, ll.lon) ?: -1L
                        if (wid > 0) {
                            db.addAvoidedWay(wid, "تجنب من الخريطة", 7)
                            toast("التطبيق هيتجنب الشارع ده لمدة 7 أيام ✓")
                            activeDest?.let { startRouteTo(it, activeDestName) }
                        }
                    }
                }
            }
            .show()
    }

    private fun promptSavePlace(ll: LatLon, prefillName: String = "") {
        val input = EditText(this).apply {
            hint = "مثال: بوابة فندق هيلتون"
            if (prefillName.isNotBlank() && prefillName != "الموقع المستلم" && prefillName != "نقطة مختارة") {
                setText(prefillName)
                setSelection(prefillName.length)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("حفظ المكان")
            .setView(input)
            .setPositiveButton("حفظ") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    db.insertSavedPlace(SavedPlace(name = name, lat = ll.lat, lon = ll.lon))
                    refreshDbOnMap()
                    toast("تم حفظ $name ✓")
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun avoidCurrentStreet() {
        val data = mapData ?: return
        val route = activeRoute
        val loc = WorkModeBus.locationState.value

        var wid = -1L
        if (route != null && route.segmentWayIds.isNotEmpty()) {
            val aheadIdx = (routeProgressSegIdx + 1).coerceIn(0, route.segmentWayIds.lastIndex)
            wid = route.segmentWayIds[aheadIdx]
        }
        if (wid <= 0L) {
            var targetLat = if (loc.hasGpsFix) loc.lat else mapView.centerLat
            var targetLon = if (loc.hasGpsFix) loc.lon else mapView.centerLon
            if (route != null && route.points.size >= 2) {
                val aheadIdx = (routeProgressSegIdx + 2).coerceAtMost(route.points.lastIndex)
                targetLat = route.points[aheadIdx].lat
                targetLon = route.points[aheadIdx].lon
            }
            wid = data.findNearestWayId(targetLat, targetLon)
        }

        if (wid > 0L) {
            db.addAvoidedWay(wid, "زقاق/شارع مقفول", 14)
            toast("تم حظر الشارع ده لمدة 14 يوم وجاري إيجاد طريق بديل ✓")
            activeDest?.let { startRouteTo(it, activeDestName) }
        } else {
            toast("مفيش شارع قريب للتجنّب")
        }
    }

    private fun toggleHandsFreeVoice() {
        if (voiceManager.isListening) {
            voiceManager.stop()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            startMapVoiceAfterMicPerm = true
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceManager.startMapVoiceCommand()
    }

    private inner class SearchResultAdapter(
        private var items: List<PoiItem>,
        private var userLat: Double,
        private var userLon: Double,
        private var hasLoc: Boolean
    ) : BaseAdapter() {

        fun update(newItems: List<PoiItem>, lat: Double, lon: Double, hasUserLoc: Boolean) {
            items = newItems
            userLat = lat
            userLon = lon
            hasLoc = hasUserLoc
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): PoiItem = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(R.layout.item_search_result, parent, false)
            val p = items[position]
            val tvCat = row.findViewById<TextView>(R.id.tvPoiCategory)
            val tvAr = row.findViewById<TextView>(R.id.tvPoiNameAr)
            val tvEn = row.findViewById<TextView>(R.id.tvPoiNameEn)
            val tvDist = row.findViewById<TextView>(R.id.tvPoiDistance)

            tvCat.text = p.category
            tvCat.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (p.isCustomSaved) R.color.accent_green else R.color.accent_cyan
                )
            )
            tvAr.text = p.nameAr
            if (p.nameEn.isNotBlank()) {
                tvEn.text = p.nameEn
                tvEn.visibility = View.VISIBLE
            } else {
                tvEn.visibility = View.GONE
            }
            if (hasLoc) {
                val distM = GeoMath.fastDistanceMeters(userLat, userLon, p.lat, p.lon)
                tvDist.text = GeoMath.formatDistanceMeters(distM)
                tvDist.visibility = View.VISIBLE
            } else {
                tvDist.visibility = View.GONE
            }
            return row
        }
    }

    private fun showOfflineSearchDialog(
        initialQuery: String = "",
        autoStartVoice: Boolean = false,
        autoRouteIfStrongMatch: Boolean = false
    ) {
        val data = mapData ?: return
        mapView.setAutoFollowPaused(true)
        val view = layoutInflater.inflate(R.layout.dialog_search, null)
        val et = view.findViewById<EditText>(R.id.etSearchQuery)
        val btnClear = view.findViewById<ImageButton>(R.id.btnClearSearch)
        val btnVoice = view.findViewById<ImageButton>(R.id.btnVoiceSearchDialog)
        val tvHint = view.findViewById<TextView>(R.id.tvSearchHintStatus)
        val lv = view.findViewById<ListView>(R.id.lvSearchResults)

        activeSearchEditText = et
        activeSearchStatusTv = tvHint

        val customPois = db.getAllSavedPlaces().map {
            PoiItem(it.lat, it.lon, it.name, "", "⭐ محفوظ", priority = 0, isCustomSaved = true)
        }
        val staticPois = data.pois
        val totalCount = customPois.size + staticPois.size
        val loc = WorkModeBus.locationState.value
        var filtered = SearchEngine.searchSplit(staticPois, customPois, "", loc.lat, loc.lon, loc.hasGpsFix)

        val adapter = SearchResultAdapter(filtered, loc.lat, loc.lon, loc.hasGpsFix)
        lv.adapter = adapter

        val dialog = AlertDialog.Builder(this)
            .setTitle("بحث ذكي في الغردقة ($totalCount مكان)")
            .setView(view)
            .setNegativeButton("إغلاق", null)
            .setOnDismissListener {
                searchJob?.cancel()
                activeSearchDialog = null
                activeSearchEditText = null
                activeSearchStatusTv = null
                voiceManager.stop()
                mapView.setAutoFollowPaused(false)
            }
            .create()
        activeSearchDialog = dialog

        fun runFilter(q: String, tryAutoRoute: Boolean = false) {
            btnClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            searchJob?.cancel()
            searchJob = uiScope.launch {
                if (q.isNotEmpty() && !tryAutoRoute) delay(75L)
                val curLoc = WorkModeBus.locationState.value
                val results = withContext(Dispatchers.Default) {
                    SearchEngine.searchSplit(staticPois, customPois, q, curLoc.lat, curLoc.lon, curLoc.hasGpsFix)
                }
                if (!isActive) return@launch
                filtered = results
                adapter.update(results, curLoc.lat, curLoc.lon, curLoc.hasGpsFix)
                tvHint.text = if (q.isBlank()) {
                    "اضغط المايك 🎙 وقول اسم المكان بصوتك"
                } else if (results.isEmpty()) {
                    "مفيش نتيجة أوفلاين لـ «$q» — ممكن تشاركه من جوجل مابس"
                } else {
                    "لقيت ${results.size} نتيجة — اضغط على المكان للتوجيه"
                }
                if (tryAutoRoute && results.size == 1) {
                    val only = results.first()
                    dialog.dismiss()
                    startRouteTo(LatLon(only.lat, only.lon), only.nameAr)
                }
            }
        }

        btnClear.setOnClickListener {
            et.setText("")
            et.requestFocus()
        }

        btnVoice.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                startSingleVoiceAfterMicPerm = true
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                tvHint.text = "🔴 استنى لحظة واتكلم..."
                voiceManager.startSearchDictation()
            }
        }

        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                runFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        lv.setOnItemClickListener { _, _, position, _ ->
            val item = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            startRouteTo(LatLon(item.lat, item.lon), item.nameAr)
        }

        dialog.show()
        if (initialQuery.isNotEmpty()) {
            et.setText(initialQuery)
            et.setSelection(initialQuery.length)
            runFilter(initialQuery, tryAutoRoute = autoRouteIfStrongMatch)
        } else if (autoStartVoice) {
            btnVoice.performClick()
        }
    }

    private fun showSettingsMenu() {
        val prefs = getSharedPreferences(WorkModeService.PREFS_NAME, MODE_PRIVATE)
        val calEnabled = prefs.getBoolean(WorkModeService.KEY_CALIBRATION_SENSORS, false)
        val savedCount = db.getAllSavedPlaces().size
        val avoidedCount = db.getActiveAvoidedWayIds().size

        val items = arrayOf(
            "🎙 تسجيل صوتك للتنبيهات (بدل صوت جوجل)",
            "⭐ إدارة الأماكن المحفوظة ($savedCount)",
            "🗑 إدارة المطبات المسجلة ($cachedBumpCount)",
            "🚫 إدارة الشوارع المتجنّبة ($avoidedCount)",
            "💾 تصدير نسخة احتياطية (Backup JSON)",
            "📂 استرجاع نسخة احتياطية (Restore JSON)",
            "📊 تسجيل عينات الحساس للمرحلة ٢: ${if (calEnabled) "شغال ✓" else "مقفول"}"
        )

        AlertDialog.Builder(this)
            .setTitle("الإعدادات والأدوات")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showVoiceRecorderDialog()
                    1 -> showManageSavedPlacesDialog()
                    2 -> showManageBumpsDialog()
                    3 -> showManageAvoidedWaysDialog()
                    4 -> {
                        val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                        backupCreateLauncher.launch("hurghada_nav_backup_$stamp.json")
                    }
                    5 -> backupOpenLauncher.launch(arrayOf("application/json", "*/*"))
                    6 -> {
                        val next = !calEnabled
                        prefs.edit().putBoolean(WorkModeService.KEY_CALIBRATION_SENSORS, next).apply()
                        toast(if (next) "شغّال: هيسجل قراءة الحساس مع كل مطب للمرحلة ٢" else "تم إيقاف تسجيل عينات الحساس")
                    }
                }
            }
            .show()
    }

    private fun showManageSavedPlacesDialog() {
        val places = db.getAllSavedPlaces()
        if (places.isEmpty()) {
            toast("مفيش أماكن محفوظة لسه — اضغط مطول على الخريطة أو النجمة أثناء التوجيه")
            return
        }
        val labels = places.mapIndexed { idx, p ->
            "${idx + 1}. ⭐ ${p.name}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("الأماكن المحفوظة (${places.size})")
            .setItems(labels) { _, which ->
                val p = places[which]
                AlertDialog.Builder(this)
                    .setTitle(p.name)
                    .setPositiveButton("توجيه لهنا") { _, _ -> startRouteTo(LatLon(p.lat, p.lon), p.name) }
                    .setNeutralButton("عرض على الخريطة") { _, _ -> mapView.focusOn(p.lat, p.lon, 2.0f) }
                    .setNegativeButton("حذف") { _, _ ->
                        db.deleteSavedPlace(p.id)
                        refreshDbOnMap()
                        toast("تم حذف ${p.name}")
                    }
                    .show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showManageAvoidedWaysDialog() {
        val ways = db.getAllAvoidedWays()
        if (ways.isEmpty()) {
            toast("مفيش شوارع متجنّبة حالياً")
            return
        }
        val now = System.currentTimeMillis()
        val labels = ways.mapIndexed { idx, w ->
            val daysLeft = ((w.expiresAt - now) / (24L * 3600L * 1000L)).coerceAtLeast(1L)
            "${idx + 1}. ${w.reason} (#${w.wayId} • باقي $daysLeft يوم)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("الشوارع المتجنّبة (${ways.size})")
            .setItems(labels) { _, which ->
                val w = ways[which]
                db.deleteAvoidedWay(w.wayId)
                toast("تم إزالة الحظر عن الشارع ✓")
                activeDest?.let { startRouteTo(it, activeDestName) }
            }
            .setPositiveButton("مسح الكل") { _, _ ->
                db.clearAvoidedWays()
                toast("تم مسح كل الشوارع المتجنّبة ✓")
                activeDest?.let { startRouteTo(it, activeDestName) }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showManageBumpsDialog() {
        val bumps = db.getAllBumps()
        if (bumps.isEmpty()) {
            toast("مفيش مطبات متسجلة لسه")
            return
        }
        val loc = WorkModeBus.locationState.value
        val labels = bumps.mapIndexed { idx, b ->
            val distSuffix = if (loc.hasGpsFix) {
                " • ${GeoMath.formatDistanceMeters(GeoMath.fastDistanceMeters(loc.lat, loc.lon, b.lat, b.lon))}"
            } else ""
            "${idx + 1}. ${b.note}$distSuffix (${"%.4f".format(Locale.US, b.lat)}, ${"%.4f".format(Locale.US, b.lon)})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("المطبات المسجلة (${bumps.size})")
            .setItems(labels) { _, which ->
                val b = bumps[which]
                AlertDialog.Builder(this)
                    .setTitle(b.note)
                    .setPositiveButton("عرض على الخريطة") { _, _ -> mapView.focusOn(b.lat, b.lon, 2.0f) }
                    .setNegativeButton("حذف المطب") { _, _ ->
                        db.deleteBump(b.id)
                        refreshDbOnMap()
                        notifyServiceRefreshBumps()
                        toast("تم حذف المطب")
                    }
                    .setNeutralButton("إلغاء", null)
                    .show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showVoiceRecorderDialog() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            openVoiceRecorderAfterMicPerm = true
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        voiceManager.stop()
        val v = layoutInflater.inflate(R.layout.dialog_voice_recorder, null)
        val recHandler = Handler(Looper.getMainLooper())
        var activeRecorder: MediaRecorder? = null
        var isRecording = false

        fun releaseActiveRecorder(stopFirst: Boolean) {
            val rec = activeRecorder ?: return
            activeRecorder = null
            isRecording = false
            if (stopFirst) {
                try { rec.stop() } catch (_: Exception) { }
            }
            try { rec.release() } catch (_: Exception) { }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("تسجيل تنبيهات بصوتك (2 ثانية)")
            .setView(v)
            .setNegativeButton("إغلاق", null)
            .setOnDismissListener {
                recHandler.removeCallbacksAndMessages(null)
                releaseActiveRecorder(stopFirst = true)
            }
            .create()

        val bBump = v.findViewById<Button>(R.id.btnRecBump)
        val bRight = v.findViewById<Button>(R.id.btnRecRight)
        val bLeft = v.findViewById<Button>(R.id.btnRecLeft)
        val bArrived = v.findViewById<Button>(R.id.btnRecArrived)

        fun labelButton(btn: Button, kind: AlertAudioManager.AlertKind, baseLabel: String) {
            btn.text = if (audio.hasCustomVoice(kind)) {
                "✅ $baseLabel (مسجّل بصوتك — اضغط للإعادة)"
            } else {
                "🎙 سجّل: $baseLabel"
            }
        }

        labelButton(bBump, AlertAudioManager.AlertKind.BUMP, "مطب قدامك")
        labelButton(bRight, AlertAudioManager.AlertKind.RIGHT, "لف يمين")
        labelButton(bLeft, AlertAudioManager.AlertKind.LEFT, "لف شمال")
        labelButton(bArrived, AlertAudioManager.AlertKind.ARRIVED, "وصلت")

        fun recordTwoSeconds(kind: AlertAudioManager.AlertKind, btn: Button, doneLabel: String) {
            if (isRecording) {
                toast("في تسجيل شغّال دلوقتي...")
                return
            }
            val outFile: File = audio.voiceFileFor(kind)
            isRecording = true
            btn.isEnabled = false
            btn.text = "🔴 اتكلم دلوقتي (2 ثانية)..."
            try {
                val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setOutputFile(outFile.absolutePath)
                recorder.prepare()
                recorder.start()
                activeRecorder = recorder

                recHandler.postDelayed({
                    if (!dialog.isShowing) {
                        releaseActiveRecorder(stopFirst = true)
                        return@postDelayed
                    }
                    releaseActiveRecorder(stopFirst = true)
                    labelButton(btn, kind, doneLabel)
                    btn.isEnabled = true
                    if (audio.hasCustomVoice(kind)) {
                        audio.play(kind, vibrate = false)
                    } else {
                        toast("التسجيل طلع قصير أو فاضي — جرّب تاني")
                    }
                }, 2000L)
            } catch (e: Exception) {
                releaseActiveRecorder(stopFirst = false)
                labelButton(btn, kind, doneLabel)
                btn.isEnabled = true
                toast("خطأ في التسجيل: ${e.message}")
            }
        }

        bBump.setOnClickListener { recordTwoSeconds(AlertAudioManager.AlertKind.BUMP, bBump, "مطب قدامك") }
        bRight.setOnClickListener { recordTwoSeconds(AlertAudioManager.AlertKind.RIGHT, bRight, "لف يمين") }
        bLeft.setOnClickListener { recordTwoSeconds(AlertAudioManager.AlertKind.LEFT, bLeft, "لف شمال") }
        bArrived.setOnClickListener { recordTwoSeconds(AlertAudioManager.AlertKind.ARRIVED, bArrived, "وصلت") }
        v.findViewById<Button>(R.id.btnResetVoices).setOnClickListener {
            audio.deleteAllCustomVoices()
            toast("تم الرجوع للنغمات الافتراضية ✓")
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun setPowerSaveMode(enabled: Boolean) {
        isPowerSaveScreen = enabled
        if (enabled) compassHelper.stop() else compassHelper.start()
        powerSaveOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        mapView.visibility = if (enabled) View.INVISIBLE else View.VISIBLE
        updateNavigationProgress(WorkModeBus.locationState.value)
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissionsAndStartWork() {
        val needed = ArrayList<String>()
        if (!hasLocationPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            startWorkAfterPermission = true
            permLauncher.launch(needed.toTypedArray())
        } else {
            startWorkService()
        }
    }

    private fun startWorkService() {
        stopForegroundPassiveLocation()
        val intent = Intent(this, WorkModeService::class.java).apply { action = WorkModeService.ACTION_START }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopWorkService() {
        val intent = Intent(this, WorkModeService::class.java).apply { action = WorkModeService.ACTION_STOP }
        startService(intent)
    }

    private fun notifyServiceRefreshBumps() {
        if (WorkModeBus.isWorkModeActive.value) {
            val intent = Intent(this, WorkModeService::class.java).apply { action = WorkModeService.ACTION_REFRESH_BUMPS }
            startService(intent)
        }
    }

    private fun refreshDbOnMap() {
        val bumps = db.getAllBumps()
        cachedBumpCount = bumps.size
        WorkModeBus.bumpCount.value = cachedBumpCount
        mapView.setBumps(bumps)
        mapView.setSavedPlaces(db.getAllSavedPlaces())
        updateStatusText(WorkModeBus.locationState.value)
    }

    private fun updateStatusText(loc: LiveLocationState) {
        if (mapData == null) return
        val isLocked = loc.hasGpsFix && !loc.isCoarseNetworkFix
        viewGpsDot.setBackgroundResource(
            if (isLocked) R.drawable.bg_gps_dot_green else R.drawable.bg_gps_dot_amber
        )
        tvMapStatus.text = when {
            !WorkModeBus.isGpsEnabled.value -> "الـ GPS مقفول — اضغط هنا للتفعيل"
            !loc.hasGpsFix -> "جاري تحديد موقعك..."
            loc.isCoarseNetworkFix -> "موقع تقريبي (±${loc.accuracyM.toInt()}م)"
            else -> "الموقع دقيق"
        }
        tvBumpCountChip.text = "$cachedBumpCount مطب"
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        speedDecayHandler.removeCallbacksAndMessages(null)
        activeRouteJob?.cancel()
        uiScope.cancel()
        destroyResolverWebView()
        voiceManager.destroy()
        audio.release()
        super.onDestroy()
    }
}
