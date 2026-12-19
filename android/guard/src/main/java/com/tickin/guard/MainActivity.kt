package com.tickin.guard

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.tickin.core.GateLogic
import com.tickin.core.QrVerification
import com.tickin.core.Ticket
import com.tickin.core.TicketQr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.mindrot.jbcrypt.BCrypt
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private val database by lazy { GuardDatabase.get(this) }
    private var lastQr = ""
    private var lastQrDismissedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val deviceId = getOrCreateDeviceId()
        setContent {
            var sessionError by remember { mutableStateOf<String?>(null) }
            var session by remember {
                mutableStateOf(
                    try {
                        GuardSessionStore.load(this@MainActivity)
                    } catch (error: Exception) {
                        sessionError = "Saved session could not be decrypted: ${error.message ?: "sign in again"}"
                        null
                    }
                )
            }
            var activeScan by remember { mutableStateOf<GuardScanEntity?>(null) }
            var connectivity by remember { mutableStateOf(GuardConnectivity()) }
            var isLive by remember { mutableStateOf(false) }
            var isSigningIn by remember { mutableStateOf(false) }
            var syncingPending by remember { mutableStateOf(false) }
            var banner by remember { mutableStateOf(sessionError) }
            var direction by remember { mutableStateOf("IN") }
            var torchEnabled by remember { mutableStateOf(false) }
            var cameraControl by remember { mutableStateOf<CameraControl?>(null) }
            var exitScanning by remember { mutableStateOf(false) }
            var overrideHash by remember { mutableStateOf<String?>(null) }
            var recentScans by remember { mutableStateOf(emptyList<GuardScanEntity>()) }
            var pendingCount by remember { mutableStateOf(0) }
            var batteryPercent by remember { mutableStateOf(readBatteryPercent()) }
            val dao = remember { database.dao() }
            val scanGate = remember { AtomicBoolean(false) }
            val scanPaused = remember { AtomicBoolean(false) }
            val resolvingPending = remember { AtomicBoolean(false) }
            LaunchedEffect(activeScan) {
                val showingResult = activeScan != null
                scanPaused.set(showingResult)
                if (!showingResult) scanGate.set(false)
            }

            fun applyConnectivityUpdate(update: String) {
                connectivity = when (update) {
                    "HOST" -> connectivity.hostAvailable()
                    "CLOUD" -> connectivity.cloudAvailable()
                    "HOST_UNREACHABLE" -> connectivity.hostUnavailable()
                    "CLOUD_UNREACHABLE" -> connectivity.cloudUnavailable()
                    "OFFLINE" -> connectivity.bothUnavailable()
                    else -> connectivity
                }
            }

            LaunchedEffect(Unit) {
                activeScan = withContext(Dispatchers.IO) { dao.latestUnacknowledged() }
                recentScans = withContext(Dispatchers.IO) { dao.pendingSync(5) }
                pendingCount = withContext(Dispatchers.IO) { dao.pendingSync(1000).size }
                val cachedSettings = withContext(Dispatchers.IO) { dao.settings() }
                exitScanning = cachedSettings?.exitScanning == true
                overrideHash = cachedSettings?.overrideHash
                isLive = cachedSettings?.liveFrom != null
            }

            LaunchedEffect(activeScan?.scanId, activeScan?.reason, session?.deviceId) {
                val pending = activeScan ?: return@LaunchedEffect
                if (pending.reason != "PENDING") return@LaunchedEffect
                val savedSession = session ?: return@LaunchedEffect
                if (!resolvingPending.compareAndSet(false, true)) return@LaunchedEffect
                val resolved = try {
                    resolveScan(pending, savedSession, dao) { state ->
                        applyConnectivityUpdate(state)
                        banner = state.takeIf { it.startsWith("Pending") }
                    }
                } catch (error: Exception) {
                    banner = "Scan check failed: ${error.message ?: "storage error"}"
                    pending.copy(accepted = false, reason = "CHECK_FAILED", source = "LOCAL")
                } finally {
                    resolvingPending.set(false)
                }
                if (activeScan?.scanId == pending.scanId) {
                    activeScan = resolved
                }
            }

            LaunchedEffect(session?.deviceId, session?.hostId) {
                val saved = session ?: return@LaunchedEffect
                var lastCloudProbeAt = 0L
                var lastHostDiscoveryAt = 0L
                while (true) {
                    if (GuardCircuitBreaker.shouldAttempt(this@MainActivity, "host")) {
                        try {
                            val me = try {
                                withContext(Dispatchers.IO) {
                                    authenticatedHost(saved, "/me")
                                }
                            } catch (initialError: Exception) {
                                val now = SystemClock.elapsedRealtime()
                                if (lastHostDiscoveryAt != 0L &&
                                    now - lastHostDiscoveryAt < HOST_REDISCOVERY_INTERVAL_MS
                                ) {
                                    throw initialError
                                }
                                lastHostDiscoveryAt = now
                                rediscoverHost(saved) ?: throw initialError
                            }
                            GuardCircuitBreaker.succeeded(this@MainActivity, "host")
                            applyConnectivityUpdate(
                                if (me.first.optBoolean("ok")) "HOST" else "HOST_UNREACHABLE"
                            )
                            if (banner?.startsWith("Host unreachable at the saved address") == true) {
                                banner = null
                            }
                            val reportedHostId = me.first.optString("host_id").takeIf(String::isNotBlank)
                            if (reportedHostId != null && reportedHostId != saved.hostId) {
                                withContext(Dispatchers.IO) {
                                    if (saved.hostId != null) dao.markHostUnconfirmed()
                                    saved.hostId = reportedHostId
                                    GuardSessionStore.save(this@MainActivity, saved)
                                }
                                session = saved
                            }
                        } catch (_: Exception) {
                            GuardCircuitBreaker.failed(this@MainActivity, "host")
                            applyConnectivityUpdate("HOST_UNREACHABLE")
                            banner = "Host unreachable at the saved address. Cloud fallback is active; reconnecting automatically."
                        }
                    } else {
                        applyConnectivityUpdate("HOST_UNREACHABLE")
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastCloudProbeAt >= CLOUD_PROBE_INTERVAL_MS &&
                        GuardCircuitBreaker.shouldAttempt(this@MainActivity, "cloud")
                    ) {
                        lastCloudProbeAt = now
                        try {
                            // An empty offline-sync batch authenticates the session without changing scan data.
                            authenticatedCloud(saved, "guard_sync_offline") { token ->
                                JSONObject()
                                    .put("p_token", token)
                                    .put("p_scans", JSONArray())
                            }
                            GuardCircuitBreaker.succeeded(this@MainActivity, "cloud")
                            applyConnectivityUpdate("CLOUD")
                        } catch (error: Exception) {
                            GuardCircuitBreaker.failed(this@MainActivity, "cloud")
                            applyConnectivityUpdate("CLOUD_UNREACHABLE")
                            if (!connectivity.hostReachable) {
                                banner = "Supabase is unreachable: ${error.message ?: "connection failed"}. Scans remain saved on this phone."
                            }
                        }
                    }

                    try {
                        syncPending(session ?: saved, dao, statusUpdate = { newStatus ->
                            applyConnectivityUpdate(newStatus)
                        })
                    } catch (error: Exception) {
                        banner = "Pending scan sync failed: ${error.message ?: error.javaClass.simpleName}"
                    }
                    if (connectivity.hostReachable) {
                        try {
                            val hasHostPending = withContext(Dispatchers.IO) {
                                dao.pendingSync(1000).any { !it.hostSynced && it.accepted != null } ||
                                    dao.latestUnacknowledged() != null
                            }
                            if (!hasHostPending) {
                                refreshRoster(session ?: saved, dao)
                                val latestSettings = withContext(Dispatchers.IO) { dao.settings() }
                                exitScanning = latestSettings?.exitScanning == true
                                overrideHash = latestSettings?.overrideHash
                                isLive = latestSettings?.liveFrom != null
                            }
                        } catch (error: Exception) {
                            banner = "Host roster refresh failed: ${error.message ?: "unknown error"}"
                        }
                    }
                    withContext(Dispatchers.IO) {
                        recentScans = dao.pendingSync(5)
                        pendingCount = dao.pendingSync(1000).size
                    }
                    delay(if (connectivity.hostReachable) POLL_INTERVAL_MS else CIRCUIT_PROBE_MS)
                }
            }

            GuardTheme {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        Surface(
                            modifier = Modifier.fillMaxWidth().statusBarsPadding(),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("TICKIN GUARD", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                    Text(
                                        when {
                                            session == null -> "Gate admission"
                                            connectivity.hostReachable -> "Signed in · Host connected"
                                            connectivity.cloudReachable -> "Signed in · Cloud fallback; Host offline"
                                            connectivity.checked -> "Signed in · Offline"
                                            else -> "Signed in · Checking connection"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                GuardStatusPill(connectivity.label)
                            }
                        }
                    }
                ) { contentPadding ->
                Surface(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
                    if (session == null) {
                        LoginScreen(
                            onLogin = { hostIp, username, password ->
                                lifecycleScope.launch {
                                    isSigningIn = true
                                    banner = "Signing in and preparing offline roster..."
                                    try {
                                        val loggedIn = withContext(Dispatchers.IO) {
                                            login(hostIp, username, password, deviceId, dao)
                                        }
                                        session = loggedIn.session
                                        val cachedSettings = withContext(Dispatchers.IO) { dao.settings() }
                                        exitScanning = cachedSettings?.exitScanning == true
                                        overrideHash = cachedSettings?.overrideHash
                                        isLive = cachedSettings?.liveFrom != null
                                        connectivity = GuardConnectivity(
                                            hostReachable = loggedIn.hostReachable,
                                            cloudReachable = loggedIn.cloudReachable,
                                            checked = true
                                        )
                                        banner = loggedIn.warning
                                            ?: if (loggedIn.hostReachable) null else "Host unavailable; cloud fallback is active."
                                        activeScan = withContext(Dispatchers.IO) { dao.latestUnacknowledged() }
                                    } catch (error: Exception) {
                                        banner = "Sign-in failed: ${error.message ?: error.javaClass.simpleName}"
                                    } finally {
                                        isSigningIn = false
                                    }
                                }
                            },
                            banner = banner,
                            isLoading = isSigningIn
                        )
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ModePill(isLive)
                            if (batteryPercent < 20) {
                                GuardNotice("Low battery ($batteryPercent%). Connect a power bank.", isError = true)
                            }
                            banner?.let {
                                GuardNotice(
                                    it,
                                    isError = it.contains("failed", ignoreCase = true) ||
                                        it.contains("unavailable", ignoreCase = true)
                                )
                            }
                            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                if (activeScan != null) {
                                    ResultScreen(
                                        scan = activeScan!!,
                                        modifier = Modifier.fillMaxSize().zIndex(1f),
                                    onOfflineChoice = { admit ->
                                        lifecycleScope.launch {
                                            val current = activeScan!!
                                            val chosen = try {
                                                withContext(Dispatchers.IO) {
                                                    database.runInTransaction<GuardScanEntity> {
                                                        val stored = dao.scan(current.scanId)
                                                            ?: throw IllegalStateException("The pending scan is missing.")
                                                        check(stored.reason == "OFFLINE_CHOICE" && stored.accepted == null) {
                                                            "This offline decision has already been submitted."
                                                        }
                                                        stored.copy(
                                                            accepted = admit,
                                                            reason = if (admit) "OK" else "DENIED_BY_GUARD",
                                                            source = "GUARD_OFFLINE",
                                                            hostSynced = false,
                                                            cloudSynced = false
                                                        ).also(dao::saveScan)
                                                    }
                                                }
                                            } catch (error: Exception) {
                                                banner = "Could not save this decision. No admission was recorded: ${error.message ?: "storage error"}"
                                                activeScan = current.copy(accepted = false, reason = "DISK_WRITE_FAILED")
                                                notifyScanResult(false)
                                                return@launch
                                            }
                                            activeScan = chosen
                                            notifyScanResult(chosen.accepted == true)
                                            try {
                                                syncPending(session!!, dao, statusUpdate = ::applyConnectivityUpdate)
                                            } catch (error: Exception) {
                                                banner = "Saved on this phone; sync pending: ${error.message ?: "connection unavailable"}"
                                            }
                                            pendingCount = withContext(Dispatchers.IO) { dao.pendingSync(1000).size }
                                        }
                                    },
                                    onAcknowledge = {
                                        val shown = activeScan!!
                                        lastQr = shown.qr
                                        lastQrDismissedAt = SystemClock.elapsedRealtime()
                                        lifecycleScope.launch {
                                            try {
                                                withContext(Dispatchers.IO) { dao.acknowledge(shown.scanId) }
                                                activeScan = null
                                                recentScans = withContext(Dispatchers.IO) { dao.pendingSync(5) }
                                            } catch (error: Exception) {
                                                banner = "Could not save result acknowledgement: ${error.message ?: "storage error"}"
                                            }
                                        }
                                    }
                                )
                                }
                                val cameraPermission = rememberLauncherForActivityResult(
                                    ActivityResultContracts.RequestPermission()
                                ) { granted ->
                                    if (!granted) banner = "Camera permission is required to scan tickets."
                                }
                                if (ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    GuardCamera(
                                        modifier = Modifier.fillMaxSize()
                                            .clip(RoundedCornerShape(24.dp))
                                            .background(Color(0xFF17211D)),
                                        paused = scanPaused,
                                        onCameraControl = { cameraControl = it },
                                        onCameraError = { banner = "Camera error: $it" },
                                        onQr = { qr ->
                                            if (scanPaused.get()) return@GuardCamera
                                            if (qr == lastQr &&
                                                SystemClock.elapsedRealtime() - lastQrDismissedAt < RESCAN_COOLDOWN_MS
                                            ) return@GuardCamera
                                            if (!scanGate.compareAndSet(false, true)) return@GuardCamera
                                            val savedSession = session
                                            if (savedSession == null) {
                                                scanGate.set(false)
                                                return@GuardCamera
                                            }
                                            lifecycleScope.launch {
                                                val pending = try {
                                                    withContext(Dispatchers.IO) {
                                                        createPendingScan(qr, direction, dao)
                                                    }
                                                } catch (error: Exception) {
                                                    banner = "Scan could not be saved; no admission: ${error.message ?: "storage error"}"
                                                    activeScan = unsavedFailureScan(qr, direction)
                                                    return@launch
                                                }
                                                if (pending.reason == "PENDING") {
                                                    resolvingPending.set(true)
                                                }
                                                activeScan = pending
                                                if (pending.reason != "PENDING") {
                                                    notifyScanResult(false)
                                                } else {
                                                    val resolved = try {
                                                        resolveScan(pending, savedSession, dao) { newStatus ->
                                                            banner = newStatus.takeIf { it.startsWith("Pending") }
                                                            applyConnectivityUpdate(newStatus)
                                                        }
                                                    } catch (error: Exception) {
                                                        banner = "Scan result could not be saved; no green confirmation: ${error.message ?: "storage error"}"
                                                        pending.copy(accepted = false, reason = "DISK_WRITE_FAILED")
                                                    } finally {
                                                        resolvingPending.set(false)
                                                    }
                                                    if (activeScan?.scanId == pending.scanId) {
                                                        activeScan = resolved
                                                        if (resolved.reason != "OFFLINE_CHOICE") {
                                                            notifyScanResult(resolved.accepted == true)
                                                        }
                                                        if (resolved.accepted != null &&
                                                            (!resolved.hostSynced || !resolved.cloudSynced)
                                                        ) {
                                                            val currentSession = session
                                                            if (currentSession != null) {
                                                                lifecycleScope.launch {
                                                                    try {
                                                                        syncPending(
                                                                            currentSession,
                                                                            dao,
                                                                            statusUpdate = ::applyConnectivityUpdate
                                                                        )
                                                                    } catch (error: Exception) {
                                                                        banner = "Decision saved; cloud sync is pending: " +
                                                                            (error.message ?: "connection unavailable")
                                                                    } finally {
                                                                        pendingCount = withContext(Dispatchers.IO) {
                                                                            dao.pendingSync(1000).size
                                                                        }
                                                                        recentScans = withContext(Dispatchers.IO) {
                                                                            dao.pendingSync(5)
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                pendingCount = withContext(Dispatchers.IO) { dao.pendingSync(1000).size }
                                            }
                                        }
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Button(onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }) {
                                            Text("Allow camera")
                                        }
                                    }
                                }
                            }
                            if (activeScan == null) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(22.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (exitScanning) {
                                        OutlinedButton(onClick = { direction = if (direction == "IN") "OUT" else "IN" }) {
                                            Text("Direction: $direction")
                                        }
                                    }
                                    OutlinedButton(onClick = {
                                        torchEnabled = !torchEnabled
                                        cameraControl?.enableTorch(torchEnabled)
                                    }) { Text(if (torchEnabled) "Torch on" else "Torch off") }
                                    OutlinedButton(
                                        enabled = pendingCount == 0,
                                        onClick = {
                                            GuardSessionStore.clear(this@MainActivity)
                                            session = null
                                            banner = null
                                        }
                                    ) { Text("Sign out / switch user") }
                                }
                                OverrideEntry(
                                    overrideHash = overrideHash,
                                    onMessage = { banner = it },
                                    onActivated = { banner = "Supervisor override active for 30 minutes." }
                                )
                                }
                                }
                            }
                            GuardSyncDropdown(
                                pendingCount = pendingCount,
                                recentScans = recentScans,
                                syncing = syncingPending,
                                onSync = {
                                    val savedSession = session
                                    if (savedSession != null) {
                                        lifecycleScope.launch {
                                            syncingPending = true
                                            banner = null
                                            try {
                                                syncPending(savedSession, dao, statusUpdate = ::applyConnectivityUpdate)
                                                pendingCount = withContext(Dispatchers.IO) {
                                                    dao.pendingSync(1000).size
                                                }
                                                recentScans = withContext(Dispatchers.IO) { dao.pendingSync(5) }
                                                banner = if (pendingCount == 0) {
                                                    "All saved scans have synced."
                                                } else {
                                                    "$pendingCount scan(s) are still syncing; automatic retries will continue."
                                                }
                                            } catch (error: Exception) {
                                                banner = "Sync failed. Scans are saved on this phone and will retry: " +
                                                    (error.message ?: error.javaClass.simpleName)
                                            } finally {
                                                syncingPending = false
                                            }
                                        }
                                    }
                                }
                            )
                        }
                        }
                    }
                }
            }
        }
    }

    private suspend fun login(
        hostIp: String,
        username: String,
        password: String,
        deviceId: String,
        dao: GuardDao
    ): GuardLoginResult {
        require(hostIp.matches(Regex("""(?:\d{1,3}\.){3}\d{1,3}""")) &&
            hostIp.split('.').all { it.toIntOrNull()?.let { value -> value in 0..255 } == true }
        ) { "Enter a valid host IPv4 address." }
        val loginBody = JSONObject()
            .put("username", username.trim())
            .put("password", password)
            .put("device_id", deviceId)
        var hostResponse: JSONObject? = null
        var hostFailure: Exception? = null
        try {
            hostResponse = GuardNetwork.host(this, hostIp, "/login", loginBody)
        } catch (error: Exception) {
            hostFailure = error
            hostResponse = null
        }
        var cloudResponse: JSONObject? = null
        var cloudFailure: Exception? = null
        try {
            cloudResponse = GuardNetwork.cloudRpc(
                this,
                "guard_login",
                JSONObject()
                    .put("p_username", username.trim())
                    .put("p_password", password)
                    .put("p_device", deviceId)
            )
        } catch (error: Exception) {
            cloudFailure = error
            cloudResponse = null
        }
        if (hostResponse == null && cloudResponse == null) {
            error(
                "Host sign-in failed (${hostFailure?.message ?: "unavailable"}); " +
                    "Supabase sign-in failed (${cloudFailure?.message ?: "unavailable"})."
            )
        }
        val hostToken = hostResponse?.optString("token")?.takeIf(String::isNotBlank)
        val cloudToken = cloudResponse?.optString("token")?.takeIf(String::isNotBlank)
        val base = hostResponse ?: cloudResponse!!
        val session = GuardSession(
            hostIp = hostIp,
            username = username.trim(),
            password = password,
            deviceId = deviceId,
            hostToken = hostToken,
            cloudToken = cloudToken,
            staffId = base.optString("staff_id").takeIf(String::isNotBlank),
            displayName = base.optString("display_name").takeIf(String::isNotBlank),
            hostId = hostResponse?.optString("host_id")?.takeIf(String::isNotBlank)
        )
        var warning: String? = null
        if (hostResponse != null && hostToken != null) {
            try {
                refreshRoster(session, dao)
            } catch (error: Exception) {
                val cloudSettings = cloudResponse?.optJSONObject("settings")
                if (cloudSettings == null) {
                    throw IllegalStateException("Signed in, but the host roster could not be cached: ${error.message}")
                }
                dao.saveSettings(cloudSettings.toGuardSettings(0, "", null, Instant.now().toString()))
                warning = "Host roster is unavailable; cloud scans work, but offline decisions are disabled until roster sync."
            }
        } else {
            val cloudSettings = cloudResponse?.optJSONObject("settings")
            if (cloudSettings != null) dao.saveSettings(cloudSettings.toGuardSettings(0, "", null, Instant.now().toString()))
        }
        GuardSessionStore.save(this, session)
        return GuardLoginResult(session, hostResponse != null, cloudResponse != null, warning)
    }

    private suspend fun authenticatedHost(
        session: GuardSession,
        path: String,
        body: JSONObject? = null
    ): Pair<JSONObject, GuardSession> = withContext(Dispatchers.IO) {
        try {
            GuardNetwork.host(this@MainActivity, session.hostIp, path, body, session.hostToken) to session
        } catch (requestError: GuardHttpException) {
            if (requestError.status != 401 && requestError.code != "AUTH") throw requestError
            val login = GuardNetwork.host(
                this@MainActivity,
                session.hostIp,
                "/login",
                JSONObject()
                    .put("username", session.username)
                    .put("password", session.password)
                    .put("device_id", session.deviceId)
            )
            val token = login.optString("token").takeIf(String::isNotBlank)
                ?: throw IllegalStateException("Host re-login returned no token.")
            val newHostId = login.optString("host_id").takeIf(String::isNotBlank)
            if (newHostId != null && session.hostId != null && newHostId != session.hostId) {
                database.runInTransaction { database.dao().markHostUnconfirmed() }
            }
            session.hostToken = token
            if (newHostId != null) session.hostId = newHostId
            GuardSessionStore.save(this@MainActivity, session)
            GuardNetwork.host(this@MainActivity, session.hostIp, path, body, token) to session
        }
    }

    private suspend fun rediscoverHost(session: GuardSession): Pair<JSONObject, GuardSession>? {
        val candidate = withContext(Dispatchers.IO) {
            GuardNetwork.discoverHostIp(this@MainActivity, timeoutMs = 1_500L)
                ?: GuardNetwork.gatewayAddress(this@MainActivity)
        } ?: return null
        if (candidate == session.hostIp) return null

        val health = withContext(Dispatchers.IO) {
            GuardNetwork.host(
                this@MainActivity,
                candidate,
                "/health",
                connectTimeout = 800,
                readTimeout = 800
            )
        }
        if (!health.optBoolean("ok")) return null

        val previousHostIp = session.hostIp
        session.hostIp = candidate
        return try {
            val response = authenticatedHost(session, "/me")
            check(response.first.optBoolean("ok")) { "Discovered host did not confirm the session." }
            GuardSessionStore.save(this@MainActivity, session)
            response
        } catch (error: Exception) {
            session.hostIp = previousHostIp
            GuardSessionStore.save(this@MainActivity, session)
            throw error
        }
    }

    private suspend fun authenticatedCloud(
        session: GuardSession,
        function: String,
        body: (String) -> JSONObject
    ): JSONObject = withContext(Dispatchers.IO) {
        val currentToken = session.cloudToken ?: refreshCloudSession(session)
        try {
            GuardNetwork.cloudRpc(this@MainActivity, function, body(currentToken))
        } catch (requestError: GuardHttpException) {
            if (requestError.code != "AUTH" && requestError.status != 401) throw requestError
            val refreshed = refreshCloudSession(session)
            GuardNetwork.cloudRpc(this@MainActivity, function, body(refreshed))
        }
    }

    private fun refreshCloudSession(session: GuardSession): String {
        val login = GuardNetwork.cloudRpc(
            this,
            "guard_login",
            JSONObject()
                .put("p_username", session.username)
                .put("p_password", session.password)
                .put("p_device", session.deviceId)
        )
        val token = login.optString("token").takeIf(String::isNotBlank)
            ?: error("Cloud re-login returned no token.")
        session.cloudToken = token
        GuardSessionStore.save(this, session)
        return token
    }

    private suspend fun refreshRoster(session: GuardSession, dao: GuardDao) {
        val response = withContext(Dispatchers.IO) {
            GuardNetwork.host(this@MainActivity, session.hostIp, "/roster", token = session.hostToken)
        }
        val rawTickets = response.optJSONArray("tickets") ?: error("Host roster has no tickets.")
        val tickets = (0 until rawTickets.length()).map { rawTickets.getJSONObject(it).toGuardTicket() }
        val computedHash = GateLogic.rosterHash(tickets.map { it.toCoreTicket() })
        val rosterHash = response.optString("roster_hash")
        require(rosterHash.equals(computedHash, ignoreCase = true)) { "Host roster hash verification failed." }
        val settings = response.optJSONObject("settings") ?: error("Host roster has no settings.")
        val storedSettings = settings.toGuardSettings(
            response.optLong("roster_rev", -1),
            rosterHash,
            session.hostId,
            response.optString("server_time", Instant.now().toString())
        )
        require(storedSettings.rosterRevision >= 0) { "Host roster revision is invalid." }
        withContext(Dispatchers.IO) {
            database.runInTransaction {
                dao.clearTickets()
                dao.saveTickets(tickets)
                dao.saveSettings(storedSettings)
            }
        }
    }

    private suspend fun createPendingScan(qr: String, direction: String, dao: GuardDao): GuardScanEntity =
        withContext(Dispatchers.IO) {
            val settings = dao.settings()
            val verification = settings?.let {
                TicketQr.verify(qr, it.eventCode, it.ticketPublicKey.orEmpty())
            } ?: QrVerification.Invalid("NOT_READY")
            val ticket = (verification as? QrVerification.Valid)?.ticket
            val valid = ticket != null
            val cachedTicket = ticket?.let { dao.ticket(it.ticketId) }
            val scan = GuardScanEntity(
                scanId = UUID.randomUUID().toString(),
                qr = qr,
                ticketId = ticket?.ticketId,
                codeVersion = ticket?.codeVersion,
                ticketNo = ticket?.ticketNo,
                classCode = ticket?.classCode,
                className = cachedTicket?.className,
                rollNo = ticket?.rollNo,
                name = ticket?.name,
                direction = direction,
                accepted = if (valid) null else false,
                reason = if (valid) "PENDING" else "INVALID_${(verification as QrVerification.Invalid).reason}",
                source = "LOCAL",
                snapshotId = settings?.snapshotId ?: "none",
                scannedAt = Instant.now().toString(),
                hostSynced = !valid,
                cloudSynced = !valid,
                acknowledged = false
            )
            dao.saveScan(scan)
            scan
        }

    private suspend fun resolveScan(
        scan: GuardScanEntity,
        session: GuardSession,
        dao: GuardDao,
        statusUpdate: (String) -> Unit
    ): GuardScanEntity {
        val body = JSONObject()
            .put("scan_id", scan.scanId)
            .put("qr", scan.qr)
            .put("direction", scan.direction)
            .put("device_id", session.deviceId)
        var hostResponded = false
        if (GuardCircuitBreaker.shouldAttempt(this, "host")) {
            try {
                val response = withContext(Dispatchers.IO) {
                    authenticatedHost(session, "/scan", body).first
                }
                GuardCircuitBreaker.succeeded(this, "host")
                hostResponded = true
                statusUpdate("HOST")
                if (response.optString("reason") != "NOT_SYNCED") {
                    return saveResponse(scan, response, "HOST", dao)
                }
            } catch (_: Exception) {
                GuardCircuitBreaker.failed(this, "host")
                statusUpdate("HOST_UNREACHABLE")
            }
        } else {
            statusUpdate("HOST_UNREACHABLE")
        }

        if (GuardCircuitBreaker.shouldAttempt(this, "cloud")) {
            try {
                val response = authenticatedCloud(session, "guard_scan") { token ->
                    JSONObject()
                        .put("p_token", token)
                        .put("p_scan_id", scan.scanId)
                        .put("p_ticket_id", scan.ticketId)
                        .put("p_code_version", scan.codeVersion)
                        .put("p_direction", scan.direction)
                        .put("p_device", session.deviceId)
                }
                GuardCircuitBreaker.succeeded(this, "cloud")
                statusUpdate("CLOUD")
                return saveResponse(scan, response, "CLOUD", dao)
            } catch (_: Exception) {
                GuardCircuitBreaker.failed(this, "cloud")
                statusUpdate(if (hostResponded) "CLOUD_UNREACHABLE" else "OFFLINE")
            }
        }

        statusUpdate(if (hostResponded) "HOST" else "OFFLINE")
        val offline = offlineDecision(scan, dao)
        withContext(Dispatchers.IO) { dao.saveScan(offline) }
        return offline
    }

    private suspend fun saveResponse(
        scan: GuardScanEntity,
        response: JSONObject,
        source: String,
        dao: GuardDao
    ): GuardScanEntity = withContext(Dispatchers.IO) {
        if (!response.optBoolean("ok")) error(response.optString("error", "SERVER_ERROR"))
        val reason = response.optString("reason", "BAD_RESPONSE")
        val ticketId = scan.ticketId
        val saved = scan.copy(
            className = response.optString("class_name").takeIf(String::isNotBlank) ?: scan.className,
            firstEntryAt = response.nullableString("first_entry_at") ?: scan.firstEntryAt,
            firstEntryGate = response.nullableString("first_entry_gate") ?: scan.firstEntryGate,
            accepted = response.optBoolean("accepted"),
            reason = reason,
            source = source,
            hostSynced = source == "HOST",
            cloudSynced = source == "CLOUD",
            acknowledged = false
        )
        dao.saveScan(saved)
        if (ticketId != null) {
            val ticket = dao.ticket(ticketId)
            if (ticket != null) {
                dao.saveTickets(
                    dao.tickets().map {
                        if (it.id == ticket.id) it.copy(
                            entryCount = response.optInt("entry_count", it.entryCount),
                            inside = response.optBoolean("is_inside", it.inside),
                            firstEntryAt = response.optString("first_entry_at")
                                .takeIf { value -> value.isNotBlank() && value != "null" }
                        ) else it
                    }
                )
            }
        }
        saved
    }

    private suspend fun offlineDecision(scan: GuardScanEntity, dao: GuardDao): GuardScanEntity =
        withContext(Dispatchers.IO) {
            val settings = dao.settings()
            val ticketEntity = scan.ticketId?.let(dao::ticket)
            if (settings == null || ticketEntity == null) {
                return@withContext scan.copy(accepted = false, reason = "NOT_SYNCED", source = "LOCAL")
            }
            val recent = dao.scansForTicket(ticketEntity.id)
                .filter {
                    it.scanId != scan.scanId && it.accepted == true && it.source == "GUARD_OFFLINE" &&
                        it.snapshotId == settings.snapshotId
                }
                .sortedBy { it.scannedAt }
            var count = ticketEntity.entryCount
            var inside = ticketEntity.inside
            var firstEntry = ticketEntity.firstEntryAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            recent.forEach { entry ->
                when (entry.direction) {
                    "IN" -> {
                        count += 1
                        inside = true
                        if (firstEntry == null) firstEntry = Instant.parse(entry.scannedAt)
                    }
                    "OUT" -> inside = false
                }
            }
            val ticket = ticketEntity.toCoreTicket().copy(
                entryCount = count,
                inside = inside,
                firstEntryAt = firstEntry
            )
            val decision = GateLogic.decide(
                ticket,
                scan.codeVersion ?: 0,
                scan.direction,
                settings.maxEntries,
                settings.exitScanning
            )
            val overrideActive = getSharedPreferences(OVERRIDE_PREFS, Context.MODE_PRIVATE)
                .getLong(OVERRIDE_UNTIL, 0) > System.currentTimeMillis()
            val canOfferAdmit = settings.allowOfflineAdmit || overrideActive
            when {
                !decision.accepted -> scan.copy(
                    accepted = false,
                    reason = decision.reason,
                    source = "LOCAL",
                    firstEntryAt = if (decision.reason == "ALREADY_USED") firstEntry?.toString() else scan.firstEntryAt
                )
                canOfferAdmit -> scan.copy(accepted = null, reason = "OFFLINE_CHOICE", source = "GUARD_OFFLINE")
                else -> scan.copy(
                    accepted = false,
                    reason = "NO_CONNECTION_CALL_ORGANISER",
                    source = "LOCAL"
                )
            }
        }

    private suspend fun syncPending(
        session: GuardSession,
        dao: GuardDao,
        statusUpdate: (String) -> Unit
    ) {
        while (true) {
            val pending = withContext(Dispatchers.IO) {
                dao.pendingSync(500).filter { it.accepted != null && it.reason != "PENDING" }
            }
            if (pending.isEmpty()) return
            val toHost = pending.filter { !it.hostSynced }
            var hostFailed = toHost.isNotEmpty()
            var hostRejected = false
            if (toHost.isNotEmpty() && GuardCircuitBreaker.shouldAttempt(this, "host")) {
                try {
                    val reply = authenticatedHost(
                        session,
                        "/scans/offline",
                        JSONObject().put("scans", JSONArray().apply {
                            toHost.forEach { put(it.toHostOfflineJson(session.deviceId)) }
                        })
                    ).first
                    GuardCircuitBreaker.succeeded(this, "host")
                    val rejected = reply.optJSONArray("rejected") ?: JSONArray()
                    val rejectedIds = (0 until rejected.length()).map { rejected.optString(it) }.toSet()
                    withContext(Dispatchers.IO) {
                        toHost.forEach { scan ->
                            if (scan.scanId !in rejectedIds) {
                                dao.saveScan(scan.copy(hostSynced = true, cloudSynced = false))
                            }
                        }
                    }
                    hostFailed = false
                    hostRejected = rejectedIds.isNotEmpty()
                    statusUpdate("HOST")
                    statusUpdate(
                        if (hostRejected) "Pending scans rejected by host; trying cloud."
                        else "HOST"
                    )
                } catch (_: Exception) {
                    GuardCircuitBreaker.failed(this, "host")
                    statusUpdate("HOST_UNREACHABLE")
                }
            } else if (toHost.isNotEmpty()) {
                statusUpdate("HOST_UNREACHABLE")
            }

            val afterHost = withContext(Dispatchers.IO) {
                dao.pendingSync(500).filter { it.accepted != null && it.reason != "PENDING" }
            }
            val toCloud = afterHost.filter { !it.cloudSynced }
            if (toCloud.isNotEmpty() && GuardCircuitBreaker.shouldAttempt(this, "cloud")) {
                try {
                    val batch = JSONArray().apply { toCloud.forEach { put(it.toCloudOfflineJson(session)) } }
                    val response = authenticatedCloud(session, "guard_sync_offline") { token ->
                        JSONObject().put("p_token", token).put("p_scans", batch)
                    }
                    GuardCircuitBreaker.succeeded(this, "cloud")
                    val rejected = response.optJSONArray("rejected") ?: JSONArray()
                    val rejectedIds = (0 until rejected.length()).map { rejected.optString(it) }.toSet()
                    withContext(Dispatchers.IO) {
                        toCloud.forEach { scan ->
                            if (scan.scanId !in rejectedIds) dao.saveScan(scan.copy(cloudSynced = true))
                        }
                    }
                    if (rejectedIds.isNotEmpty()) {
                        statusUpdate("Pending scans rejected by cloud: ${rejectedIds.size}")
                    } else if (toHost.isEmpty() || hostFailed || hostRejected) {
                        statusUpdate("CLOUD")
                    }
                    if (rejectedIds.isNotEmpty() || toHost.isEmpty() || hostFailed || hostRejected) return
                } catch (error: Exception) {
                    GuardCircuitBreaker.failed(this, "cloud")
                    statusUpdate(if (hostFailed) "OFFLINE" else "CLOUD_UNREACHABLE")
                    throw IllegalStateException("Cloud could not recover pending scans: ${error.message}", error)
                }
            } else if (toCloud.isNotEmpty()) {
                statusUpdate(if (hostFailed) "OFFLINE" else "CLOUD_UNREACHABLE")
                return
            }
            if (hostFailed || hostRejected || toHost.isEmpty()) return
        }
    }

    private fun GuardScanEntity.toHostOfflineJson(deviceId: String) = JSONObject()
        .put("scan_id", scanId)
        .put("ticket_ref", ticketId)
        .put("code_version", codeVersion)
        .put("qr", qr)
        .put("direction", direction)
        .put("accepted", accepted)
        .put("reason", reason)
        .put("device_id", deviceId)
        .put("scanned_at", scannedAt)
        .put("voided", false)

    private fun GuardScanEntity.toCloudOfflineJson(session: GuardSession) = JSONObject()
        .put("scan_id", scanId)
        .put("ticket_ref", ticketId)
        .put("code_version", codeVersion)
        .put("direction", direction)
        .put("accepted", accepted)
        .put("reason", reason)
        .put("source", "GUARD_OFFLINE")
        .put("device_id", session.deviceId)
        .put("scanned_at", scannedAt)
        .put("voided", false)

    private fun JSONObject.toGuardSettings(
        revision: Long,
        hash: String,
        hostId: String?,
        cachedAt: String
    ) = GuardSettingsEntity(
        eventCode = optString("event_code"),
        ticketPublicKey = nullableString("ticket_public_key"),
        maxEntries = optInt("max_entries", 1),
        exitScanning = optBoolean("exit_scanning", false),
        allowOfflineAdmit = optBoolean("allow_offline_admit", false),
        overrideHash = nullableString("override_hash"),
        liveFrom = nullableString("live_from"),
        rosterRevision = revision,
        rosterHash = hash,
        hostId = hostId,
        snapshotId = UUID.randomUUID().toString(),
        cachedAt = cachedAt,
        updatedAt = nullableString("updated_at") ?: cachedAt
    )

    private fun JSONObject.nullableString(name: String): String? =
        opt(name)?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank)

    private fun JSONObject.toGuardTicket() = GuardTicketEntity(
        id = getString("id"),
        ticketNo = getInt("ticket_no"),
        codeVersion = getInt("code_version"),
        status = getString("status"),
        classCode = getString("class_code"),
        className = getString("class_name"),
        rollNo = getString("roll_no"),
        name = getString("name"),
        entryCount = optInt("entry_count", 0),
        inside = optBoolean("is_inside", false),
        firstEntryAt = optString("first_entry_at").takeIf { it.isNotBlank() && it != "null" }
    )

    private fun GuardTicketEntity.toCoreTicket() = Ticket(
        id = id,
        ticketNo = ticketNo,
        codeVersion = codeVersion,
        status = status,
        classCode = classCode,
        className = className,
        rollNo = rollNo,
        name = name,
        entryCount = entryCount,
        inside = inside,
        firstEntryAt = firstEntryAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
    )

    private fun getOrCreateDeviceId(): String {
        val preferences = getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE)
        return preferences.getString(DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(DEVICE_ID, it).apply()
        }
    }

    private fun unsavedFailureScan(qr: String, direction: String) = GuardScanEntity(
        scanId = UUID.randomUUID().toString(),
        qr = qr,
        ticketId = null,
        codeVersion = null,
        ticketNo = null,
        classCode = null,
        className = null,
        rollNo = null,
        name = null,
        direction = direction,
        accepted = false,
        reason = "DISK_WRITE_FAILED",
        source = "LOCAL",
        snapshotId = "none",
        scannedAt = Instant.now().toString(),
        hostSynced = true,
        cloudSynced = true,
        acknowledged = false
    )

    private fun readBatteryPercent(): Int {
        val battery = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else 100
    }

    private fun notifyScanResult(accepted: Boolean) {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
        tone.startTone(if (accepted) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 180)
        @Suppress("DEPRECATION")
        val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            vibrator.vibrate(120)
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 30_000L
        const val CIRCUIT_PROBE_MS = 5_000L
        const val CLOUD_PROBE_INTERVAL_MS = 30_000L
        const val HOST_REDISCOVERY_INTERVAL_MS = 30_000L
        const val RESCAN_COOLDOWN_MS = 5_000L
        const val DEVICE_PREFS = "guard_device"
        const val DEVICE_ID = "device_id"
        const val OVERRIDE_PREFS = "guard_override"
        const val OVERRIDE_UNTIL = "override_until"
    }
}

