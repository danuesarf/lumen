package app.lumen.photo

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.os.Environment
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val START = "https://$HOST/assets/index.html"
        private const val BG = 0xFF101114.toInt()
    }

    private lateinit var web: WebView
    private lateinit var meter: LightMeter
    private lateinit var sensors: SensorHub
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    @Volatile private var pendingAuth: String? = null

    // Native uploads: Android streams the file straight to the presigned
    // Backblaze URL, so the bucket needs no CORS rule for uploads.
    private val uploads = ConcurrentHashMap<String, Uri>()
    private val uploadPool = Executors.newFixedThreadPool(2)

    private val pickUploads = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (uri in uris) {
            var name = "file"; var size = -1L
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
            if (size < 0) size = try { contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L } catch (_: Exception) { -1L }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val id = UUID.randomUUID().toString()
            uploads[id] = uri
            js("window.lumenNativeUpload && window.lumenNativeUpload.begin(${q(id)}, ${q(name)}, $size, ${q(mime)})")
        }
    }

    private fun q(v: String) = JSONObject.quote(v)
    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    private fun putFile(id: String, url: String, mime: String) {
        val uri = uploads[id] ?: return
        uploadPool.execute {
            var conn: HttpURLConnection? = null
            try {
                val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                require(size >= 0) { "Can't read the file size" }
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    doOutput = true
                    connectTimeout = 20_000
                    readTimeout = 120_000
                    setFixedLengthStreamingMode(size)
                    setRequestProperty("Content-Type", mime)
                }
                var sent = 0L; var lastReport = 0L
                contentResolver.openInputStream(uri)!!.use { input ->
                    conn.outputStream.use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (!uploads.containsKey(id)) throw InterruptedException("cancelled")
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); sent += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 250) { lastReport = now; js("window.lumenNativeUpload.progress(${q(id)}, $sent, $size)") }
                        }
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("Storage refused the upload ($code)")
                js("window.lumenNativeUpload.done(${q(id)}, true, null)")
            } catch (e: Exception) {
                js("window.lumenNativeUpload.done(${q(id)}, false, ${q(e.message ?: "Upload failed")})")
            } finally {
                conn?.disconnect()
                uploads.remove(id)
            }
        }
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileCallback?.onReceiveValue(uris.toTypedArray())
        fileCallback = null
    }

    private val meterPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) meter.start() else js("window.lumenMeter && lumenMeter.error('camera-denied')")
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pendingPermission?.let { if (granted) it.grant(it.resources) else it.deny() }
        pendingPermission = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(BG),
        )
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this).apply {
            setBackgroundColor(BG)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    assets.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.host == HOST) return false
                    openExternal(request.url)          // anything else opens outside the app
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        val wantsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                        if (!wantsCamera || request.origin.host != HOST) { request.deny(); return@runOnUiThread }
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        } else {
                            pendingPermission = request
                            cameraPermission.launch(Manifest.permission.CAMERA)
                        }
                    }
                }

                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try { pickFiles.launch(arrayOf("*/*")); true } catch (e: ActivityNotFoundException) {
                        fileCallback = null; false
                    }
                }
            }
            addJavascriptInterface(Bridge(), "LumenNative")
        }

        val root = FrameLayout(this).apply { setBackgroundColor(BG); addView(web) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)

        meter = LightMeter(this, root,
            onReading = { r -> js("window.lumenMeter && lumenMeter.reading(${r})") },
            onError = { msg -> js("window.lumenMeter && lumenMeter.error(${q(msg)})") })
        sensors = SensorHub(this) { key, values, acc -> js("window.lumenSensor && lumenSensor(${q(key)}, $values, $acc)") }

        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(START)
        handleLink(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.lumenBack ? window.lumenBack() : false") { handled ->
                    if (handled != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
    }

    override fun onPause() { super.onPause(); meter.pause(); sensors.pause() }
    override fun onResume() { super.onResume(); meter.resume(); sensors.resume() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun handleLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "lumen" || data.host != "auth") return
        val link = data.toString()
        pendingAuth = link   // picked up by the page if it is still loading
        web.evaluateJavascript("window.lumenAuthCallback && (window.lumenAuthCallback(${JSONObject.quote(link)}), true)") { r ->
            if (r == "true") pendingAuth = null
        }
    }

    private fun openExternal(uri: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
        }
    }

    inner class Bridge {
        private val dp get() = resources.displayMetrics.density

        @JavascriptInterface
        fun meterStart() = runOnUiThread {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) meter.start()
            else meterPermission.launch(Manifest.permission.CAMERA)
        }

        @JavascriptInterface
        fun sensorsList(): String = sensors.list()

        @JavascriptInterface
        fun sensorStart(key: String): Boolean { var ok = false; val l = java.util.concurrent.CountDownLatch(1); runOnUiThread { ok = sensors.start(key); l.countDown() }; l.await(); return ok }

        @JavascriptInterface
        fun sensorStop(key: String) = runOnUiThread { sensors.stop(key) }

        @JavascriptInterface
        fun meterStop() = runOnUiThread { meter.stop() }

        @JavascriptInterface
        fun meterRect(x: Float, y: Float, w: Float, h: Float, clipTop: Float, clipBottom: Float) = runOnUiThread {
            meter.setRect((x * dp).toInt(), (y * dp).toInt(), (w * dp).toInt(), (h * dp).toInt(), (clipTop * dp).toInt(), (clipBottom * dp).toInt())
        }

        @JavascriptInterface
        fun meterMode(mode: String) = runOnUiThread { meter.setMode(mode) }

        @JavascriptInterface
        fun meterLock(on: Boolean) = runOnUiThread { meter.setLock(on) }

        @JavascriptInterface
        fun meterWb(mode: String) = runOnUiThread { meter.setWbMode(mode) }

        @JavascriptInterface
        fun pickFiles() = runOnUiThread { pickUploads.launch(arrayOf("*/*")) }

        @JavascriptInterface
        fun putFile(id: String, url: String, mime: String) {
            val u = Uri.parse(url)
            // only ever send file bytes to Backblaze over HTTPS
            if (u.scheme != "https" || u.host?.endsWith(".backblazeb2.com") != true) {
                uploads.remove(id); js("window.lumenNativeUpload.done(${q(id)}, false, ${q("Blocked upload address")})"); return
            }
            this@MainActivity.putFile(id, url, mime)
        }

        @JavascriptInterface
        fun cancelUpload(id: String) { uploads.remove(id) }

        @JavascriptInterface
        fun takePendingAuth(): String? = pendingAuth.also { pendingAuth = null }

        @JavascriptInterface
        fun download(url: String, name: String, mime: String) {
            val uri = Uri.parse(url)
            if (uri.scheme != "https") return
            val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "file" }
            val req = DownloadManager.Request(uri)
                .setTitle(safe)
                .setMimeType(mime)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Lumen/$safe")
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
        }

        @JavascriptInterface
        fun share(text: String, title: String) {
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, title))
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            val uri = Uri.parse(url)
            if (uri.scheme == "https") runOnUiThread { openExternal(uri) }
        }
    }
}
