// File: app/src/main/java/com/bdrsf/app/MainActivity.kt
package com.bdrsf.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.WebSettings
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.bdrsf.app.bridge.AndroidBridge
import com.bdrsf.app.bridge.WebBridgeContract.Actions
import com.bdrsf.app.bridge.WebBridgeContract.BridgeResponse
import com.bdrsf.app.bridge.WebBridgeContract.Status
import com.bdrsf.app.config.WebAppConfig
import com.bdrsf.app.features.contact.ContactPickerFeature
import com.bdrsf.app.features.download.DownloadFeature
import com.bdrsf.app.features.kyc.KycOperatingEngine
import com.bdrsf.app.features.ocr.ScreenshotOcrFeature
import com.bdrsf.app.features.qr.QrScannerFeature
import com.bdrsf.app.features.share.ShareFeature
import com.bdrsf.app.services.PushNotificationManager
import com.bdrsf.app.ui.MainUiController
import com.bdrsf.app.utils.AppSessionHelper
import com.bdrsf.app.utils.PermissionHelper
import com.bdrsf.app.webview.NativeWebChromeClient
import com.bdrsf.app.webview.NativeWebViewClient
import org.json.JSONObject

class MainActivity : AppCompatActivity(), AndroidBridge.BridgeActionHandler {

    companion object {
        private const val RC_GALLERY_QR = 6001
        private var isAppProcessActive = false
    }

    private lateinit var uiController: MainUiController
    private lateinit var pushManager: PushNotificationManager
    private lateinit var androidBridge: AndroidBridge
    private lateinit var webViewClient: NativeWebViewClient
    private lateinit var webChromeClient: NativeWebChromeClient
    private lateinit var downloadFeature: DownloadFeature
    private lateinit var shareFeature: ShareFeature
    private lateinit var contactPickerFeature: ContactPickerFeature
    private lateinit var qrScannerFeature: QrScannerFeature
    private lateinit var kycOperatingEngine: KycOperatingEngine
    private lateinit var screenshotOcrFeature: ScreenshotOcrFeature

    private var lastLoadedOrFailedUrl: String = WebAppConfig.BASE_URL
    private var hasMainFrameError: Boolean = false
    private var pendingGalleryQrCallback: String? = null
    private var lastBackPressTime: Long = 0L

    private fun isAlive(): Boolean = !isFinishing && !isDestroyed

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        val isColdStartAfterKill = !isAppProcessActive
        isAppProcessActive = true

        uiController = MainUiController(this) {
            loadUrlWithNetworkGuard(lastLoadedOrFailedUrl.ifBlank { WebAppConfig.BASE_URL })
        }
        uiController.setupSystemWindows()
        setContentView(uiController.buildRootView())

        pushManager = PushNotificationManager(
            activity = this,
            getBridge = { if (::androidBridge.isInitialized) androidBridge else null },
            evaluateJs = { script ->
                runOnUiThread {
                    if (isAlive()) uiController.webView.evaluateJavascript(script, null)
                }
            }
        )

        initFeatures()
        setupWebView()
        setupBackNavigation()
        pushManager.registerReceivers()
        pushManager.restorePersistedLauncherBadge()

        PermissionHelper.requestAllInitialPermissions(this)
        pushManager.requestPermissionAndSync()