private data class GuardLoginResult(
    val session: GuardSession,
    val hostReachable: Boolean,
    val cloudReachable: Boolean,
    val warning: String?
)

@Composable
private fun GuardStatusPill(status: String) {
    val label = when (status) {
        "HOST", "CLOUD", "OFFLINE" -> status
        else -> "CONNECTING"
    }
    val tint = when (label) {
        "HOST" -> Color(0xFFD8F2E8)
        "CLOUD" -> Color(0xFFDCEBFA)
        "OFFLINE" -> Color(0xFFF9DEDC)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val ink = when (label) {
        "HOST" -> Color(0xFF07533F)
        "CLOUD" -> Color(0xFF174E7A)
        "OFFLINE" -> Color(0xFF8C2520)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(50), color = tint) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            color = ink,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun GuardSyncDropdown(
    pendingCount: Int,
    recentScans: List<GuardScanEntity>,
    syncing: Boolean,
    onSync: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Scan sync", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (pendingCount == 0) "All scans sent" else "$pendingCount scan(s) waiting to sync",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Hide details ^" else "Details v")
                }
            }
            if (expanded) {
                Text(
                    "Scans are saved on this phone first and retry automatically while Guard is open.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (recentScans.isNotEmpty()) {
                    LazyColumn(modifier = Modifier.height(72.dp)) {
                        items(recentScans) { scan ->
                            Text(
                                "${scan.reason.replace('_', ' ')} · ${scan.name.orEmpty()} · ${scan.scannedAt}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = pendingCount > 0 && !syncing,
                    onClick = onSync
                ) {
                    Text(if (syncing) "Syncing…" else "Sync now")
                }
            }
        }
    }
}

