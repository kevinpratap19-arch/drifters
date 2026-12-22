package com.drifters.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.drifters.app.bridge.DriftersJsBridge
import com.drifters.app.bridge.RideEventBus
import com.drifters.app.cache.OfflineTileCache
import com.drifters.app.crash.CrashAlarm
import com.drifters.app.crash.CrashAlertActivity
import com.drifters.app.ride.RideVoice
import com.drifters.app.service.DriftersRideService
import com.drifters.app.update.PageUpdateCore
import com.drifters.app.update.PageUpdater
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardened AMOLED Hybrid Host for Drifters (Upgrade A + B + C):
 * - Serves `assets/drifters/index.html` cleanly via HTTPS WebViewAssetLoader
 * - Transparent disk caching for offline OpenFreeMap vector tiles
 * - Full file/photo/GPX/JSON chooser support
 * - Hardware Volume-Up (Break/Resume) & Volume-Down (Voice Status) glove shortcuts
 * - Recovers by itself when Android kills the page's render process
 * - Physical AMOLED Pocket Dimming & Keep-Screen-On control
 * - Native Android voice (works over Bluetooth intercom; music gets quieter while it speaks)
 */
class MainActivity : AppCompatActivity(), RideEventBus.Listener {

    companion object {
        const val EXTRA_WIDGET_START_RIDE = "extra_widget_start_ride"
        const val EXTRA_BT_VEHICLE_ID = "extra_bt_vehicle_id"
        // Render-process deaths, kept across activity re-creation, so a page that always dies can't loop
        private val rendererDeaths = ArrayList<Long>()
        private const val ENTRY_URL = "https://appassets.androidplatform.net/assets/drifters/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var tileCache: OfflineTileCache
    private lateinit var pageUpdater: PageUpdateCore
    private val mainHandler = Handler(Looper.getMainLooper())
    private val updateCheckRunning = AtomicBoolean(false)

    // A newly downloaded page must call confirmPageHealthy() within 25 s, or we go back to the old one
    private val trialWatchdog = Runnable {
        if (pageUpdater.current.source == PageUpdateCore.Source.TRIAL) {
            pageUpdater.rejectTrialNow("no start signal within 25 s")
            pendingRollbackNotice = true
            setPageReady(false)
            webView.loadUrl(ENTRY_URL)
        }
    }
    private var pendingRollbackNotice = false
    private var voice: RideVoice? = null
    private var resumed = false
    private var rendererGone = false

    // The page has finished starting (it calls confirmPageHealthy). Until then points go to the spool file.
    private var pageReady = false
    private val readyFallback = Runnable { setPageReady(true) }

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWidgetStart = false
    private var pendingBtVehicleId: Long = -1L

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        if (cb == null) return@registerForActivityResult
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        cb.onReceiveValue(uris)
    }

    /** Set when the page asked to start a ride before location permission was granted. */
    var startRideServiceWhenPermitted = false

