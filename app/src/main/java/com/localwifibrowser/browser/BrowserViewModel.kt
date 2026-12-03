package com.localwifibrowser.browser

import android.app.Application
import android.net.Network
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.discovery.AndroidDiscoveryBackend
import com.localwifibrowser.discovery.DiscoveryEngine
import com.localwifibrowser.discovery.DiscoveryOutcome
import com.localwifibrowser.discovery.HttpUrl
import com.localwifibrowser.discovery.NetworkEndpointProbe
import com.localwifibrowser.discovery.parsePreferredPorts
import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.session.PreferenceUrlCache
import com.localwifibrowser.session.WifiMonitor
import com.localwifibrowser.session.WifiSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

data class Navigation(
    val url: String,
    val token: Long,
    val generation: Long,
    val isReload: Boolean = false,
    val rememberOnSuccess: Boolean = false,
    val startedAtMs: Long = 0,
    val hasCommitted: Boolean = false,
    val finishedAtMs: Long? = null,
) {
    fun canReload(raw: String, wifiGeneration: Long): Boolean =
        hasCommitted && generation == wifiGeneration && HttpUrl.parse(raw)?.canonical() == url

    fun coalescesGo(canonicalUrl: String, wifiGeneration: Long, nowMs: Long): Boolean =
        generation == wifiGeneration && url == canonicalUrl &&
            (finishedAtMs?.let { nowMs - it < AppConfig.Browser.REPEATED_GO_SETTLE_MS }
                ?: (nowMs - startedAtMs < AppConfig.Browser.PENDING_GO_RETRY_AFTER_MS))

    val noticeAfterMs: Long
        get() = if (isReload) AppConfig.Browser.RELOAD_TARGET_MS else AppConfig.Browser.INITIAL_LOAD_NOTICE_MS
    val loadLabel: String get() = if (isReload) "Reload" else "Initial load"
    val openingStatus: String get() = if (isReload) "Refreshing $url…" else "Opening $url…"
    val slowStatus: String
        get() = "$loadLabel still in progress after ${noticeAfterMs.milliseconds}. Check Diagnostics for details."
    fun isPending(status: String): Boolean = status == openingStatus || status == slowStatus
}

data class BrowserUiState(
    val status: String = "Looking for Wi-Fi…",
    val choices: List<String> = emptyList(),
    val navigation: Navigation? = null,
    val diagnostics: String = "",
    val permissionBlocked: Boolean = false,
    val focusToken: Long = 0,
    val sessionGeneration: Long = 0,
    val network: Network? = null,
    val snapshot: NetworkSnapshot? = null,
)

class BrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val monitor = WifiMonitor(application)
    private val urls = PreferenceUrlCache(application)
    private val settings = application.getSharedPreferences(SETTINGS, android.content.Context.MODE_PRIVATE)
    private val ui = MutableStateFlow(BrowserUiState())
    val state: StateFlow<BrowserUiState> = ui

    private var session: WifiSession? = null
    private var discovery: Job? = null
    private var queuedGo: Job? = null
    private var queuedUrl: String? = null
    private var slowLoad: Job? = null
    private var discoveryToken = 0L
    private var navigationToken = 0L
    private var focusToken = 0L
    private var permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN
    private var routingDescription = "Routing has not been configured."
    private var discoveryDescription = "Waiting for Wi-Fi."
    private val discoveryLog = ArrayDeque<String>()
    private val transportLog = ArrayDeque<String>()

    init {
        if (!permissionGranted) {
            update(ui.value.copy(permissionBlocked = true, status = PERMISSION_DENIED))
        }
        refreshDiagnostics()
        viewModelScope.launch {
            monitor.events().collect { event ->
                onSession(event.generation, event.session)
            }
        }
    }

    fun setPermissionGranted(granted: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN || permissionGranted == granted) return
        permissionGranted = granted
        onSession(session?.snapshot?.generation ?: ui.value.sessionGeneration, session)
    }

    fun rediscover() {
        if (session == null || !permissionGranted) return
        startDiscovery(useCache = false)
    }

    fun submit(raw: String) {
        val current = session ?: return
        if (!permissionGranted) return
        val url = HttpUrl.parse(raw)?.canonical()
        if (url == null) {
            discoveryToken++
            discovery?.cancel()
            cancelQueuedGo()
            discoveryDescription = "Enter an HTTP or HTTPS URL on this Wi-Fi network."
            update(ui.value.copy(status = discoveryDescription, navigation = null))
            refreshDiagnostics()
            return
        }
        val generation = current.snapshot.generation
        val previous = ui.value.navigation
        if (queuedUrl == url || previous?.coalescesGo(url, generation, SystemClock.elapsedRealtime()) == true) return

        val isReload = previous?.canReload(url, generation) == true
        val token = ++discoveryToken
        val probes = discovery
        probes?.cancel()
        cancelQueuedGo()
        fun open() {
            discoveryDescription = if (isReload) "Refreshing the page without rediscovery."
                else "Opening the entered URL through the Wi-Fi proxy without a separate probe."
            navigate(url, isReload = isReload, rememberOnSuccess = true)
        }
        if (probes == null || probes.isCompleted) {
            open()
        } else {
            queuedUrl = url
            discoveryDescription = "Waiting for discovery connections to close."
            update(ui.value.copy(status = discoveryDescription, choices = emptyList()))
            refreshDiagnostics()
            queuedGo = viewModelScope.launch {
                probes.join()
                if (!still(token, generation)) return@launch
                queuedUrl = null
                open()
            }
        }
    }

    fun choose(url: String) {
        if (!permissionGranted || url !in ui.value.choices) return
        val parsed = HttpUrl.parse(url) ?: return
        cancelQueuedGo()
        session?.snapshot?.cacheKey?.let { urls.write(it, parsed.canonical()) }
        navigate(parsed.canonical())
    }

    fun savePorts(raw: String): String {
        val rendered = parsePreferredPorts(raw).joinToString(", ") { "${it.scheme}:${it.port}" }
        settings.edit().putString(PORTS, rendered).apply()
        refreshDiagnostics()
        return rendered
    }

    fun preferredPorts(): String = settings.getString(PORTS, null)
        ?: parsePreferredPorts(null).joinToString(", ") { "${it.scheme}:${it.port}" }

    fun updateRouting(description: String) {
        if (routingDescription == description) return
        routingDescription = description
        refreshDiagnostics()
    }

    fun noteTransport(message: String) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            transportLog.addLast(message)
            while (transportLog.size > AppConfig.Browser.DIAGNOSTIC_LOG_LIMIT) transportLog.removeFirst()
            refreshDiagnostics()
        }
    }

    fun reportPageResult(token: Long, url: String, failure: String? = null, originalUrl: String? = null) {
        val current = ui.value
        val navigation = current.navigation ?: return
        if (navigation.token != token) return
        val pending = navigation.isPending(current.status)
        if (!pending && (failure == null || !current.status.startsWith("Opened "))) return
        if (pending) slowLoad?.cancel()
        if (failure == null && navigation.rememberOnSuccess) {
            val active = session?.snapshot
            val committed = HttpUrl.parse(url)
            if (active?.generation == navigation.generation && permissionGranted && committed != null &&
                (committed.canonical() == navigation.url || HttpUrl.parse(originalUrl.orEmpty())?.canonical() == navigation.url)
            ) {
                active.cacheKey?.let { urls.write(it, committed.canonical()) }
            }
        }
        update(
            current.copy(
                status = failure ?: "Opened $url",
                navigation = navigation.copy(hasCommitted = failure == null, finishedAtMs = SystemClock.elapsedRealtime()),
            ),
        )
        if (pending) {
            val elapsed = SystemClock.elapsedRealtime() - navigation.startedAtMs
            noteTransport("${navigation.loadLabel} ${if (failure == null) "visible" else "failed"} after ${elapsed} ms: $url")
        }
    }

    private fun onSession(generation: Long, next: WifiSession?) {
        session = next
        discovery?.cancel()
        cancelQueuedGo()
        slowLoad?.cancel()
        discoveryLog.clear()
        discoveryToken += 1
        val permissionBlocked = !permissionGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        if (next == null || !permissionGranted) {
            update(
                ui.value.copy(
                    status = if (permissionBlocked) PERMISSION_DENIED else NO_WIFI,
                    choices = emptyList(),
                    navigation = null,
                    permissionBlocked = permissionBlocked,
                    sessionGeneration = generation,
                    network = null,
                    snapshot = next?.snapshot,
                ),
            )
            discoveryDescription = if (next == null) "Idle because no Wi-Fi network is selected." else "Waiting for local network permission."
            refreshDiagnostics()
            return
        }
        update(
            ui.value.copy(
                status = "Discovering a local web server…",
                choices = emptyList(),
                navigation = null,
                permissionBlocked = false,
                sessionGeneration = generation,
                network = next.network,
                snapshot = next.snapshot,
            ),
        )
        startDiscovery(useCache = true)
    }

    private fun startDiscovery(useCache: Boolean) {
        val current = session ?: return
        if (!permissionGranted) return
        val token = ++discoveryToken
        val expected = current.snapshot.generation
        cancelQueuedGo()
        val previous = discovery
        previous?.cancel()
        discoveryLog.clear()
        discovery = viewModelScope.launch {
            discoveryDescription = "Discovery in progress."
            update(
                ui.value.copy(
                    status = if (useCache) "Revalidating the saved server for this Wi-Fi network…"
                    else "Rediscovering local web servers…",
                    choices = emptyList(),
                    navigation = null,
                    diagnostics = diagnostics(),
                ),
            )
            // Keep the drain linked even if this replacement is canceled too.
            withContext(NonCancellable) { previous?.join() }
            ensureActive()
            val backend = backend(current)
            try {
                val outcome = engine(current, backend) { entry ->
                    if (still(token, expected)) {
                        discoveryLog.addLast(entry)
                        while (discoveryLog.size > AppConfig.Discovery.DIAGNOSTIC_LOG_LIMIT) discoveryLog.removeFirst()
                        refreshDiagnostics()
                    }
                }.discover(useCache)
                if (!still(token, expected)) return@launch
                apply(outcome)
            } finally {
                backend.close()
            }
        }
    }

    private fun cancelQueuedGo() {
        queuedGo?.cancel()
        queuedGo = null
        queuedUrl = null
    }

    private fun apply(outcome: DiscoveryOutcome) {
        when (outcome) {
            DiscoveryOutcome.Cancelled -> Unit
            is DiscoveryOutcome.NeedsManual -> {
                focusToken += 1
                discoveryDescription = outcome.reason
                update(ui.value.copy(status = outcome.reason, choices = emptyList(), focusToken = focusToken))
            }
            is DiscoveryOutcome.Results -> {
                val urls = outcome.urls.map { it.url.canonical() }
                discoveryDescription = "Verified ${urls.size} server(s) during ${outcome.stage.name.lowercase()}."
                if (urls.size == 1) {
                    val saved = urls.first()
                    session?.snapshot?.cacheKey?.let { key -> this.urls.write(key, saved) }
                    navigate(saved)
                } else {
                    update(ui.value.copy(status = "Multiple local servers responded. Choose one.", choices = urls))
                }
            }
        }
        refreshDiagnostics()
    }

    private fun navigate(url: String, isReload: Boolean = false, rememberOnSuccess: Boolean = false) {
        val generation = session?.snapshot?.generation ?: return
        val navigation = Navigation(
            url, ++navigationToken, generation, isReload, rememberOnSuccess, SystemClock.elapsedRealtime(),
        )
        slowLoad?.cancel()
        update(
            ui.value.copy(
                status = navigation.openingStatus,
                navigation = navigation,
                choices = ui.value.choices,
            ),
        )
        slowLoad = viewModelScope.launch {
            delay(navigation.noticeAfterMs)
            val current = ui.value
            if (current.navigation?.token == navigation.token && current.status == navigation.openingStatus) {
                update(current.copy(status = navigation.slowStatus))
                noteTransport("${navigation.loadLabel} not visible within ${navigation.noticeAfterMs} ms: $url")
            }
        }
        refreshDiagnostics()
    }

    private fun backend(current: WifiSession) = AndroidDiscoveryBackend(
        getApplication(),
        current.network,
        current.snapshot.interfaceName,
    )

    private fun engine(current: WifiSession, backend: AndroidDiscoveryBackend, trace: (String) -> Unit) = DiscoveryEngine(
        snapshot = current.snapshot,
        cache = urls,
        services = backend,
        reverse = backend,
        resolver = backend,
        probe = NetworkEndpointProbe(current.network),
        ports = parsePreferredPorts(settings.getString(PORTS, null)),
        stageTimeout = AppConfig.Discovery.STAGE_TIMEOUT_MS.milliseconds,
        overallTimeout = AppConfig.Discovery.TOTAL_TIMEOUT_MS.milliseconds,
        isCurrent = { session?.snapshot?.generation == current.snapshot.generation },
        trace = trace,
    )

    private fun still(token: Long, generation: Long): Boolean =
        token == discoveryToken && session?.snapshot?.generation == generation

    private fun refreshDiagnostics() {
        update(ui.value.copy(diagnostics = diagnostics()))
    }

    private fun diagnostics(): String {
        val snapshot = session?.snapshot
        val sdk = Build.VERSION.SDK_INT
        return buildString {
            appendLine("Wi-Fi interface: ${snapshot?.interfaceName ?: "not selected"}")
            appendLine("Addresses: ${snapshot?.ownAddresses?.joinToString().orEmpty().ifBlank { "unavailable" }}")
            appendLine("Gateway: ${snapshot?.gateway ?: "unavailable"}")
            appendLine(
                "DHCP server: ${snapshot?.dhcp ?: if (sdk < Build.VERSION_CODES.R) "unavailable before Android 11" else "unavailable"}",
            )
            appendLine("DNS servers: ${snapshot?.dnsServers?.joinToString().orEmpty().ifBlank { "unavailable" }}")
            appendLine("Cache identity: ${snapshot?.cacheKey ?: "unavailable; this network's URL is not saved"}")
            appendLine(
                "Local network permission: ${
                    when {
                        sdk < Build.VERSION_CODES.CINNAMON_BUN -> "not required on this Android version"
                        permissionGranted -> "granted"
                        else -> "denied"
                    }
                }",
            )
            appendLine("Scoped service discovery: ${if (sdk >= Build.VERSION_CODES.TIRAMISU) "available" else "skipped before Android 13"}")
            appendLine("Unicast reverse DNS: ${if (sdk >= Build.VERSION_CODES.Q) "available" else "skipped before Android 10"}")
            appendLine("Multicast DNS: ${if (snapshot?.interfaceName.isNullOrBlank()) "skipped, no interface name" else "available"}")
            appendLine("Preferred ports: ${preferredPorts()}")
            appendLine("Discovery: $discoveryDescription")
            if (discoveryLog.isNotEmpty()) {
                appendLine("Discovery probes:")
                discoveryLog.forEach { appendLine("  $it") }
            }
            appendLine("Routing: $routingDescription")
            appendLine("Reachability and tunnel log:")
            if (transportLog.isEmpty()) appendLine("  none observed") else transportLog.forEach { appendLine("  $it") }
            append("Limits: service-worker fetches are disabled. Downloads and non-HTTP schemes are blocked. WebRTC UDP is not proxied. A missing DNS or mDNS answer is normal and discovery continues.")
        }
    }

    private fun update(value: BrowserUiState) {
        ui.value = value
    }

    private companion object {
        const val SETTINGS = "browser_settings"
        const val PORTS = "preferred_ports"
        const val PERMISSION_DENIED =
            "Local network permission is denied. Grant it to discover and open servers on this Wi-Fi network."
        const val NO_WIFI = "Wi-Fi is not connected. Local browsing stays off cellular."
    }
}