@Composable
private fun ModePill(isLive: Boolean) {
    val color = if (isLive) Color(0xFFD8F2E8) else MaterialTheme.colorScheme.surfaceVariant
    val ink = if (isLive) Color(0xFF07533F) else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = color
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (isLive) "EVENT LIVE" else "SCANNER READY", style = MaterialTheme.typography.labelLarge, color = ink, fontWeight = FontWeight.Bold)
            Text(
                if (isLive) "Live admission" else "Ready to scan",
                style = MaterialTheme.typography.bodySmall,
                color = ink
            )
        }
    }
}

@Composable
private fun GuardNotice(message: String, isError: Boolean) {
    val background = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant
    val foreground = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = background) {
        Text(
            message,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            color = foreground
        )
    }
}

private data class GuardHostDetection(val address: String?, val message: String)

private fun detectGuardHost(context: Context): GuardHostDetection {
    val candidate = GuardNetwork.discoverHostIp(context) ?: GuardNetwork.gatewayAddress(context)
        ?: return GuardHostDetection(null, "Host not detected. Connect to the event hotspot and retry.")
    return verifyGuardHost(context, candidate)
}

private fun verifyGuardHost(context: Context, address: String): GuardHostDetection =
    if (!address.matches(Regex("""(?:\d{1,3}\.){3}\d{1,3}""")) ||
        address.split('.').any { it.toIntOrNull()?.let { value -> value in 0..255 } != true }
    ) {
        GuardHostDetection(null, "Enter a valid host IPv4 address.")
    } else try {
        val health = GuardNetwork.host(context, address, "/health")
        if (health.optBoolean("ok")) {
            GuardHostDetection(address, "Host detected · $address")
        } else {
            GuardHostDetection(null, "No Tickin host responded at $address. Check that the host app is running.")
        }
    } catch (error: GuardHttpException) {
        GuardHostDetection(null, "No Tickin host responded at $address (${error.code}).")
    } catch (error: IOException) {
        GuardHostDetection(null, "Could not reach the host at $address. Check the hotspot and host app.")
    }