    private val multiPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (startRideServiceWhenPermitted) {
            startRideServiceWhenPermitted = false
            if (hasLocationPermission()) {
                startRideService()
            } else if (hasApproximateOnly()) {
                onNativeAction("LOCATION_APPROXIMATE", "")
            } else {
                onNativeAction("LOCATION_DENIED", "")
            }
        }
        onNativeAction("PERMISSIONS_UPDATED", "")
    }

    /** Precise location. "Approximate" is off by 1-2 km, which is useless for recording a ride. */
    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasApproximateOnly(): Boolean =
        !hasLocationPermission() && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun startRideService() {
        val i = Intent(this, DriftersRideService::class.java).apply {
            action = DriftersRideService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(this, i)
        } catch (_: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException if Android thinks we're in the background
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The app itself stays behind the lock screen; only CrashAlertActivity shows over it.
        tileCache = OfflineTileCache(this)
        voice = RideVoice(this)
        // Which copy of the page this launch shows: built-in, last confirmed download, or a new trial
        pageUpdater = PageUpdater.get(this)
        pageUpdater.selectForLaunch()

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setGeolocationEnabled(true)
                allowFileAccess = false
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(DriftersJsBridge(this@MainActivity, tileCache), "DriftersNative")
        }
        setContentView(webView)

        // Same address (https://appassets.androidplatform.net/assets/drifters/index.html) whichever copy
        // is used, so the page keeps its saved rides (browser storage is tied to the address).
        val assetsHandler = WebViewAssetLoader.AssetsPathHandler(this)
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.PathHandler { path ->
                if (path == "drifters/index.html") {
                    val f = pageUpdater.current.file
                    if (f != null && f.exists()) {
                        try {
                            return@PathHandler WebResourceResponse(
                                "text/html", "utf-8", 200, "OK",
                                mapOf("Cache-Control" to "no-store"), f.inputStream()
                            )
                        } catch (_: Exception) {}
                    }
                }
                assetsHandler.handle(path)
            })
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                assetLoader.shouldInterceptRequest(request.url)?.let { return it }
                return tileCache.intercept(request)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("https://appassets.androidplatform.net/")) return false
                // Open sms:, tel:, https://maps.google.com, https://wa.me in external Android apps
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                setPageReady(false) // (re)loading: points go to the spool file until the page says it's ready
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                mainHandler.removeCallbacks(readyFallback)
                if (!pageReady) mainHandler.postDelayed(readyFallback, 12_000L)
                mainHandler.removeCallbacks(trialWatchdog)
                if (pageUpdater.current.source == PageUpdateCore.Source.TRIAL) {
                    mainHandler.postDelayed(trialWatchdog, 25_000L)
                }
            }

            // Android may kill the page's process to free memory. Without this the whole app is closed with it.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (rendererGone) return true
                rendererGone = true
                setPageReady(false)
                mainHandler.removeCallbacks(trialWatchdog)
                if (pageUpdater.current.source == PageUpdateCore.Source.TRIAL && detail.didCrash()) {
                    pageUpdater.rejectTrialNow("the page crashed")
                }
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
                val now = SystemClock.elapsedRealtime()
                rendererDeaths.removeAll { now - it > 120_000L }
                rendererDeaths.add(now)
                // The ride service keeps recording either way; the new page picks the ride up again
                if (rendererDeaths.size > 3) finish() else recreate()
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                callback.invoke(origin, true, false)
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams.createIntent()
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        captureIntentExtras(intent)
        RideEventBus.listener = this
        webView.loadUrl(ENTRY_URL)
        // Location permission is requested only after the user agrees to the Location Disclosure dialog.
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureIntentExtras(intent)
        if (pageReady) dispatchPendingLaunchIntents()
    }

    private fun captureIntentExtras(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_WIDGET_START_RIDE, false)) {
            pendingWidgetStart = true
            intent.removeExtra(EXTRA_WIDGET_START_RIDE)
        }
        if (intent.hasExtra(EXTRA_BT_VEHICLE_ID)) {
            pendingBtVehicleId = intent.getLongExtra(EXTRA_BT_VEHICLE_ID, -1L)
            intent.removeExtra(EXTRA_BT_VEHICLE_ID)
        }
    }

    private fun dispatchPendingLaunchIntents() {
        if (pendingWidgetStart) {
            pendingWidgetStart = false
            onNativeAction("WIDGET_START_RIDE", "")
        }
        if (pendingBtVehicleId > 0) {
            val vid = pendingBtVehicleId
            pendingBtVehicleId = -1L
            onNativeAction("BT_VEHICLE_CONNECTED", vid.toString())
        }
    }

    /** Hands everything recorded in the meantime to the page as soon as it is open and started. */
    private fun setPageReady(ready: Boolean) {
        mainHandler.removeCallbacks(readyFallback)
        val becameReady = ready && !pageReady
        pageReady = ready
        updateForeground()
        if (becameReady) {
            dispatchPendingLaunchIntents()
            if (pendingRollbackNotice) {
                pendingRollbackNotice = false
                onNativeAction("PAGE_ROLLED_BACK", pageUpdater.infoJson())
            }
        }
    }

    private fun updateForeground() {
        val on = resumed && pageReady && !rendererGone
        RideEventBus.isWebViewForeground = on
        if (!on) return
        val queued = RideEventBus.drainBufferedFixesJson()
        if (queued != "[]") {
            evalJs("window.DriftersReceiveNativeFixBatch && window.DriftersReceiveNativeFixBatch(${JSONObject.quote(queued)});")
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        RideEventBus.listener = this
        if (!rendererGone) webView.onResume()
        updateForeground()
        if (CrashAlarm.active) startActivity(Intent(this, CrashAlertActivity::class.java))
    }

    override fun onPause() {
        resumed = false
        RideEventBus.isWebViewForeground = false
        if (!rendererGone) webView.onPause()
        super.onPause()
    }

    /** Called by the page (via the bridge) once it has started properly. */
    fun onPageHealthy() {
        runOnUiThread {
            mainHandler.removeCallbacks(trialWatchdog)
            setPageReady(true)
            if (pageUpdater.confirmHealthy()) {
                onNativeAction("PAGE_UPDATE_APPLIED", pageUpdater.infoJson())
            }
            // Look for a newer page at most every 30 minutes (and whenever the rider taps "Check")
            if (System.currentTimeMillis() - pageUpdater.lastCheckMs() > 30 * 60 * 1000L) {
                checkForPageUpdate(manual = false)
            }
        }
    }

    fun checkForPageUpdate(manual: Boolean) {
        if (!updateCheckRunning.compareAndSet(false, true)) return
        Thread {
            try {
                val r = pageUpdater.checkForUpdate()
                val json = JSONObject()
                    .put("status", r.status).put("build", r.build).put("message", r.message)
                    .put("manual", manual).put("info", JSONObject(pageUpdater.infoJson()))
                    .toString()
                if (manual || r.status != "UP_TO_DATE") onNativeAction("PAGE_UPDATE_STATUS", json)
                if (r.status == "READY") onNativeAction("PAGE_UPDATE_READY", json)
            } finally {
                updateCheckRunning.set(false)
            }
        }.start()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(trialWatchdog)
        mainHandler.removeCallbacks(readyFallback)
        if (RideEventBus.listener === this) RideEventBus.listener = null
        voice?.shutdown()
        voice = null
        if (!rendererGone) webView.destroy()
        super.onDestroy()
    }

    // Hardware Volume-Key Glove Shortcuts while an active ride is running!
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (RideEventBus.isRideRunning && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                // Holding the key repeats the event: count only the first one
                if (event.repeatCount == 0) onNativeAction("TOGGLE_BREAK", "")
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.repeatCount == 0) onNativeAction("VOLUME_DOWN_PIN", "")
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    fun requestRidePermissionsIfNeeded() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) requestRidePermissions()
    }

    fun requestRidePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        multiPermLauncher.launch(perms.toTypedArray())
    }

    fun requestSmsPermission() {
        multiPermLauncher.launch(arrayOf(Manifest.permission.SEND_SMS))
    }

    fun setWindowKeepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun setPocketWindowBrightness(dim: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    fun speakTts(text: String) {
        if (text.isNotBlank()) voice?.say(text, flush = true)
    }

    // RideEventBus.Listener callbacks -> JS WebView
    override fun onFix(fixJson: String) {
        evalJs("window.DriftersReceiveNativeFix && window.DriftersReceiveNativeFix(${JSONObject.quote(fixJson)});")
    }

    override fun onTelemetry(telemetryJson: String) {
        evalJs("window.DriftersReceiveNativeTelemetry && window.DriftersReceiveNativeTelemetry(${JSONObject.quote(telemetryJson)});")
    }

    override fun onNativeAction(actionName: String, payload: String) {
        evalJs("window.DriftersOnNativeAction && window.DriftersOnNativeAction(${JSONObject.quote(actionName)}, ${JSONObject.quote(payload)});")
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && !rendererGone) {
                webView.evaluateJavascript(script, null)
            }
        }
    }
}
