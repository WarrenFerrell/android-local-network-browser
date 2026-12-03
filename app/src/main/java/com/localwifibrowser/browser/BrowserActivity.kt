package com.localwifibrowser.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import com.localwifibrowser.R
import com.localwifibrowser.config.NetworkProtocol
import com.localwifibrowser.discovery.AndroidDiscoveryBackend
import com.localwifibrowser.discovery.defaultPortsText
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.launch

class BrowserActivity : ComponentActivity() {
    private val model: BrowserViewModel by viewModels()
    private lateinit var address: EditText
    private lateinit var status: TextView
    private lateinit var choices: LinearLayout
    private lateinit var webContainer: android.widget.FrameLayout
    private lateinit var grantPermission: Button
    private var webView: WebView? = null
    private var proxy: LoopbackProxy? = null
    private var resolver: AndroidDiscoveryBackend? = null
    private var proxyReady = false
    private var routedGeneration = Long.MIN_VALUE
    private var routedNetworkId: String? = null
    private var routedBlocked = false
    private var loadedToken = Long.MIN_VALUE
    private var shownChoices: List<String> = emptyList()
    private var shownFocus = 0L
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var fullscreen = false
    private var askedForPermission = false
    private var diagnosticsView: TextView? = null
    private val proxyExecutor: Executor = Executors.newSingleThreadExecutor()
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.setPermissionGranted(granted)
    }
    private val fileRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback
        fileCallback = null
        if (callback == null) return@registerForActivityResult
        val data = result.data
        val uris = when {
            result.resultCode != Activity.RESULT_OK -> null
            data?.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        callback.onReceiveValue(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        address = findViewById(R.id.address)
        status = findViewById(R.id.status)
        choices = findViewById(R.id.choices)
        webContainer = findViewById(R.id.web_container)
        grantPermission = findViewById(R.id.grant_permission)
        fullscreen = savedInstanceState?.getBoolean(FULLSCREEN) ?: preferences().getBoolean(FULLSCREEN, false)
        val awake = savedInstanceState?.getBoolean(AWAKE) ?: preferences().getBoolean(AWAKE, false)
        applyAwake(awake)
        applyFullscreen(fullscreen)
        setupControls(awake)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) requestLocalNetworkPermission(userInitiated = false)
        lifecycleScope.launch {
            model.state.collect { state ->
                if (!isDestroyed) render(state)
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(FULLSCREEN, fullscreen)
        outState.putBoolean(AWAKE, window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        stopRouting(releaseBinding = isFinishing)
        super.onDestroy()
    }

    private fun setupControls(awake: Boolean) {
        findViewById<Button>(R.id.go).setOnClickListener { submitAddress() }
        findViewById<Button>(R.id.rediscover).setOnClickListener {
            webView?.stopLoading()
            proxy?.retireBrowserConnections()
            model.rediscover()
        }
        grantPermission.setOnClickListener { requestLocalNetworkPermission(userInitiated = true) }
        address.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                submitAddress()
                true
            } else {
                false
            }
        }
        val toolbar = findViewById<android.widget.Toolbar>(R.id.toolbar)
        toolbar.inflateMenu(R.menu.browser_menu)
        toolbar.menu.findItem(R.id.action_fullscreen).isChecked = fullscreen
        toolbar.menu.findItem(R.id.action_keep_awake).isChecked = awake
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> showSettings()
                R.id.action_diagnostics -> showDiagnostics()
                R.id.action_fullscreen -> {
                    fullscreen = !fullscreen
                    item.isChecked = fullscreen
                    preferences().edit().putBoolean(FULLSCREEN, fullscreen).apply()
                    applyFullscreen(fullscreen)
                }
                R.id.action_keep_awake -> {
                    val enabled = !item.isChecked
                    item.isChecked = enabled
                    preferences().edit().putBoolean(AWAKE, enabled).apply()
                    applyAwake(enabled)
                }
            }
            true
        }
    }

    private fun submitAddress() {
        model.submit(address.text.toString())
        WindowCompat.getInsetsController(window, address).hide(WindowInsetsCompat.Type.ime())
    }

    private fun render(state: BrowserUiState) {
        status.text = state.status
        grantPermission.visibility = if (state.permissionBlocked) View.VISIBLE else View.GONE
        diagnosticsView?.text = state.diagnostics
        if (state.focusToken != shownFocus) {
            shownFocus = state.focusToken
            if (state.focusToken != 0L) {
                address.requestFocus()
                val input = getSystemService(InputMethodManager::class.java)
                input.showSoftInput(address, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        if (state.choices != shownChoices) {
            shownChoices = state.choices
            choices.removeAllViews()
            state.choices.forEach { url ->
                choices.addView(Button(this).apply {
                    text = url
                    setAllCaps(false)
                    setOnClickListener { model.choose(url) }
                })
            }
        }
        val networkId = state.network?.toString()
        if (state.sessionGeneration != routedGeneration || networkId != routedNetworkId || state.permissionBlocked != routedBlocked) {
            routedGeneration = state.sessionGeneration
            routedNetworkId = networkId
            routedBlocked = state.permissionBlocked
            loadedToken = Long.MIN_VALUE
            stopRouting(releaseBinding = state.network == null || state.permissionBlocked)
            if (state.network != null && state.snapshot != null && !state.permissionBlocked) {
                startRouting(state)
            }
        }
        loadIfReady(state)
    }

    private fun startRouting(state: BrowserUiState) {
        val network = state.network ?: return
        val snapshot = state.snapshot ?: return
        val generation = state.sessionGeneration
        val bound = runCatching { connectivity.bindProcessToNetwork(network) }.getOrDefault(false)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            model.updateRouting("WebView proxy control is unavailable on this browser provider. Local pages are blocked.")
            model.noteTransport("Proxy override is unsupported; browsing is blocked to avoid cellular fallback.")
            connectivity.bindProcessToNetwork(null)
            return
        }
        resolver?.close()
        val backend = AndroidDiscoveryBackend(applicationContext, network, snapshot.interfaceName)
        resolver = backend
        val connector = WifiUpstreamConnector(
            network,
            snapshot,
            backend::resolveBlocking,
            model::noteTransport,
        )
        val nextProxy = LoopbackProxy(connector::connect, model::noteTransport)
        nextProxy.start()
        proxy = nextProxy
        val config = ProxyConfig.Builder()
            .addProxyRule("http://${NetworkProtocol.LOOPBACK_IPV4}:${nextProxy.port}")
            .removeImplicitRules()
            .build()
        ProxyController.getInstance().setProxyOverride(config, proxyExecutor) {
            runOnUiThread {
                if (generation != routedGeneration || proxy !== nextProxy) return@runOnUiThread
                proxyReady = true
                try {
                    createWebView()
                } catch (error: Exception) {
                    proxyReady = false
                    model.updateRouting("WebView could not be created after Wi-Fi binding: ${error.message}")
                    return@runOnUiThread
                }
                model.updateRouting(
                    "Process bind ${if (bound) "succeeded" else "was rejected"}; " +
                        "loopback proxy ${NetworkProtocol.LOOPBACK_IPV4}:${nextProxy.port} has no direct bypass. " +
                        "Upstream sockets must use a Wi-Fi source address.",
                )
                loadIfReady(model.state.value)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        if (webView != null) return
        blockServiceWorkerNetwork()
        val view = WebView(this)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = false
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        view.webViewClient = client()
        view.webChromeClient = chrome()
        view.setDownloadListener { url, _, _, _, _ ->
            model.noteTransport("Blocked a download that could leave Wi-Fi: $url")
            status.text = "Downloads are blocked so files cannot transfer outside Wi-Fi."
        }
        webView = view
        webContainer.addView(view, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        ))
    }

    private fun loadIfReady(state: BrowserUiState) {
        val navigation = state.navigation ?: return
        if (!proxyReady || navigation.generation != routedGeneration || navigation.token == loadedToken) return
        val view = webView ?: return
        if (loadedToken != Long.MIN_VALUE) {
            view.stopLoading()
            proxy?.retireBrowserConnections()
        }
        loadedToken = navigation.token
        address.setText(navigation.url)
        if (navigation.isReload) {
            // Revalidate the document with a GET. Leave WebView's resource cache
            // in LOAD_DEFAULT and don't replay form submissions with reload().
            view.loadUrl(navigation.url, mapOf("Cache-Control" to "no-cache"))
        } else {
            view.loadUrl(navigation.url)
        }
    }

    private fun stopRouting(releaseBinding: Boolean) {
        proxyReady = false
        webView?.stopLoading()
        webContainer.removeAllViews()
        webView?.destroy()
        webView = null
        proxy?.close()
        proxy = null
        resolver?.close()
        resolver = null
        if (releaseBinding) runCatching { connectivity.bindProcessToNetwork(null) }
    }

    private fun client() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val scheme = request.url?.scheme?.lowercase()
            if (scheme == "http" || scheme == "https" || scheme == "about") return false
            status.text = "Blocked ${scheme ?: "an unsupported"} navigation."
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            val message = "HTTPS certificate or hostname validation failed."
            if (view === webView && error.url == view.url) {
                model.reportPageResult(loadedToken, error.url, message)
            }
            model.noteTransport(message)
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            if (view === webView) model.reportPageResult(loadedToken, url, originalUrl = view.originalUrl)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (view !== webView || !request.isForMainFrame) return
            val reason = response.reasonPhrase.orEmpty()
            val message = "HTTP ${response.statusCode}: $reason"
            model.reportPageResult(loadedToken, request.url.toString(), message)
            model.noteTransport("$message (${request.url})")
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (view !== webView) return
            if (request.isForMainFrame) {
                model.reportPageResult(loadedToken, request.url.toString(), "Page load failed: ${error.description}")
            }
            model.noteTransport("Load error for ${request.url}: ${error.description}")
        }
    }

    private fun chrome() = object : WebChromeClient() {
        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = callback
            return try {
                fileRequest.launch(params.createIntent())
                true
            } catch (_: ActivityNotFoundException) {
                fileCallback = null
                callback.onReceiveValue(null)
                Toast.makeText(this@BrowserActivity, "No file picker is available.", Toast.LENGTH_SHORT).show()
                false
            }
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            val text = consoleMessage.message()
            if (text.contains("websocket", ignoreCase = true)) model.noteTransport("WebView console: $text")
            return true
        }
    }

    private fun blockServiceWorkerNetwork() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BLOCK_NETWORK_LOADS)) {
            ServiceWorkerControllerCompat.getInstance().serviceWorkerWebSettings.setBlockNetworkLoads(true)
        }
    }

    private fun requestLocalNetworkPermission(userInitiated: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return
        val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
        if (ContextCompat.checkSelfPermission(this, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            model.setPermissionGranted(true)
            return
        }
        model.setPermissionGranted(false)
        if (!userInitiated && askedForPermission) return
        if (userInitiated && askedForPermission && !shouldShowRequestPermissionRationale(permission)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            return
        }
        askedForPermission = true
        permissionRequest.launch(permission)
    }

    private fun showSettings() {
        val input = EditText(this).apply {
            setText(model.preferredPorts())
            hint = defaultPortsText()
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.preferred_ports)
            .setMessage(R.string.preferred_ports_help)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val saved = model.savePorts(input.text.toString())
                Toast.makeText(this, "Next discovery will try $saved", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDiagnostics() {
        val text = TextView(this).apply {
            this.text = model.state.value.diagnostics
            setTextIsSelectable(true)
            val horizontal = resources.getDimensionPixelSize(R.dimen.diagnostics_padding_horizontal)
            val vertical = resources.getDimensionPixelSize(R.dimen.diagnostics_padding_vertical)
            setPadding(horizontal, vertical, horizontal, vertical)
        }
        diagnosticsView = text
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics)
            .setView(android.widget.ScrollView(this).apply { addView(text) })
            .setPositiveButton(android.R.string.ok) { _, _ -> diagnosticsView = null }
            .setOnCancelListener { diagnosticsView = null }
            .show()
    }

    private fun applyFullscreen(enabled: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            findViewById<View>(R.id.toolbar)?.visibility = View.GONE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            findViewById<View>(R.id.toolbar)?.visibility = View.VISIBLE
        }
    }

    private fun applyAwake(enabled: Boolean) {
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun backCallback() = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                fullscreen -> {
                    fullscreen = false
                    preferences().edit().putBoolean(FULLSCREEN, false).apply()
                    findViewById<android.widget.Toolbar>(R.id.toolbar).menu.findItem(R.id.action_fullscreen).isChecked = false
                    applyFullscreen(false)
                }
                webView?.canGoBack() == true -> webView?.goBack()
                else -> finish()
            }
        }
    }

    private fun preferences() = getSharedPreferences("browser_settings", MODE_PRIVATE)

    private companion object {
        const val FULLSCREEN = "fullscreen"
        const val AWAKE = "keep_screen_on"
    }
}