@Composable
private fun LoginScreen(
    banner: String?,
    isLoading: Boolean,
    onLogin: (String, String, String) -> Unit
) {
    var hostIp by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pairingJson by remember { mutableStateOf("") }
    var hostMessage by remember { mutableStateOf("Searching for the host on the event hotspot…") }
    var isDetectingHost by remember { mutableStateOf(true) }
    var showConnectionOptions by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    suspend fun findHost() {
        isDetectingHost = true
        hostMessage = "Searching for the host on the event hotspot…"
        val result = withContext(Dispatchers.IO) { detectGuardHost(context) }
        hostIp = result.address.orEmpty()
        hostMessage = result.message
        isDetectingHost = false
        if (result.address == null) showConnectionOptions = true
    }

    LaunchedEffect(context) {
        findHost()
    }

    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Guard sign-in", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Sign in with the guard account created by the event admin. Connect to the event hotspot; " +
                        "we’ll find the host automatically.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    hostMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (hostIp.isBlank() && !isDetectingHost) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username") },
                    singleLine = true
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                )
                banner?.let { GuardNotice(it, isError = true) }

                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDetectingHost,
                    onClick = { showConnectionOptions = !showConnectionOptions }
                ) {
                    Text(if (showConnectionOptions) "Hide connection options" else "Connection options")
                }

                if (showConnectionOptions) {
                    Text(
                        "Automatic detection uses the event hotspot. If it fails, retry or enter the host IPv4 address shown in the host app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = hostIp,
                        onValueChange = {
                            hostIp = it.trim()
                            hostMessage = if (hostIp.isBlank()) {
                                "Enter the host address or retry detection."
                            } else {
                                "Manual host address entered · not checked"
                            }
                        },
                        label = { Text("Host IPv4 address") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = pairingJson,
                        onValueChange = { pairingJson = it },
                        label = { Text("Pairing data (paste from host)") },
                        minLines = 2,
                        maxLines = 4
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !isDetectingHost,
                            onClick = { coroutineScope.launch { findHost() } }
                        ) { Text("Retry detection") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !isDetectingHost,
                            onClick = {
                                val pair = try {
                                    JSONObject(pairingJson.trim())
                                } catch (_: org.json.JSONException) {
                                    null
                                }
                                if (pair?.optString("type") == "pair") {
                                    coroutineScope.launch { findHost() }
                                } else {
                                    hostMessage = "Pairing data is invalid. Paste the data shown by the host app."
                                    showConnectionOptions = true
                                }
                            }
                        ) { Text("Use pairing data") }
                    }
                    if (hostIp.isNotBlank()) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !isDetectingHost,
                            onClick = {
                                coroutineScope.launch {
                                    isDetectingHost = true
                                    hostMessage = "Checking host at $hostIp…"
                                    val result = withContext(Dispatchers.IO) {
                                        verifyGuardHost(context, hostIp)
                                    }
                                    hostIp = result.address.orEmpty()
                                    hostMessage = result.message
                                    isDetectingHost = false
                                }
                            }
                        ) { Text("Check entered address") }
                    }
                }

                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isLoading && !isDetectingHost &&
                        hostIp.isNotBlank() && username.isNotBlank() && password.isNotBlank(),
                    onClick = { onLogin(hostIp, username, password) }
                ) { Text(if (isLoading) "Connecting…" else "Sign in") }
            }
        }
    }
}