        if (isColdStartAfterKill) AppSessionHelper.clearSessionCookiesPreservingLoginId()
        loadUrlWithNetworkGuard(pushManager.extractTargetUrl(intent) ?: WebAppConfig.BASE_URL)
    }

    private fun initFeatures() {
        val webView = uiController.webView
        val mainLayout = uiController.mainLayout

        androidBridge = AndroidBridge(this, webView, this)
        downloadFeature = DownloadFeature(this)
        shareFeature = ShareFeature(this)
        contactPickerFeature = ContactPickerFeature(this, androidBridge)
        qrScannerFeature = QrScannerFeature(this, mainLayout, androidBridge)
        kycOperatingEngine = KycOperatingEngine(this, mainLayout, androidBridge, webView)
        screenshotOcrFeature = ScreenshotOcrFeature(this, androidBridge)

        webViewClient = NativeWebViewClient(
            activity = this,
            onPageStartedListener = {
                hasMainFrameError = false
                uiController.showLoader()
            },
            onPageFinishedListener = {
                runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    if (!hasMainFrameError) uiController.hideNetworkError()
                    uiController.hideLoader(immediate = false)
                    WebAppConfig.syncCookies()
                    pushManager.restorePersistedLauncherBadge()
                    pushManager.fetchAndSyncFcmToken()
                    triggerWebViewLiveSync()
                }
            },
            onErrorReceivedListener = { _, description, failingUrl ->
                hasMainFrameError = true
                if (failingUrl.isNotBlank() && failingUrl != "about:blank") {
                    lastLoadedOrFailedUrl = failingUrl
                }
                uiController.showNetworkError(description)
            }
        )
        webChromeClient = NativeWebChromeClient(this)
    }

    private fun setupWebView() {
        val webView = uiController.webView
        WebAppConfig.applyDefaultSettings(this, webView)
        webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
        webView.settings.domStorageEnabled = true
        webView.addJavascriptInterface(androidBridge, WebAppConfig.JS_BRIDGE_NAME)
        webView.webViewClient = webViewClient
        webView.webChromeClient = webChromeClient
        webView.setDownloadListener { url, ua, cd, mime, _ ->
            downloadFeature.handleWebViewDownload(url, ua, cd, mime)
        }
    }

    private fun loadUrlWithNetworkGuard(targetUrl: String) {
        if (!isAlive()) return
        lastLoadedOrFailedUrl = targetUrl
        if (!AppSessionHelper.isInternetAvailable(this)) {
            hasMainFrameError = true
            uiController.showNetworkError("আপনার ডিভাইসে ইন্টারনেট সংযোগ নেই। অনুগ্রহ করে Wi-Fi বা মোবাইল ডাটা চালু করে পুনরায় চেষ্টা করুন।")
            return
        }
        uiController.hideNetworkError()
        uiController.showLoader()
        uiController.webView.loadUrl(targetUrl)
    }

    private fun triggerWebViewLiveSync() {
        runOnUiThread {
            if (!isAlive()) return@runOnUiThread
            uiController.webView.evaluateJavascript(
                "(function(){ if (window.BDRSF_BRIDGE && typeof window.BDRSF_BRIDGE.forceSync === 'function') { window.BDRSF_BRIDGE.forceSync(); } else if (typeof window.syncRealTimeData === 'function') { window.syncRealTimeData(true); } })();",
                null
            )
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    uiController.isNetworkErrorVisible() -> {
                        if (AppSessionHelper.isInternetAvailable(this@MainActivity)) {
                            loadUrlWithNetworkGuard(WebAppConfig.BASE_URL)
                        } else {
                            onHandleBackPressRequested()
                        }
                    }
                    qrScannerFeature.isScanningActive -> qrScannerFeature.stopScanner(isCancelled = true)
                    kycOperatingEngine.handleBackPressed() -> Unit
                    else -> {
                        uiController.webView.evaluateJavascript(
                            "(function() { if (typeof window.onAndroidBackPressed === 'function') { window.onAndroidBackPressed(); return true; } return false; })();"
                        ) { result ->
                            if (result != "true") {
                                runOnUiThread {
                                    if (!isAlive()) return@runOnUiThread
                                    val currentUrl = uiController.webView.url ?: ""
                                    when {
                                        WebAppConfig.isHomeOrDashboard(currentUrl) -> onHandleBackPressRequested()
                                        uiController.webView.canGoBack() -> {
                                            uiController.showLoader()
                                            uiController.webView.goBack()
                                        }
                                        else -> loadUrlWithNetworkGuard(WebAppConfig.BASE_URL)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pushManager.restorePersistedLauncherBadge()
        val targetUrl = pushManager.extractTargetUrl(intent)
        if (!targetUrl.isNullOrBlank()) loadUrlWithNetworkGuard(targetUrl) else triggerWebViewLiveSync()
    }

    override fun onResume() {
        super.onResume()
        pushManager.registerReceivers()
        pushManager.restorePersistedLauncherBadge()
        WebAppConfig.syncCookies()
        triggerWebViewLiveSync()
    }

    override fun onPause() {
        super.onPause()
        pushManager.restorePersistedLauncherBadge()
        WebAppConfig.syncCookies()
    }

    override fun onStop() {
        super.onStop()
        pushManager.restorePersistedLauncherBadge()
        WebAppConfig.syncCookies()
    }

    // --- Bridge Routing ---
    override fun onScanQrRequested(payload: JSONObject, callback: String?) =
        qrScannerFeature.startScanner(payload, callback)

    override fun onPickGalleryQrRequested(payload: JSONObject, callback: String?) {
        pendingGalleryQrCallback = callback
        qrScannerFeature.prepareGalleryScanner(payload, callback)
        val intent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply { type = "image/*" }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, RC_GALLERY_QR)
        } catch (_: Exception) {
            pendingGalleryQrCallback = null
            Toast.makeText(this, "গ্যালারি ওপেন করা যায়নি", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStartKycRequested(payload: JSONObject, callback: String?) =
        kycOperatingEngine.handleStartKyc(payload, callback)

    override fun onClearKycCacheRequested(callback: String?) {
        kycOperatingEngine.clearCache()
        androidBridge.sendResponseToWeb(
            BridgeResponse(Actions.CLEAR_KYC_CACHE, Status.SUCCESS, message = "Cache cleared"),
            callback
        )
    }

    override fun onDownloadFileRequested(payload: JSONObject, callback: String?) =
        downloadFeature.handleBridgeDownload(payload, callback, androidBridge)

    override fun onShareContentRequested(payload: JSONObject, callback: String?) =
        shareFeature.handleBridgeShare(payload, callback, androidBridge)

    override fun onShowToastRequested(message: String) {
        if (message.isNotBlank()) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onOpenExternalUrlRequested(url: String) {
        if (url.isBlank()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (_: Exception) {
            Toast.makeText(this, "লিঙ্কটি ওপেন করা সম্ভব হয়নি", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onGetAppInfoRequested(callback: String?) {
        try {
            val cb = callback?.takeIf { it.isNotBlank() } ?: "onAppInfoReceived"
            androidBridge.sendResponseToWeb(
                BridgeResponse(Actions.GET_APP_INFO, Status.SUCCESS, data = AppSessionHelper.buildAppInfoJson(this)),
                cb
            )
        } catch (e: Exception) {
            androidBridge.sendResponseToWeb(
                BridgeResponse(Actions.GET_APP_INFO, Status.ERROR, message = e.localizedMessage ?: "Error"),
                callback
            )
        }
    }

    override fun onClearWebviewHistoryRequested() = uiController.webView.clearHistory()

    override fun onHandleBackPressRequested() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressTime < 2000L) {
            if (!isAlive()) return
            AlertDialog.Builder(this)
                .setTitle("প্রস্থান নিশ্চিতকরণ")
                .setMessage("আপনি কি নিশ্চিতভাবে অ্যাপ থেকে বের হতে চান?")
                .setPositiveButton("হ্যাঁ") { _, _ ->
                    pushManager.restorePersistedLauncherBadge()
                    WebAppConfig.syncCookies()
                    finishAffinity()
                }
                .setNegativeButton("না", null)
                .show()
        } else {
            lastBackPressTime = now
            if (!AppSessionHelper.isInternetAvailable(this)) {
                uiController.showNetworkError("আপনার ডিভাইসে ইন্টারনেট সংযোগ নেই। অনুগ্রহ করে ইন্টারনেট চালু করে পুনরায় চেষ্টা করুন।")
            } else {
                uiController.showLoader()
                WebAppConfig.forceRefreshWithCacheBypass(uiController.webView)
            }
        }
    }

    override fun onSetSystemBarsRequested(statusBarColor: String, navBarColor: String, lightIcons: Boolean) =
        uiController.setSystemBars(lightIcons)

    override fun onTriggerHapticRequested(type: String) = uiController.triggerHaptic(type)

    override fun onCustomActionRequested(action: String, payload: JSONObject, callback: String?) {
        when (action) {
            "SHOW_TRANSITION_LOADER" -> uiController.showLoader()
            "HIDE_TRANSITION_LOADER" -> uiController.hideLoader(immediate = true)
            "PICK_CONTACT" -> contactPickerFeature.pickContact(callback)
            Actions.FORCE_REFRESH -> {
                uiController.showLoader()
                WebAppConfig.forceRefreshWithCacheBypass(uiController.webView)
            }
            Actions.SCAN_SCREENSHOT_OCR -> {
                val base64Img = payload.optString("image_base64", "")
                if (base64Img.isNotBlank()) screenshotOcrFeature.scanBase64Image(base64Img, callback)
                else androidBridge.sendResponseToWeb(
                    BridgeResponse(action, Status.ERROR, message = "Empty screenshot data"),
                    callback
                )
            }
            Actions.START_HD_FACE_CAMERA, Actions.FACE_VERIFICATION, "START_FACE_LIVENESS" ->
                kycOperatingEngine.startHdFaceCamera(callback)
            Actions.PICK_KYC_GALLERY, Actions.PICK_NID_GALLERY, Actions.PICK_PASSPORT_GALLERY ->
                kycOperatingEngine.pickGallery(payload.optString("slot", payload.optString("mode", "nid_front")), callback)
            "SCAN_DOCUMENT_WITH_POLICY" -> kycOperatingEngine.handleStartKyc(payload, callback)
            else -> androidBridge.sendResponseToWeb(
                BridgeResponse(action, Status.ERROR, message = "Unknown action: $action"),
                callback
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when {
            requestCode == NativeWebChromeClient.FILE_CHOOSER_REQUEST_CODE ->
                webChromeClient.handleFileChooserResult(requestCode, resultCode, data)
            requestCode == RC_GALLERY_QR -> {
                qrScannerFeature.handleGalleryResult(resultCode, data, pendingGalleryQrCallback)
                pendingGalleryQrCallback = null
            }
            kycOperatingEngine.handleActivityResult(requestCode, resultCode, data) -> Unit
            contactPickerFeature.handleActivityResult(requestCode, resultCode, data) -> Unit
            else -> super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isAppProcessActive = false
        uiController.destroy()
        pushManager.unregisterReceivers()
        pushManager.restorePersistedLauncherBadge()
        WebAppConfig.syncCookies()
        qrScannerFeature.destroy()
        kycOperatingEngine.destroy()

        try {
            uiController.webView.stopLoading()
            uiController.mainLayout.removeView(uiController.webView)
            uiController.webView.destroy()
        } catch (_: Exception) {
        }
    }
}
