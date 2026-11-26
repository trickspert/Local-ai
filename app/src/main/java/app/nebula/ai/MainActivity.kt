package app.nebula.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentActivity
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import java.io.IOException

class MainActivity : FragmentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var lockView: View
    private var bridge: Bridge? = null
    private val prefs by lazy { Prefs(this) }
    val guard by lazy { CrashGuard(this) }
    private var crashedStep: String? = null   // the native step that killed the previous run, if any
    private var memKilled: String? = null     // model that was on the GPU when Android killed the app for memory
    private var unlocked = false

    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var camFile: java.io.File? = null; private var camUri: Uri? = null
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        var res = WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)
        val f = camFile; val u = camUri; camFile = null; camUri = null
        // the camera writes to our private file and returns no data: hand that photo to the page
        if (res.isNullOrEmpty() && r.resultCode == RESULT_OK && f != null && f.length() > 0 && u != null) res = arrayOf(u)
        fileCb?.onReceiveValue(res); fileCb = null
    }
    private var modelCb: ((Uri?) -> Unit)? = null
    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        modelCb?.invoke(uri); modelCb = null
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Serves the bundled UI (assets/www) at http://localhost/ — a secure context with no network involved. */
    private val assetLoader by lazy {
        WebViewAssetLoader.Builder().setDomain(HOST).setHttpAllowed(true)
            .addPathHandler("/", WebViewAssetLoader.PathHandler { path ->
                val p = path.ifEmpty { "index.html" }.substringBefore('?')
                if (p.contains("..")) return@PathHandler null
                try {
                    val mime = when (val ext = p.substringAfterLast('.', "").lowercase()) {
                        "js", "mjs" -> "text/javascript"; "wasm" -> "application/wasm"; "json" -> "application/json"
                        "html" -> "text/html"; "css" -> "text/css"
                        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                    }
                    WebResourceResponse(mime, if (mime.startsWith("text") || mime.endsWith("json")) "utf-8" else null, resources.assets.open("www/$p"))
                        .apply { responseHeaders = mapOf("Cache-Control" to "no-cache", "Cross-Origin-Resource-Policy" to "same-origin") }
                } catch (_: IOException) { null }
            }).build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lowMem = lastExitWasLowMemory()
        crashedStep = guard.checkOnStart(lowMem != null).takeIf { lowMem == null }   // memory kills are handled by memKilled
        memKilled = lowMem?.let { onMemoryKill(it) }
        installJavaCrashLog()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = Color.TRANSPARENT
        applySecure()
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)   // never inspectable in release

        root = FrameLayout(this).apply { setBackgroundColor(0xFF0A0C0F.toInt()) }
        web = WebView(this).apply {
            setBackgroundColor(0xFF0A0C0F.toInt())
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        lockView = buildLockView()
        root.addView(lockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        lockView.visibility = View.GONE
        setContentView(root)

        // system bars + keyboard → padding, so the page never hides under them (and resizes for the IME)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); WindowInsetsCompat.CONSUMED
        }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION") databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
            @Suppress("DEPRECATION") offscreenPreRaster = true
            userAgentString = "$userAgentString NebulaAndroid/${BuildConfig.VERSION_NAME}"
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE))
            androidx.webkit.WebSettingsCompat.setSafeBrowsingEnabled(web.settings, false)   // no URL checks sent to Google

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(req.url)
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (req.url.host == HOST && req.url.port == -1 && req.url.scheme == "http") return false
                openExternal(req.url); return true
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // the GPU-heavy page can be killed under memory pressure: rebuild instead of crashing the app
                guard.rendererDiedAt = System.currentTimeMillis()   // the page won't auto-load a model right after this
                bridge?.dispose(); bridge = null
                root.removeView(web); web.destroy()
                recreate(); return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                val pick = p.createIntent().apply {
                    if (p.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    if (p.acceptTypes.all { it.isBlank() || it.startsWith(".") }) type = "*/*"
                }
                // pages that accept images also get "take a photo": saved in app-private cache, never in your gallery
                val camera = if (p.acceptTypes.any { it.startsWith("image") }) runCatching {
                    val f = java.io.File(java.io.File(cacheDir, "camera").apply { mkdirs() }, "photo-${System.currentTimeMillis()}.jpg")
                    val u = androidx.core.content.FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                    camFile = f; camUri = u
                    Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_OUTPUT, u)
                        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .apply { clipData = android.content.ClipData.newRawUri("photo", u) }
                }.getOrNull() else null
                val intent = when {
                    camera == null -> pick
                    p.isCaptureEnabled -> camera
                    else -> Intent.createChooser(pick, "Attach").putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
                }
                return try { fileChooser.launch(intent); true } catch (_: Exception) { fileCb = null; camFile = null; camUri = null; false }
            }
            override fun onCreateWindow(v: WebView, isDialog: Boolean, user: Boolean, msg: Message): Boolean {
                // target=_blank / window.open → the system browser, never a second in-app window
                val sink = WebView(this@MainActivity)
                sink.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                        openExternal(req.url); view.destroy(); return true
                    }
                }
                (msg.obj as WebView.WebViewTransport).webView = sink; msg.sendToTarget(); return true
            }
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()   // no camera / mic
        }

        bridge = Bridge(this, web).also { it.install() }
        // old camera shots (already attached) are removed; they never leave app storage
        java.io.File(cacheDir, "camera").listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }?.forEach { it.delete() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (web.canGoBack()) web.goBack() else moveTaskToBack(true) }
        })
        web.loadUrl(ORIGIN + "/index.html")
    }

    override fun onStart() {
        super.onStart()
        if (prefs.lock && !unlocked && canLock()) showLock() else lockView.visibility = View.GONE
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && modelCb == null && fileCb == null) unlocked = false   // re-lock when you leave
    }

    override fun onDestroy() {
        bridge?.dispose(); bridge = null
        if (::web.isInitialized) { root.removeView(web); web.destroy() }
        super.onDestroy()
    }

    fun canLock() = BiometricManager.from(this).canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS

    private fun showLock() {
        lockView.visibility = View.VISIBLE
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                unlocked = true; lockView.visibility = View.GONE
            }
        })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.lock_title)).setSubtitle(getString(R.string.lock_sub))
            .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL).build())
    }

    private fun buildLockView(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        setBackgroundColor(0xFF0A0C0F.toInt()); isClickable = true
        addView(TextView(context).apply { text = "✦"; textSize = 48f; setTextColor(0xFF2DD4BF.toInt()); gravity = Gravity.CENTER })
        addView(TextView(context).apply { text = "Nebula is locked\nTap to unlock"; textSize = 16f; setTextColor(0xFF8A94A2.toInt()); gravity = Gravity.CENTER; setPadding(0, 24, 0, 0) })
        setOnClickListener { if (!unlocked) showLock() }
    }

    fun applySecure() {
        if (prefs.secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun pickModelFile(cb: (Uri?) -> Unit) {
        modelCb = cb
        try { modelPicker.launch(arrayOf("*/*")) } catch (_: Exception) { modelCb = null; cb(null) }
    }

    fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            runOnUiThread { notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private fun openExternal(u: Uri) {
        if (u.scheme != "https" && u.scheme != "http") return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)) }
    }

    /** Timestamp of the previous run's exit if Android killed it for low memory (and we haven't handled it yet). */
    private fun lastExitWasLowMemory(): Long? {
        if (Build.VERSION.SDK_INT < 30) return null
        val x = runCatching { getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() }.getOrNull() ?: return null
        if (x.reason != android.app.ApplicationExitInfo.REASON_LOW_MEMORY || x.timestamp <= guard.memHandledAt) return null
        return x.timestamp
    }

    /** The trail says which model was loaded/running when we were killed; if it was on the GPU, count it. */
    private fun onMemoryKill(at: Long): String? {
        guard.memHandledAt = at
        val (id, be) = Trail.lastModel(this) ?: return null
        Trail.mark(this, "killed.lowmem", id, be, "")
        if (!be.startsWith("GPU")) return null
        guard.addMemKill(id); return id
    }

    /** What Android recorded about how earlier runs ended, plus the crash guard's notes. Shown in Settings → Diagnostics. */
    fun diagnostics(): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("version", BuildConfig.VERSION_NAME).put("device", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
            .put("soc", if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "")
        o.put("crashedStep", crashedStep ?: org.json.JSONObject.NULL)
        o.put("memKilled", memKilled ?: org.json.JSONObject.NULL).put("memKills", org.json.JSONObject(guard.allMemKills() as Map<*, *>))
        o.put("trail", org.json.JSONArray(Trail.lines(this).takeLast(16).map { org.json.JSONArray(it) }))
        o.put("availMB", android.app.ActivityManager.MemoryInfo().also { getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.availMem / 1048576)
        guard.lastCrash()?.let { (k, t) -> o.put("lastCrash", k).put("lastCrashAt", t) }
        o.put("badSteps", org.json.JSONArray(guard.bad().toList()))
        o.put("rendererDiedAt", guard.rendererDiedAt)
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val arr = org.json.JSONArray()
            for (x in am.getHistoricalProcessExitReasons(packageName, 0, 6)) {
                arr.put(org.json.JSONObject().put("at", x.timestamp).put("reason", exitName(x.reason)).put("description", x.description ?: "")
                    .put("status", x.status).put("pssKB", x.pss).put("rssKB", x.rss).put("importance", x.importance))
            }
            o.put("exits", arr)
        }
        java.io.File(filesDir, "java-crash.txt").takeIf { it.exists() }?.let { o.put("javaCrash", it.readText().take(4000)) }
        return o
    }

    private fun exitName(r: Int) = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "Java crash"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash (GPU driver / model runtime)"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "killed: low memory"
        android.app.ApplicationExitInfo.REASON_ANR -> "not responding (ANR)"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed: excessive resource use"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "closed normally"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by user"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "force-stopped"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization failure"
        else -> "other ($r)"
    }

    private fun installJavaCrashLog() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { java.io.File(filesDir, "java-crash.txt").writeText("${java.util.Date()} thread=${t.name}\n${android.util.Log.getStackTraceString(e)}") }
            prev?.uncaughtException(t, e)
        }
    }

    companion object {
        const val HOST = "localhost"
        const val ORIGIN = "http://localhost"
    }
}