@Composable
private fun ResultScreen(
    scan: GuardScanEntity,
    modifier: Modifier = Modifier,
    onOfflineChoice: (Boolean) -> Unit,
    onAcknowledge: () -> Unit
) {
    val offlineChoice = scan.reason == "OFFLINE_CHOICE" && scan.accepted == null
    val accepted = scan.accepted == true
    val color = when {
        offlineChoice -> Color(0xFF936900)
        accepted -> Color(0xFF07533F)
        else -> Color(0xFF8C2520)
    }
    var canAcknowledge by remember(scan.scanId) { mutableStateOf(false) }
    LaunchedEffect(scan.scanId) {
        delay(600)
        canAcknowledge = true
    }
    Column(
        modifier = modifier.background(color, RoundedCornerShape(28.dp)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            when {
                scan.reason == "PENDING" -> "CHECKING"
                offlineChoice -> "CHECK ID"
                accepted -> "ADMIT"
                scan.reason.startsWith("INVALID_") -> "FAKE / INVALID"
                scan.reason == "ALREADY_USED" -> "ALREADY USED"
                else -> scan.reason.replace('_', ' ')
            },
            style = MaterialTheme.typography.displaySmall,
            color = Color.White
        )
        Text(scan.name.orEmpty(), style = MaterialTheme.typography.headlineSmall, color = Color.White, fontWeight = FontWeight.SemiBold)
        Text(scan.className ?: scan.classCode.orEmpty(), color = Color.White.copy(alpha = 0.9f))
        Text("Roll ${scan.rollNo.orEmpty()}  ·  Ticket ${scan.ticketNo ?: "—"}  ·  ${scan.direction}", color = Color.White)
        if (scan.reason == "ALREADY_USED") {
            Text(
                "First entry: ${scan.firstEntryAt ?: "time unavailable"} · ${scan.firstEntryGate ?: "gate unavailable"}",
                color = Color.White
            )
        }
        if (scan.reason == "NOT_SYNCED") Text("Call the organiser before admitting.", color = Color.White)
        if (offlineChoice) {
            Text("No server connection. Check photo ID before deciding.", color = Color.White)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { onOfflineChoice(true) }) { Text("Let in") }
                OutlinedButton(onClick = { onOfflineChoice(false) }) { Text("Turn away") }
            }
        } else if (scan.reason != "PENDING") {
            Button(enabled = canAcknowledge, onClick = onAcknowledge) { Text("Tap to scan next") }
        }
    }
}

