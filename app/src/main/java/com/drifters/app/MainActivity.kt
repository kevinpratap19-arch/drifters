package com.drifters.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.GeolocationPermissions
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
import com.drifters.app.service.DriftersRideService
import org.json.JSONObject
import java.util.Locale

/**
 * Hardened AMOLED Hybrid Host for Drifters (Upgrade A + B + C):
 * - Serves `assets/drifters/index.html` cleanly via HTTPS WebViewAssetLoader
 * - Transparent disk caching for offline OpenFreeMap vector tiles
 * - Full file/photo/GPX/JSON chooser support
 * - Hardware Volume-Up (Break/Resume) & Volume-Down (Voice Status) glove shortcuts
 * - Lock-screen wake on Crash Impact SOS
 * - Physical AMOLED Pocket Dimming & Keep-Screen-On control
 * - Native Android TextToSpeech engine (works over Bluetooth intercom & screen off)
 */
class MainActivity : AppCompatActivity(), RideEventBus.Listener, TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_CRASH_G = "extra_crash_g"
        const val EXTRA_WIDGET_START_RIDE = "extra_widget_start_ride"
        const val EXTRA_BT_VEHICLE_ID = "extra_bt_vehicle_id"
        private const val ENTRY_URL = "https://appassets.androidplatform.net/assets/drifters/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var tileCache: OfflineTileCache
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pageLoaded = false

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCrashG: Double? = null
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
            if (hasLocationPermission()) startRideService()
        }
        onNativeAction("PERMISSIONS_UPDATED", "")
    }

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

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

        // Allow Crash SOS to wake screen over lock screen safely
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        tileCache = OfflineTileCache(this)
        tts = TextToSpeech(this, this)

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

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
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

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                pageLoaded = true
                dispatchPendingLaunchIntents()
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
        requestRidePermissionsIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureIntentExtras(intent)
        if (pageLoaded) dispatchPendingLaunchIntents()
    }

    private fun captureIntentExtras(intent: Intent?) {
        if (intent == null) return
        if (intent.hasExtra(EXTRA_CRASH_G)) {
            pendingCrashG = intent.getDoubleExtra(EXTRA_CRASH_G, 3.0)
            intent.removeExtra(EXTRA_CRASH_G)
        }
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
        pendingCrashG?.let { g ->
            pendingCrashG = null
            onCrashImpact(g)
        }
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

    override fun onResume() {
        super.onResume()
        RideEventBus.listener = this
        RideEventBus.isWebViewForeground = true
        webView.onResume()
        if (pageLoaded) {
            val queued = RideEventBus.drainBufferedFixesJson()
            if (queued != "[]") {
                evalJs("window.DriftersReceiveNativeFixBatch && window.DriftersReceiveNativeFixBatch(${JSONObject.quote(queued)});")
            }
        }
    }

    override fun onPause() {
        RideEventBus.isWebViewForeground = false
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (RideEventBus.listener === this) RideEventBus.listener = null
        tts?.stop()
        tts?.shutdown()
        webView.destroy()
        super.onDestroy()
    }

    // Hardware Volume-Key Glove Shortcuts while an active ride is running!
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (RideEventBus.isRideRunning && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                onNativeAction("TOGGLE_BREAK", "")
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                onNativeAction("VOLUME_DOWN_PIN", "")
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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            ttsReady = true
        }
    }

    fun speakTts(text: String) {
        if (!ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "drifters_${System.currentTimeMillis()}")
    }

    // RideEventBus.Listener callbacks -> JS WebView
    override fun onFix(fixJson: String) {
        evalJs("window.DriftersReceiveNativeFix && window.DriftersReceiveNativeFix(${JSONObject.quote(fixJson)});")
    }

    override fun onTelemetry(telemetryJson: String) {
        evalJs("window.DriftersReceiveNativeTelemetry && window.DriftersReceiveNativeTelemetry(${JSONObject.quote(telemetryJson)});")
    }

    override fun onCrashImpact(accelG: Double) {
        evalJs("window.DriftersOnNativeCrashImpact && window.DriftersOnNativeCrashImpact($accelG);")
    }

    override fun onNativeAction(actionName: String, payload: String) {
        evalJs("window.DriftersOnNativeAction && window.DriftersOnNativeAction(${JSONObject.quote(actionName)}, ${JSONObject.quote(payload)});")
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }
}