@Composable
private fun OverrideEntry(
    overrideHash: String?,
    onMessage: (String) -> Unit,
    onActivated: () -> Unit
) {
    val context = LocalContext.current
    var code by remember { mutableStateOf("") }
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter(Char::isDigit).take(16) },
        label = { Text("Supervisor override code") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedButton(
        onClick = {
            val preferences = context.getSharedPreferences("guard_override", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val lockUntil = preferences.getLong("locked_until", 0)
            if (lockUntil > now) {
                onMessage("Supervisor override locked for ${((lockUntil - now) / 1000).coerceAtLeast(1)} seconds.")
            } else {
                val valid = overrideHash?.startsWith("\$2a\$") == true &&
                    runCatching { BCrypt.checkpw(code, overrideHash) }.getOrDefault(false)
                if (valid) {
                    preferences.edit().putInt("failed_attempts", 0)
                        .putLong("override_until", now + 30 * 60 * 1000L).apply()
                    code = ""
                    onActivated()
                } else {
                    val failures = preferences.getInt("failed_attempts", 0) + 1
                    preferences.edit().putInt("failed_attempts", if (failures >= 5) 0 else failures)
                        .putLong("locked_until", if (failures >= 5) now + 5 * 60 * 1000L else 0).apply()
                    onMessage("Override code is incorrect.")
                }
            }
        }
    ) { Text("Enable override for 30 minutes") }
}

@Composable
private fun GuardCamera(
    modifier: Modifier = Modifier,
    paused: AtomicBoolean,
    onCameraControl: (CameraControl?) -> Unit,
    onCameraError: (String) -> Unit,
    onQr: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).also { it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    var retryKey by remember { mutableStateOf(0) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val currentOnQr by rememberUpdatedState(onQr)
    val executor = remember(retryKey) { Executors.newSingleThreadExecutor() }
    val processing = remember { AtomicBoolean(false) }
    val scanner = remember {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        BarcodeScanning.getClient(options)
    }
    DisposableEffect(executor) {
        onDispose { executor.shutdown() }
    }
    DisposableEffect(scanner) {
        onDispose { scanner.close() }
    }
    DisposableEffect(lifecycleOwner, retryKey) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var analysis: ImageAnalysis? = null
        var disposed = false
        val listener = Runnable {
            if (disposed) return@Runnable
            try {
                provider = providerFuture.get()
                if (disposed) return@Runnable
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val cameraProvider = provider ?: error("Camera provider is unavailable.")
                fun createAnalysis(prefer720p: Boolean): ImageAnalysis {
                    val builder = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    if (prefer720p) {
                        builder.setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        Size(1280, 720),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                    )
                                )
                                .build()
                        )
                    }
                    return builder.build().also { useCase ->
                        useCase.setAnalyzer(executor) { image ->
                            if (paused.get() || !processing.compareAndSet(false, true)) {
                                image.close()
                            } else {
                                processImage(
                                    scanner = scanner,
                                    proxy = image,
                                    onError = { message -> onCameraError(message) },
                                    onQr = { value -> currentOnQr(value) },
                                    onDone = { processing.set(false) }
                                )
                            }
                        }
                        }
                    }
                    val preferredAnalysis = createAnalysis(prefer720p = true)
                    analysis = preferredAnalysis
                    val camera = try {
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            preferredAnalysis
                        )
                    } catch (bindingError: Exception) {
                        if (bindingError !is IllegalArgumentException && bindingError !is IllegalStateException) {
                            throw bindingError
                        }
                        cameraProvider.unbindAll()
                        preferredAnalysis.clearAnalyzer()
                        val fallbackAnalysis = createAnalysis(prefer720p = false)
                        analysis = fallbackAnalysis
                        try {
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                fallbackAnalysis
                            )
                        } catch (fallbackError: Exception) {
                            fallbackError.addSuppressed(bindingError)
                            throw fallbackError
                        }
                    }
                    cameraError = null
                    onCameraControl(camera.cameraControl)
                previewView.setOnTouchListener { view, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                            val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                            val action = FocusMeteringAction.Builder(point)
                                .disableAutoCancel()
                                .build()
                            camera.cameraControl.startFocusAndMetering(action)
                    }
                    view.performClick()
                    true
                }
            } catch (error: Exception) {
                onCameraControl(null)
                    val message = error.message ?: error.javaClass.simpleName
                    cameraError = message
                    onCameraError(message)
            }
        }
        providerFuture.addListener(listener, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            analysis?.clearAnalyzer()
            provider?.unbindAll()
            previewView.setOnTouchListener(null)
            onCameraControl(null)
        }
    }
    Box(modifier = modifier) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Surface(
            modifier = Modifier.align(Alignment.TopCenter).padding(10.dp),
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)
        ) {
            Text(
                "Tap the ticket to focus · move closer until the QR fills the view",
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        cameraError?.let { message ->
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(18.dp),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Camera could not start: $message",
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Button(onClick = {
                        cameraError = null
                        retryKey += 1
                    }) {
                        Text("Retry camera")
                    }
                }
            }
        }
    }
}

@Suppress("UnsafeOptInUsageError")
private fun processImage(
    scanner: BarcodeScanner,
    proxy: ImageProxy,
    onError: (String) -> Unit,
    onQr: (String) -> Unit,
    onDone: () -> Unit
) {
    val mediaImage = proxy.image
    if (mediaImage == null) {
        proxy.close()
        onDone()
        return
    }
    val image = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
    try {
        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue?.let(onQr)
            }
            .addOnFailureListener { error -> onError(error.message ?: error.javaClass.simpleName) }
            .addOnCompleteListener {
                proxy.close()
                onDone()
            }
    } catch (error: Exception) {
        proxy.close()
        onDone()
        onError(error.message ?: error.javaClass.simpleName)
    }
}
