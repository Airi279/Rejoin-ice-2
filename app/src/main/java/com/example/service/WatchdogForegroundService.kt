package com.example.service

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.AppPreferencesRepository
import com.example.data.CheckMethod
import com.example.data.CloneAccount
import com.example.data.CloneRuntimeState
import com.example.data.CloneStatus
import com.example.data.DeviceMode
import com.example.data.KeyRequest
import com.example.data.RemoteCommand
import com.example.data.VaultAccountEntry
import com.example.data.VaultCategory
import com.example.data.WatchdogSettings
import com.example.data.WorkerSlotState
import com.example.data.WorkerStatusSnapshot
import com.example.system.AutoexecInstaller
import com.example.system.CookieValidator
import com.example.system.CookieValidity
import com.example.system.DeltaKeyHelper
import com.example.system.FirebaseVaultClient
import com.example.system.RobloxLauncher
import com.example.system.RootHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class WatchdogForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "ice_cream_watchdog_channel"
        const val NOTIFICATION_ID = 8081

        const val ACTION_START = "com.example.action.START_WATCHDOG"
        const val ACTION_START_AND_LAUNCH = "com.example.action.START_AND_LAUNCH_ALL"
        const val ACTION_STOP = "com.example.action.STOP_WATCHDOG"
        const val ACTION_LAUNCH_ALL = "com.example.action.LAUNCH_ALL"
        const val ACTION_REJOIN_ONE = "com.example.action.REJOIN_ONE"
        const val ACTION_TILE_WINDOWS = "com.example.action.TILE_WINDOWS"
        const val ACTION_REFRESH_OVERLAY = "com.example.action.REFRESH_OVERLAY"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_SELECTED_PACKAGES = "extra_selected_packages"

        fun startAndLaunchAll(context: Context, selectedPackages: List<String>? = null) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_START_AND_LAUNCH
                if (selectedPackages != null) {
                    putStringArrayListExtra(EXTRA_SELECTED_PACKAGES, ArrayList(selectedPackages))
                }
            })
        }

        fun startWatchdog(context: Context) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_START
            })
        }

        fun stopWatchdog(context: Context) {
            val intent = Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun launchAll(context: Context) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_LAUNCH_ALL
            })
        }

        fun rejoinSingle(context: Context, packageName: String) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_REJOIN_ONE
                putExtra(EXTRA_PACKAGE_NAME, packageName)
            })
        }

        fun tileAllWindows(context: Context) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_TILE_WINDOWS
            })
        }

        fun refreshOverlay(context: Context) {
            dispatch(context, Intent(context, WatchdogForegroundService::class.java).apply {
                action = ACTION_REFRESH_OVERLAY
            })
        }

        private fun dispatch(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repository: AppPreferencesRepository
    private lateinit var httpServer: LocalHeartbeatServer
    private lateinit var overlayWindow: FloatingStatusOverlay

    private var watchdogJob: Job? = null
    private var overlayTickerJob: Job? = null
    private var launchAllJob: Job? = null
    private var workerSyncJob: Job? = null
    private val lastSyncedFarmingIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val lastCookieLogKey = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastCookieCheckMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastCookieCheckResult = java.util.concurrent.ConcurrentHashMap<String, CloneStatus>()
    private val lastInvalidTargetCategory = java.util.concurrent.ConcurrentHashMap<String, VaultCategory>()
    private val processFirstSeenMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val cookieCheckThrottleMs = 60_000L
    private var lastSysStatsSampleMs = 0L
    private var lastCpuTotal = 0L
    private var lastCpuIdle = 0L
    private var cachedCpuPercent: Int? = null
    private var cachedRamPercent: Int? = null
    private var animTweaksApplied = false
    private var displayTweaksApplied = false
    private var refreshRateApplied = false
    private var landscapeLockedByWatchdog = false
    private var appliedDisplayDpi = 400
    private var cacheClearedForOpt = false
    private var activeLaunchPackages: Set<String>? = null
    private val forcedDisconnectPackages: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val activeRejoinPackages: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val lastLaunchAttemptMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val autoRejoinCooldownMs = 8_000L
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepAliveTweaksApplied = false
    private val lastKeyRequestPushMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val keyReplyRetryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val maxKeyReplyWriteRetries = 3
    private val keyRequestThrottleMs = 60_000L
    private var lastStaleCleanupMs = 0L
    private val staleCleanupIntervalMs = 30 * 60_000L
    private var clipboardAppOpAttempted = false
    @Volatile
    private var lastAutoCapturedUrl = ""
    @Volatile
    private var lastListenerPushedUrl = ""
    @Volatile
    private var lastListenerPushedMs = 0L
    private val listenerDedupCooldownMs = 15_000L
    private val lastKeyCloneSyncMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val keyCloneSyncCooldownMs = 2 * 60_000L
    private var lastPushedWorkerSig = ""
    private var lastWorkerPushMs = 0L
    private var workerConfigPulledOnStart = false
    private var awaitingCookieDelivery = false
    private val workerPushMutex = Mutex()
    private val runtimeEventMutex = Mutex()
    private val workerKeepaliveMs = 4 * 60_000L
    private var clipboardManager: ClipboardManager? = null
    private val primaryClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handleClipboardChangedForKeyLink()
    }

    override fun onCreate() {
        super.onCreate()
        repository = AppPreferencesRepository(applicationContext)
        serviceScope.launch {
            runCatching { repository.ensureSecretsEncrypted() }
        }
        createNotificationChannel()
        clipboardManager = runCatching {
            applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        }.getOrNull()
        runCatching { clipboardManager?.addPrimaryClipChangedListener(primaryClipListener) }

        overlayWindow = FloatingStatusOverlay(applicationContext) {
            closeOverlayAndReturnToApp()
        }

        httpServer = LocalHeartbeatServer(
            port = LocalHeartbeatServer.DEFAULT_PORT,
            onHeartbeat = { payload ->
                serviceScope.launch {
                    runtimeEventMutex.withLock {
                        val accounts = repository.accountsFlow.first()
                        val enabled = accounts.filter { it.enabled }
                        val targetPkg = WatchdogRuntimeHub.resolveTargetPackage(payload, enabled)
                        if (targetPkg == null) {
                            WatchdogRuntimeHub.addLog(
                                "HEARTBEAT",
                                "ได้รับสัญญาณจาก ${payload.username.ifBlank { "ไม่ระบุชื่อ" }} แต่จับคู่จอโคลนไม่ได้ (pkg=${payload.packageName.ifBlank { "-" }}, uid=${payload.userId.ifBlank { "-" }}, place=${payload.placeId.ifBlank { "-" }})",
                                isError = true
                            )
                            return@withLock
                        }
                        val prevStatus = WatchdogRuntimeHub.runtimeStates.value[targetPkg]?.status
                        WatchdogRuntimeHub.recordHeartbeat(targetPkg, payload)
                        forcedDisconnectPackages.remove(targetPkg)
                        lastCookieLogKey.remove(targetPkg)
                        if (prevStatus != CloneStatus.IN_GAME) {
                            WatchdogRuntimeHub.addLog(
                                targetPkg,
                                "รับสัญญาณ Heartbeat สำเร็จ (${payload.username.ifBlank { targetPkg }} • เข้าเกมแล้ว)"
                            )
                        }
                        val acc = enabled.firstOrNull { it.packageName == targetPkg }
                        val needSaveIdentity = acc != null && (
                            (payload.username.isNotBlank() && payload.username != acc.robloxUsername) ||
                                (payload.userId.isNotBlank() && payload.userId != acc.robloxUserId)
                            )
                        if (needSaveIdentity) {
                            repository.updateKnownUsername(targetPkg, payload.username, payload.userId)
                        }
                        val settings = repository.settingsFlow.first()
                        if (prevStatus != CloneStatus.IN_GAME) {
                            clearPendingKeyRequestIfNeeded(targetPkg, settings)
                            pushWorkerSnapshotIfNeeded(settings)
                        }
                        if (acc != null && acc.activeVaultEntryId.isNotBlank()) {
                            syncVaultEntryCategory(
                                entryId = acc.activeVaultEntryId,
                                newCategory = VaultCategory.FARMING,
                                settings = settings,
                                assignedPackage = targetPkg,
                                placeId = payload.placeId.ifBlank { acc.placeId }
                            )
                        }
                        pushOverlayRowsSnapshot()
                    }
                }
            },
            onDisconnect = { payload ->
                serviceScope.launch {
                    runtimeEventMutex.withLock {
                        val enabled = repository.accountsFlow.first().filter { it.enabled }
                        val targetPkg = WatchdogRuntimeHub.resolveTargetPackage(payload, enabled) ?: return@withLock
                        forcedDisconnectPackages.add(targetPkg)
                        processFirstSeenMs.remove(targetPkg)
                        WatchdogRuntimeHub.recordDisconnect(targetPkg)
                        WatchdogRuntimeHub.addLog(
                            targetPkg,
                            "ตรวจพบหน้าจอหลุดจากเกม (Disconnect) -> เตรียม Rejoin ทันที",
                            isError = true
                        )
                        pushOverlayRowsSnapshot()
                        pushWorkerSnapshotIfNeeded(repository.settingsFlow.first())
                    }
                }
            },
            onLog = { message, isError ->
                WatchdogRuntimeHub.addLog("SERVER", message, isError)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWatchdogLoop()
                WatchdogRuntimeHub.addLog("SYSTEM", "หยุดระบบเฝ้าดู Ice Cream แล้ว")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_AND_LAUNCH -> {
                val selected = intent.getStringArrayListExtra(EXTRA_SELECTED_PACKAGES)
                activeLaunchPackages = selected?.takeIf { it.isNotEmpty() }?.toSet()
                ensureForegroundAndServer()
                startWatchdogLoop(skipInitialTile = true)
                startOverlayTicker()
                startWorkerSyncLoop()
                triggerLaunchAll(selected)
            }

            ACTION_LAUNCH_ALL -> {
                val selected = intent.getStringArrayListExtra(EXTRA_SELECTED_PACKAGES)
                if (!selected.isNullOrEmpty()) {
                    activeLaunchPackages = selected.toSet()
                }
                ensureForegroundAndServer()
                startOverlayTicker()
                triggerLaunchAll(selected)
            }

            ACTION_REJOIN_ONE -> {
                ensureForegroundAndServer()
                val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
                if (pkg.isNotEmpty()) {
                    triggerRejoinOne(pkg, isAutoRejoin = false)
                }
            }

            ACTION_TILE_WINDOWS -> {
                ensureForegroundAndServer()
                serviceScope.launch { performTileWindows() }
            }

            ACTION_REFRESH_OVERLAY -> {
                ensureForegroundAndServer()
                serviceScope.launch { syncOverlayVisibility() }
            }

            else -> {
                ensureForegroundAndServer()
                startWatchdogLoop()
                startOverlayTicker()
                startWorkerSyncLoop()
            }
        }
        return START_STICKY
    }

    private fun closeOverlayAndReturnToApp() {
        stopWatchdogLoop()
        WatchdogRuntimeHub.addLog("SYSTEM", "ปิดหน้าต่างสถานะและกลับเข้าหน้าหลัก Ice Cream")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()

        val returnIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        runCatching { startActivity(returnIntent) }
    }

    private fun ensureForegroundAndServer() {
        val notification = buildNotification(
            contentText = "กำลังทำงานเบื้องหลัง • HTTP :8080"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val started = httpServer.start()
        WatchdogRuntimeHub.setServerRunning(started)

        serviceScope.launch {
            val rooted = RootHelper.isRooted()
            WatchdogRuntimeHub.setRooted(rooted)
            syncOverlayVisibility()
        }
    }

    private suspend fun syncOverlayVisibility() {
        val settings = repository.settingsFlow.first()
        if (settings.enableOverlay && overlayWindow.canShow()) {
            overlayWindow.show()
            WatchdogRuntimeHub.setOverlayShowing(true)
            pushOverlayRowsSnapshot()
        } else {
            overlayWindow.hide()
            WatchdogRuntimeHub.setOverlayShowing(false)
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "icecream:watchdog")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            if (wl != null && !wl.isHeld) {
                wl.acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun startOverlayTicker() {
        if (overlayTickerJob?.isActive == true) return
        overlayTickerJob = serviceScope.launch {
            while (isActive) {
                try {
                    val slowStats = runCatching { repository.settingsFlow.first().optSlowOverlayStats }.getOrDefault(true)
                    if (WatchdogRuntimeHub.isOverlayShowing.value) {
                        pushOverlayRowsSnapshot()
                    }
                    delay(if (slowStats) 3_000L else 1_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    delay(3_000L)
                }
            }
        }
    }

    private suspend fun pushOverlayRowsSnapshot() {
        val now = System.currentTimeMillis()
        val accounts = repository.accountsFlow.first().filter { it.enabled }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value

        val rows = accounts.map { acc ->
            val rt = runtimeMap[acc.packageName]
            val name = rt?.onlineUsername?.ifBlank { null }
                ?: acc.robloxUsername.ifBlank { acc.packageName.substringAfterLast('.') }
            val status = rt?.status ?: CloneStatus.DISCONNECTED

            val elapsedSec = when (status) {
                CloneStatus.IN_GAME -> {
                    val ref = rt?.lastHeartbeatMs ?: 0L
                    if (ref > 0L) ((now - ref) / 1000L).coerceAtLeast(0L) else 0L
                }
                CloneStatus.WAITING -> {
                    val ref = rt?.lastLaunchMs ?: 0L
                    if (ref > 0L) ((now - ref) / 1000L).coerceAtLeast(0L) else 0L
                }
                CloneStatus.KEY_REQUIRED -> {
                    val ref = maxOf(rt?.lastLaunchMs ?: 0L, rt?.lastHeartbeatMs ?: 0L)
                    if (ref > 0L) ((now - ref) / 1000L).coerceAtLeast(0L) else 0L
                }
                CloneStatus.NEED_VERIFY -> {
                    val ref = maxOf(rt?.lastLaunchMs ?: 0L, rt?.lastHeartbeatMs ?: 0L)
                    if (ref > 0L) ((now - ref) / 1000L).coerceAtLeast(0L) else 0L
                }
                CloneStatus.DISCONNECTED -> {
                    val lastSeen = maxOf(rt?.lastHeartbeatMs ?: 0L, rt?.lastLaunchMs ?: 0L)
                    if (lastSeen > 0L) ((now - lastSeen) / 1000L).coerceAtLeast(0L) else 0L
                }
            }

            OverlayAccountRow(
                packageName = acc.packageName,
                displayName = name,
                status = status,
                elapsedSec = elapsedSec
            )
        }

        val settings = repository.settingsFlow.first()
        val sysStatsIntervalMs = if (settings.optSlowOverlayStats) 10_000L else 3_000L
        if ((now - lastSysStatsSampleMs) >= sysStatsIntervalMs) {
            lastSysStatsSampleMs = now
            val rooted = WatchdogRuntimeHub.isRooted.value == true
            sampleSystemStats(rooted)
        }
        overlayWindow.setDisablePulse(settings.optDisableOverlayPulse)
        overlayWindow.updateSystemStats(cachedCpuPercent, cachedRamPercent)
        overlayWindow.updateRows(rows)
    }

    private suspend fun sampleSystemStats(rooted: Boolean) {
        // RAM usage via ActivityManager (instant, no Root required)
        runCatching {
            val am = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            if (memInfo.totalMem > 0L) {
                val used = (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L)
                cachedRamPercent = ((used * 100L) / memInfo.totalMem).toInt().coerceIn(0, 100)
            }
        }

        // CPU usage via /proc/stat delta (direct read first, Root fallback if SELinux blocks)
        val firstSample = readProcStatTotals(rooted)
        if (firstSample != null) {
            val (total, idle) = firstSample
            if (lastCpuTotal > 0L && total > lastCpuTotal) {
                val deltaTotal = total - lastCpuTotal
                val deltaIdle = (idle - lastCpuIdle).coerceAtLeast(0L)
                cachedCpuPercent = (((deltaTotal - deltaIdle) * 100L) / deltaTotal).toInt().coerceIn(0, 100)
                lastCpuTotal = total
                lastCpuIdle = idle
            } else {
                // First sample: wait briefly and read again so CPU% appears immediately
                lastCpuTotal = total
                lastCpuIdle = idle
                delay(250L)
                val secondSample = readProcStatTotals(rooted)
                if (secondSample != null && secondSample.first > total) {
                    val deltaTotal = secondSample.first - total
                    val deltaIdle = (secondSample.second - idle).coerceAtLeast(0L)
                    cachedCpuPercent = (((deltaTotal - deltaIdle) * 100L) / deltaTotal).toInt().coerceIn(0, 100)
                    lastCpuTotal = secondSample.first
                    lastCpuIdle = secondSample.second
                }
            }
            return
        }

        // Fallback for tablets where SELinux hides /proc/stat: read loadavg or top via Root
        val loadLine = runCatching {
            File("/proc/loadavg").bufferedReader().use { it.readLine() }
        }.getOrNull()
            ?: if (rooted) {
                val res = RootHelper.runSuCommand("cat /proc/loadavg", timeoutSec = 2L)
                if (res.exitCode == 0) res.output.lineSequence().firstOrNull() else null
            } else {
                null
            }
        val load1m = loadLine?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toDoubleOrNull()
        if (load1m != null) {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            cachedCpuPercent = ((load1m / cores) * 100.0).toInt().coerceIn(0, 100)
        }
    }

    private suspend fun readProcStatTotals(rooted: Boolean): Pair<Long, Long>? {
        val statLine = runCatching {
            File("/proc/stat").bufferedReader().use { it.readLine() }
        }.getOrNull()?.takeIf { it.startsWith("cpu ") }
            ?: if (rooted) {
                val res = RootHelper.runSuCommand("head -n 1 /proc/stat", timeoutSec = 2L)
                if (res.exitCode == 0) res.output.lineSequence().firstOrNull()?.takeIf { it.startsWith("cpu ") } else null
            } else {
                null
            }
        if (statLine == null) return null
        val parts = statLine.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (parts.size < 4) return null
        val idle = parts[3] + (parts.getOrNull(4) ?: 0L)
        val total = parts.sum()
        return total to idle
    }

    private fun startWatchdogLoop(skipInitialTile: Boolean = false) {
        if (watchdogJob?.isActive == true) return
        acquireWakeLock()
        WatchdogRuntimeHub.setWatchdogRunning(true)
        WatchdogRuntimeHub.addLog("WATCHDOG", "เริ่มเฝ้าดูตัวโคลนอัตโนมัติ")

        watchdogJob = serviceScope.launch {
            // Prepare permissions and tile already-open clones automatically on Start
            try {
                val initialSettings = repository.settingsFlow.first()
                val initialRooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                    WatchdogRuntimeHub.setRooted(it)
                }
                if (initialRooted && !keepAliveTweaksApplied) {
                    keepAliveTweaksApplied = true
                    val myPkg = applicationContext.packageName
                    val myPid = android.os.Process.myPid()
                    RootHelper.runSuCommand(
                        "dumpsys deviceidle whitelist +$myPkg 2>/dev/null || true; echo -500 > /proc/$myPid/oom_score_adj 2>/dev/null || true",
                        timeoutSec = 5L
                    )
                }
                if (initialRooted && !clipboardAppOpAttempted) {
                    clipboardAppOpAttempted = true
                    DeltaKeyHelper.grantBackgroundClipboardPermission(applicationContext.packageName)
                }
                if (initialRooted && !landscapeLockedByWatchdog) {
                    if (RootHelper.lockLandscapeOnce()) {
                        landscapeLockedByWatchdog = true
                        WatchdogRuntimeHub.addLog("OPT", "ล็อกหน้าจอแนวนอนค้างไว้แล้ว (จะคืนค่าเมื่อกดหยุด)")
                    }
                }
                if (!skipInitialTile && initialRooted && initialSettings.autoTileWindows && !WatchdogRuntimeHub.isLaunchingAll.value) {
                    val enabledPkgs = repository.accountsFlow.first().filter { it.enabled }.map { it.packageName }
                    RootHelper.disableFreeformWindowSupport()
                    RootHelper.clearStuckFreeformTasks(enabledPkgs)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                WatchdogRuntimeHub.addLog("WATCHDOG", "เตรียมระบบเริ่มต้นขัดข้อง (จะทำงานต่อ): ${e.message}", isError = true)
            }

            while (isActive) {
                try {
                acquireWakeLock()
                if (!httpServer.isRunning.value) {
                    val restarted = httpServer.start()
                    WatchdogRuntimeHub.setServerRunning(restarted)
                    if (restarted) {
                        WatchdogRuntimeHub.addLog("SERVER", "รีสตาร์ท Local HTTP Server :8080 อัตโนมัติแล้ว")
                    }
                }
                val settings = repository.settingsFlow.first()
                syncOverlayVisibility()
                val allEnabled = repository.accountsFlow.first().filter { it.enabled }
                val allowedSet = activeLaunchPackages
                val accounts = if (allowedSet != null) {
                    allEnabled.filter { allowedSet.contains(it.packageName) }
                } else {
                    allEnabled
                }
                val rooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                    WatchdogRuntimeHub.setRooted(it)
                }

                if (rooted && settings.optClearCache && !cacheClearedForOpt) {
                    val cleared = RootHelper.clearCloneCaches(accounts.map { it.packageName })
                    cacheClearedForOpt = true
                    WatchdogRuntimeHub.addLog("OPT", "ล้างแคชชั่วคราว/log/http ตัวโคลนแล้ว ($cleared จอ)")
                } else if (!settings.optClearCache) {
                    cacheClearedForOpt = false
                }

                val nowMs = System.currentTimeMillis()
                if (rooted && settings.optDisableAnimations && !animTweaksApplied) {
                    RootHelper.applySystemTweaks(disableAnimations = true, scaleDisplay = false)
                    animTweaksApplied = true
                    WatchdogRuntimeHub.addLog("OPT", "ปิดอนิเมชันระบบ Android แล้ว")
                } else if (rooted && !settings.optDisableAnimations && animTweaksApplied) {
                    RootHelper.restoreAnimations()
                    animTweaksApplied = false
                    WatchdogRuntimeHub.addLog("OPT", "คืนค่าอนิเมชันระบบ Android เดิมแล้ว")
                }

                if (rooted && settings.optScaleDisplay && (!displayTweaksApplied || appliedDisplayDpi != settings.optDisplayDpi)) {
                    val dpi = settings.optDisplayDpi.coerceIn(240, 1000)
                    RootHelper.applySystemTweaks(disableAnimations = false, scaleDisplay = true, displayDpi = dpi)
                    displayTweaksApplied = true
                    appliedDisplayDpi = dpi
                    WatchdogRuntimeHub.addLog("OPT", "ปรับ DPI หน้าจอเป็น $dpi แล้ว")
                } else if (rooted && !settings.optScaleDisplay && displayTweaksApplied) {
                    RootHelper.restoreDisplaySize()
                    displayTweaksApplied = false
                    appliedDisplayDpi = 400
                    WatchdogRuntimeHub.addLog("OPT", "คืนค่า DPI หน้าจอเดิมแล้ว")
                }

                if (rooted && settings.optLockRefreshRate && !refreshRateApplied) {
                    RootHelper.applyRefreshRate60()
                    refreshRateApplied = true
                    WatchdogRuntimeHub.addLog("OPT", "ล็อก Refresh Rate หน้าจอเหลือ 60Hz แล้ว")
                } else if (rooted && !settings.optLockRefreshRate && refreshRateApplied) {
                    RootHelper.restoreRefreshRate()
                    refreshRateApplied = false
                    WatchdogRuntimeHub.addLog("OPT", "คืนค่า Refresh Rate หน้าจอเดิมแล้ว")
                }

                // Always reserve landscape grid slots for ALL enabled clones
                val gridBounds = if (settings.autoTileWindows) {
                    RootHelper.computeGridBounds(
                        applicationContext,
                        accounts.size,
                        forceLandscape = true
                    )
                } else {
                    emptyList()
                }

                val runningSnapshot = if (rooted && settings.checkMethod != CheckMethod.HEARTBEAT) {
                    RootHelper.getRunningPackages(accounts.map { it.packageName })
                } else {
                    null
                }

                val keyRequiredPkgs = mutableSetOf<String>()
                var onlineCount = 0
                var keyCount = 0
                var initialStatePopulated = false
                accounts.forEachIndexed { idx, account ->
                    try {
                        val prevStatus = WatchdogRuntimeHub.runtimeStates.value[account.packageName]?.status
                        val status = evaluateAccountStatus(account, settings, rooted, runningSnapshot)
                        if (prevStatus == null) {
                            initialStatePopulated = true
                        }
                        when (status) {
                            CloneStatus.IN_GAME -> onlineCount++
                            CloneStatus.KEY_REQUIRED -> {
                                keyCount++
                                keyRequiredPkgs.add(account.packageName)
                            }
                            CloneStatus.NEED_VERIFY -> {
                                if (WatchdogRuntimeHub.isWatchdogRunning.value && !WatchdogRuntimeHub.isLaunchingAll.value) {
                                    handleNeedVerifyAndSwap(
                                        account = account,
                                        settings = settings,
                                        freeformBounds = gridBounds.getOrNull(idx),
                                        rooted = rooted
                                    )
                                }
                            }
                            CloneStatus.DISCONNECTED -> {
                                if (WatchdogRuntimeHub.isWatchdogRunning.value &&
                                    (account.placeId.isNotBlank() || account.vipLink.isNotBlank()) &&
                                    !WatchdogRuntimeHub.isLaunchingAll.value
                                ) {
                                    val nowMs = System.currentTimeMillis()
                                    val lastAttempt = lastLaunchAttemptMs[account.packageName] ?: 0L
                                    if (!activeRejoinPackages.contains(account.packageName) &&
                                        nowMs - lastAttempt >= autoRejoinCooldownMs
                                    ) {
                                        val reason = when {
                                            forcedDisconnectPackages.contains(account.packageName) -> "ได้รับสัญญาณ /disconnect"
                                            runningSnapshot?.contains(account.packageName) == false -> "ไม่พบโปรเซส"
                                            else -> "ไม่มี Heartbeat เกิน ${settings.disconnectTimeoutSec} วิ"
                                        }
                                        WatchdogRuntimeHub.addLog(
                                            account.packageName,
                                            "หลุดจากเกม ($reason) -> กำลัง Rejoin จอที่ ${idx + 1}/${accounts.size}"
                                        )
                                        val launched = launchCloneSafe(
                                            account = account,
                                            isAutoRejoin = true,
                                            settings = settings,
                                            freeformBounds = gridBounds.getOrNull(idx),
                                            rooted = rooted
                                        )
                                        if (launched) {
                                            delay(settings.launchDelaySec * 1000L)
                                        }
                                    }
                                }
                            }
                            CloneStatus.WAITING -> Unit
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        WatchdogRuntimeHub.addLog(
                            account.packageName,
                            "ตรวจจอนี้ขัดข้องชั่วคราว (ข้ามไปจอถัดไป): ${e.message}",
                            isError = true
                        )
                    }
                }

                val nowLoopMs = System.currentTimeMillis()
                val runtimeNow = WatchdogRuntimeHub.runtimeStates.value
                val inGamePkgs = accounts.filter {
                    runtimeNow[it.packageName]?.status == CloneStatus.IN_GAME
                }.map { it.packageName }
                val stalledWaitingPkgs = accounts.filter { acc ->
                    val rt = runtimeNow[acc.packageName]
                    rt?.status == CloneStatus.WAITING &&
                        rt.processRunning &&
                        rt.lastLaunchMs > 0L &&
                        nowLoopMs - rt.lastLaunchMs >= 25_000L
                }.map { it.packageName }.toSet()

                if (rooted && inGamePkgs.isNotEmpty() && (keyRequiredPkgs.isNotEmpty() || stalledWaitingPkgs.isNotEmpty())) {
                    syncKeyFromHealthyClone(
                        allEnabled = accounts,
                        inGamePkgs = inGamePkgs,
                        targetPkgs = keyRequiredPkgs + stalledWaitingPkgs
                    )
                }

                if (rooted && keyRequiredPkgs.isNotEmpty()) {
                    if (settings.isSyncConfigured) {
                        maybePushSharedKeyRequest(accounts, keyRequiredPkgs, settings)
                    } else {
                        val missingLink = keyRequiredPkgs.any { WatchdogRuntimeHub.getSentKeyLink(it).isBlank() }
                        if (missingLink) {
                            val autoLink = tryAutoCaptureKeyLink()
                            if (autoLink.isNotBlank() && autoLink != lastAutoCapturedUrl) {
                                lastAutoCapturedUrl = autoLink
                                keyRequiredPkgs.forEach { WatchdogRuntimeHub.recordSentKeyLink(it, autoLink) }
                                WatchdogRuntimeHub.addLog(
                                    "KEY",
                                    "ดักจับลิงก์รับคีย์อัตโนมัติพร้อมคัดลอกแล้ว (ใช้ได้ทั้ง ${keyRequiredPkgs.size} จอ)"
                                )
                            }
                        }
                    }
                }

                if (initialStatePopulated) {
                    pushWorkerSnapshotIfNeeded(settings)
                }

                pushOverlayRowsSnapshot()

                val serverText = if (httpServer.isRunning.value) "HTTP :8080 ON" else "HTTP OFF"
                val rootText = if (rooted) "Root" else "Non-Root"
                updateNotification("$serverText • $rootText • ออนไลน์ $onlineCount/${accounts.size} จอ")

                val effectiveIntervalSec = if (settings.optLightWatchdog) {
                    settings.checkIntervalSec.coerceAtLeast(15)
                } else {
                    settings.checkIntervalSec
                }
                delay(effectiveIntervalSec * 1000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    WatchdogRuntimeHub.addLog(
                        "WATCHDOG",
                        "ลูป Watchdog พบข้อผิดพลาดชั่วคราว (จะลองใหม่ใน 5 วิ): ${e.message}",
                        isError = true
                    )
                    delay(5_000L)
                }
            }
        }
    }

    private fun stopWatchdogLoop() {
        WatchdogRuntimeHub.setWatchdogRunning(false)
        val needRestoreDisplay = displayTweaksApplied
        val needRestoreAnim = animTweaksApplied
        val needRestoreRefresh = refreshRateApplied
        val needRestoreRotation = landscapeLockedByWatchdog
        displayTweaksApplied = false
        animTweaksApplied = false
        refreshRateApplied = false
        landscapeLockedByWatchdog = false
        cacheClearedForOpt = false
        forcedDisconnectPackages.clear()
        activeRejoinPackages.clear()
        keyReplyRetryCounts.clear()
        lastKeyCloneSyncMs.clear()
        lastLaunchAttemptMs.clear()
        lastSyncedFarmingIds.clear()
        lastListenerPushedUrl = ""
        lastListenerPushedMs = 0L
        lastAutoCapturedUrl = ""
        activeLaunchPackages = null
        if (needRestoreDisplay || needRestoreAnim || needRestoreRefresh || needRestoreRotation) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    if (needRestoreDisplay) RootHelper.restoreDisplaySize()
                    if (needRestoreAnim) RootHelper.restoreAnimations()
                    if (needRestoreRefresh) RootHelper.restoreRefreshRate()
                    if (needRestoreRotation) RootHelper.restoreRotation()
                }
            }
        }
        watchdogJob?.cancel()
        watchdogJob = null
        overlayTickerJob?.cancel()
        overlayTickerJob = null
        launchAllJob?.cancel()
        launchAllJob = null
        workerSyncJob?.cancel()
        workerSyncJob = null
        keepAliveTweaksApplied = false
        WatchdogRuntimeHub.setLaunchingAll(false)
        overlayWindow.hide()
        WatchdogRuntimeHub.setOverlayShowing(false)
        httpServer.stop()
        WatchdogRuntimeHub.setServerRunning(false)
        releaseWakeLock()
    }

    private suspend fun evaluateAccountStatus(
        account: CloneAccount,
        settings: WatchdogSettings,
        rooted: Boolean,
        runningPackages: Set<String>? = null
    ): CloneStatus {
        val now = System.currentTimeMillis()
        val timeoutMs = settings.disconnectTimeoutSec * 1000L
        val runtime = WatchdogRuntimeHub.runtimeStates.value[account.packageName]
        val lastHeartbeat = runtime?.lastHeartbeatMs ?: 0L
        val lastLaunch = runtime?.lastLaunchMs ?: 0L

        val hbFresh = lastHeartbeat > 0L && (now - lastHeartbeat) <= timeoutMs
        val recentlyLaunched = lastLaunch > 0L && (now - lastLaunch) <= timeoutMs

        val procRunning = when (settings.checkMethod) {
            CheckMethod.HEARTBEAT -> hbFresh
            CheckMethod.PROCESS -> if (rooted) {
                runningPackages?.contains(account.packageName) ?: RootHelper.isProcessRunning(account.packageName)
            } else false
            CheckMethod.HYBRID -> if (rooted) {
                runningPackages?.contains(account.packageName) ?: RootHelper.isProcessRunning(account.packageName)
            } else hbFresh
        }

        val launchedPastTimeout = lastLaunch > 0L && (now - lastLaunch) > timeoutMs
        val pkg = account.packageName

        if (procRunning) {
            processFirstSeenMs.getOrPut(pkg) { now }
        } else {
            processFirstSeenMs.remove(pkg)
            lastCookieCheckMs.remove(pkg)
            lastCookieCheckResult.remove(pkg)
            lastInvalidTargetCategory.remove(pkg)
        }
        if (hbFresh) {
            lastCookieCheckMs.remove(pkg)
            lastCookieCheckResult.remove(pkg)
            lastInvalidTargetCategory.remove(pkg)
        }

        val firstSeenMs = processFirstSeenMs[pkg] ?: now
        val inGracePeriod = recentlyLaunched ||
            (procRunning && lastLaunch == 0L && (now - firstSeenMs) <= timeoutMs)
        val hasCapturedKeyLink = WatchdogRuntimeHub.getSentKeyLink(pkg).isNotBlank()

        val needImmediateMissingCookieCheck =
            !hbFresh && rooted && account.activeVaultEntryId.isBlank()
        val stalledFallback = if (inGracePeriod) CloneStatus.WAITING else CloneStatus.DISCONNECTED
        val isForcedDisconnect = forcedDisconnectPackages.contains(pkg)

        val resolvedStatus = when {
            hbFresh -> CloneStatus.IN_GAME
            isForcedDisconnect -> CloneStatus.DISCONNECTED
            hasCapturedKeyLink && procRunning -> CloneStatus.KEY_REQUIRED
            else -> when (settings.checkMethod) {
                CheckMethod.HEARTBEAT -> when {
                    inGracePeriod && !needImmediateMissingCookieCheck -> CloneStatus.WAITING
                    rooted && RootHelper.isProcessRunning(pkg) ->
                        classifyStalledClone(account, launchedPastTimeout, fallbackWhenHealthy = stalledFallback)
                    inGracePeriod -> CloneStatus.WAITING
                    else -> CloneStatus.DISCONNECTED
                }

                CheckMethod.PROCESS -> when {
                    procRunning -> {
                        if ((launchedPastTimeout || needImmediateMissingCookieCheck) && rooted) {
                            classifyStalledClone(account, launchedPastTimeout = true, fallbackWhenHealthy = CloneStatus.IN_GAME)
                        } else {
                            CloneStatus.IN_GAME
                        }
                    }
                    recentlyLaunched -> CloneStatus.WAITING
                    else -> CloneStatus.DISCONNECTED
                }

                CheckMethod.HYBRID -> when {
                    procRunning && (!inGracePeriod || needImmediateMissingCookieCheck) -> {
                        if (rooted) {
                            classifyStalledClone(account, launchedPastTimeout, fallbackWhenHealthy = stalledFallback)
                        } else {
                            stalledFallback
                        }
                    }
                    procRunning || recentlyLaunched -> CloneStatus.WAITING
                    else -> CloneStatus.DISCONNECTED
                }
            }
        }

        val prevStatus = runtime?.status
        WatchdogRuntimeHub.updateRuntimeState(pkg, resolvedStatus, procRunning)
        if (prevStatus != null && resolvedStatus != prevStatus) {
            pushWorkerSnapshotIfNeeded(settings)
        }
        return resolvedStatus
    }

    /**
     * Distinguishes stalled clones with a healthy cookie from missing, revoked, locked, or
     * challenged cookies (NEED_VERIFY -> swap/re-request).
     * Only marks KEY_REQUIRED when an actual executor key link has been captured for this clone;
     * otherwise keeps the clone in WAITING (or IN_GAME in PROCESS mode) so clones that are still
     * loading or sitting on a Settings/Home screen are never falsely flagged as needing a key.
     */
    private suspend fun classifyStalledClone(
        account: CloneAccount,
        launchedPastTimeout: Boolean,
        fallbackWhenHealthy: CloneStatus
    ): CloneStatus {
        val pkg = account.packageName
        val now = System.currentTimeMillis()

        val existingLink = WatchdogRuntimeHub.getSentKeyLink(pkg)
        val freshAutoLink = if (existingLink.isBlank()) {
            tryAutoCaptureKeyLink().takeIf { it.isNotBlank() && it != lastAutoCapturedUrl }
        } else {
            null
        }
        if (!freshAutoLink.isNullOrBlank()) {
            lastAutoCapturedUrl = freshAutoLink
            WatchdogRuntimeHub.recordSentKeyLink(pkg, freshAutoLink)
        }
        val hasKeyLink = existingLink.isNotBlank() || !freshAutoLink.isNullOrBlank()
        if (hasKeyLink) {
            return CloneStatus.KEY_REQUIRED
        }

        val lastCheck = lastCookieCheckMs[pkg] ?: 0L
        val cachedStatus = lastCookieCheckResult[pkg]
        if (cachedStatus != null && (now - lastCheck) < cookieCheckThrottleMs) {
            return cachedStatus
        }

        val result = CookieValidator.checkPackage(applicationContext, pkg)
        val (status, logMessage, isError) = when {
            result.cookieMissing -> {
                lastInvalidTargetCategory[pkg] = VaultCategory.NEED_VERIFY
                Triple(
                    CloneStatus.NEED_VERIFY,
                    "ไม่พบคุกกี้ .ROBLOSECURITY -> นับเป็นจอว่าง/พร้อมขอคุกกี้ใหม่",
                    true
                )
            }
            result.validity == CookieValidity.INVALID_OR_LOCKED -> {
                val targetCategory = if (result.isPermanentInvalid) {
                    VaultCategory.INVALID
                } else {
                    VaultCategory.NEED_VERIFY
                }
                lastInvalidTargetCategory[pkg] = targetCategory
                val msg = if (targetCategory == VaultCategory.INVALID) {
                    "ตรวจพบแบน/คุกกี้เสีย (${result.reason}) -> ย้ายเข้าช่องไอดีเสีย"
                } else {
                    "ตรวจพบติดยืนยันตัวตน (${result.reason}) -> ย้ายเข้าช่องติดยืนยันตัวตน"
                }
                Triple(CloneStatus.NEED_VERIFY, msg, true)
            }
            result.validity == CookieValidity.VALID -> {
                if (result.username.isNotBlank() || result.userId.isNotBlank()) {
                    repository.updateKnownUsername(pkg, result.username, result.userId)
                }
                Triple(
                    fallbackWhenHealthy,
                    "คุกกี้ยังใช้งานได้ปกติ แต่ยังไม่มี Heartbeat (${result.username.ifBlank { pkg }}) — รอเข้าเกมหรือเช็กหน้าจอ",
                    false
                )
            }
            else -> {
                Triple(
                    fallbackWhenHealthy,
                    result.reason.ifBlank { "ตรวจสอบคุกกี้ไม่สำเร็จชั่วคราว — พักไว้ไม่สลับ" },
                    false
                )
            }
        }

        lastCookieCheckMs[pkg] = now
        lastCookieCheckResult[pkg] = status

        if (logMessage.isNotBlank()) {
            val key = "${status.name}:$logMessage"
            if (lastCookieLogKey[pkg] != key) {
                lastCookieLogKey[pkg] = key
                WatchdogRuntimeHub.addLog(pkg, logMessage, isError = isError)
            }
        }
        return status
    }

    private suspend fun handleNeedVerifyAndSwap(
        account: CloneAccount,
        settings: WatchdogSettings,
        freeformBounds: Rect?,
        rooted: Boolean
    ) {
        if (!rooted) return
        val pkg = account.packageName
        val oldEntryId = account.activeVaultEntryId
        val targetCategory = lastInvalidTargetCategory.remove(pkg) ?: VaultCategory.NEED_VERIFY

        if (oldEntryId.isNotBlank()) {
            lastSyncedFarmingIds.remove(oldEntryId)
            val moveMsg = if (targetCategory == VaultCategory.INVALID) {
                "ตรวจพบแบน/คุกกี้เสีย -> ย้ายเข้าช่องไอดีเสีย"
            } else {
                "ตรวจพบหลุดล็อกอิน/ติดยืนยันตัวตน -> ย้ายเข้าช่องติดยืนยันตัวตน"
            }
            WatchdogRuntimeHub.addLog(pkg, moveMsg, isError = true)
            syncVaultEntryCategory(
                entryId = oldEntryId,
                newCategory = targetCategory,
                settings = settings,
                assignedPackage = "",
                clearAssignedDevice = true
            )
        } else {
            WatchdogRuntimeHub.addLog(pkg, "คุกกี้เสีย/ติดยืนยันตัวตน (ไม่มี Vault ID ผูกอยู่)", isError = true)
        }

        // Pull next unclaimed READY entry (sync from Firebase first when configured)
        val availableEntries = if (settings.isSyncConfigured) {
            FirebaseVaultClient.fetchAllAccounts(settings.firebaseDbUrl, settings.syncPasscode)
                .getOrNull()
                ?.also {
                    repository.replaceVaultEntries(it)
                    WatchdogRuntimeHub.setVaultEntries(it)
                }
                ?: repository.vaultEntriesFlow.first()
        } else {
            repository.vaultEntriesFlow.first()
        }

        val myDeviceName = settings.deviceName.ifBlank { "Cloud-01" }
        val nextReady = availableEntries.firstOrNull {
            it.category == VaultCategory.READY && it.assignedDevice.isBlank()
        } ?: availableEntries.firstOrNull { it.category == VaultCategory.READY }
        if (nextReady == null) {
            repository.updateActiveVaultBinding(pkg, "", "")
            WatchdogRuntimeHub.addLog(pkg, "ไม่มีคุกกี้ในช่องพร้อมใช้งานสำหรับสลับอัตโนมัติ", isError = true)
            return
        }

        // Best-effort claim-and-verify across multiple workers before injecting
        if (settings.isSyncConfigured) {
            val claimEntry = nextReady.copy(
                category = VaultCategory.FARMING,
                assignedDevice = myDeviceName,
                assignedPackage = pkg,
                placeId = account.placeId.ifBlank { nextReady.placeId },
                updatedAtMs = System.currentTimeMillis()
            )
            FirebaseVaultClient.upsertAccount(settings.firebaseDbUrl, settings.syncPasscode, claimEntry)
            delay(250L)
            val recheck = FirebaseVaultClient.fetchAllAccounts(settings.firebaseDbUrl, settings.syncPasscode)
                .getOrNull()
                ?.firstOrNull { it.id == nextReady.id }
            if (recheck != null &&
                recheck.category == VaultCategory.FARMING &&
                (recheck.assignedDevice != myDeviceName || recheck.assignedPackage != pkg)
            ) {
                WatchdogRuntimeHub.addLog(pkg, "คุกกี้ ${nextReady.displayName()} ถูกเครื่องอื่นหยิบไปแล้ว (ข้ามไปรอบถัดไป)", isError = true)
                return
            }
        }

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, pkg, nextReady.cookie)
        if (!injectRes.success) {
            if (settings.isSyncConfigured) {
                syncVaultEntryCategory(
                    entryId = nextReady.id,
                    newCategory = VaultCategory.READY,
                    settings = settings,
                    assignedPackage = "",
                    clearAssignedDevice = true
                )
            }
            WatchdogRuntimeHub.addLog(pkg, "สลับคุกกี้ไม่สำเร็จ: ${injectRes.message}", isError = true)
            return
        }
        CookieValidator.invalidate(pkg)
        lastCookieLogKey.remove(pkg)
        lastCookieCheckMs.remove(pkg)
        lastCookieCheckResult.remove(pkg)
        lastInvalidTargetCategory.remove(pkg)
        forcedDisconnectPackages.remove(pkg)
        processFirstSeenMs.remove(pkg)
        lastSyncedFarmingIds.remove(nextReady.id)
        WatchdogRuntimeHub.clearRuntimeForCookieSwap(pkg)
        AutoexecInstaller.ensureInstalledForPackage(
            packageName = pkg,
            autoLowGraphics = settings.autoLowGraphics,
            autoMuteAudio = settings.autoMuteAudio,
            customUserScript = settings.customUserScript,
            ultraLowMode = settings.ultraLowMode,
            disable3dRender = settings.optDisable3dRender,
            fpsCapEnabled = settings.optFpsCapEnabled,
            fpsCapValue = settings.optFpsCapValue,
            potatoMode = settings.optPotatoMode,
            periodicGc = settings.optPeriodicGc,
            stripTexturesAndClothing = settings.optStripTexturesAndClothing,
            stripWorldLighting = settings.optStripWorldLighting,
            slowHeartbeat = settings.optSlowHeartbeat,
            hideCoreGuiAndReassert3d = settings.optHideCoreGuiAndReassert3d
        )

        val updatedAcc = account.copy(activeVaultEntryId = nextReady.id, savedCookie = nextReady.cookie)
        repository.updateActiveVaultBinding(pkg, nextReady.id, nextReady.cookie)
        syncVaultEntryCategory(
            entryId = nextReady.id,
            newCategory = VaultCategory.FARMING,
            settings = settings,
            assignedPackage = pkg,
            placeId = updatedAcc.placeId
        )
        WatchdogRuntimeHub.addLog(pkg, "สลับคุกกี้ ${nextReady.displayName()} สำเร็จ -> เปิดเข้าเกมใหม่")
        launchCloneSafe(
            account = updatedAcc,
            isAutoRejoin = true,
            settings = settings,
            freeformBounds = freeformBounds,
            rooted = true,
            bypassCooldown = true
        )
    }

    private fun startWorkerSyncLoop() {
        if (workerSyncJob?.isActive == true) return
        workerSyncJob = serviceScope.launch {
            try {
                val initialSettings = repository.settingsFlow.first()
                if (initialSettings.deviceMode == DeviceMode.WORKER && initialSettings.isSyncConfigured) {
                    lastPushedWorkerSig = ""
                    lastWorkerPushMs = 0L
                    if (initialSettings.followMaster && !workerConfigPulledOnStart) {
                        workerConfigPulledOnStart = true
                        pullAndApplyRemoteConfigOnce(initialSettings)
                    }
                    // Report presence immediately on first connect so Master shows online right away
                    val latestSettings = repository.settingsFlow.first()
                    pushWorkerSnapshotIfNeeded(latestSettings, force = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                WatchdogRuntimeHub.addLog("SYNC", "เริ่มซิงก์เครื่องหลักขัดข้อง (จะลองใหม่): ${e.message}", isError = true)
            }
            while (isActive) {
                try {
                    val settings = repository.settingsFlow.first()
                    if (settings.deviceMode == DeviceMode.WORKER && settings.isSyncConfigured) {
                        runWorkerSyncTick(settings)
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastStaleCleanupMs >= staleCleanupIntervalMs) {
                            lastStaleCleanupMs = nowMs
                            FirebaseVaultClient.cleanupStaleNodes(settings.firebaseDbUrl, settings.syncPasscode)
                        }
                    }
                    delay(10_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    WatchdogRuntimeHub.addLog("SYNC", "ลูปซิงก์พบข้อผิดพลาดชั่วคราว (จะลองใหม่ใน 10 วิ): ${e.message}", isError = true)
                    delay(10_000L)
                }
            }
        }
    }

    private suspend fun pullAndApplyRemoteConfigOnce(settings: WatchdogSettings) {
        FirebaseVaultClient.fetchRemoteConfig(settings.firebaseDbUrl, settings.syncPasscode)
            .getOrNull()
            ?.let { remoteCfg ->
                if (remoteCfg.updatedAtMs > settings.lastAppliedRemoteConfigMs) {
                    val scriptChanged = remoteCfg.customUserScript != settings.customUserScript
                    val optChanged = remoteCfg.autoLowGraphics != settings.autoLowGraphics ||
                        remoteCfg.autoMuteAudio != settings.autoMuteAudio ||
                        remoteCfg.ultraLowMode != settings.ultraLowMode ||
                        remoteCfg.optDisable3dRender != settings.optDisable3dRender ||
                        remoteCfg.optFpsCapEnabled != settings.optFpsCapEnabled ||
                        remoteCfg.optFpsCapValue != settings.optFpsCapValue ||
                        remoteCfg.optPotatoMode != settings.optPotatoMode ||
                        remoteCfg.optPeriodicGc != settings.optPeriodicGc ||
                        remoteCfg.optStripTexturesAndClothing != settings.optStripTexturesAndClothing ||
                        remoteCfg.optStripWorldLighting != settings.optStripWorldLighting ||
                        remoteCfg.optSlowHeartbeat != settings.optSlowHeartbeat ||
                        remoteCfg.optHideCoreGuiAndReassert3d != settings.optHideCoreGuiAndReassert3d
                    val incomingPlaceId = remoteCfg.defaultPlaceId.filter { it.isDigit() }.take(32)
                    val incomingVipLink = remoteCfg.defaultVipLink.trim().take(512)
                    repository.updateSettings { current ->
                        current.copy(
                            checkIntervalSec = remoteCfg.checkIntervalSec.coerceIn(3, 120),
                            disconnectTimeoutSec = remoteCfg.disconnectTimeoutSec.coerceIn(10, 300),
                            launchDelaySec = remoteCfg.launchDelaySec.coerceIn(1, 60),
                            autoTileWindows = remoteCfg.autoTileWindows,
                            autoLowGraphics = remoteCfg.autoLowGraphics,
                            autoMuteAudio = remoteCfg.autoMuteAudio,
                            ultraLowMode = remoteCfg.ultraLowMode,
                            optDisable3dRender = remoteCfg.optDisable3dRender,
                            optFpsCapEnabled = remoteCfg.optFpsCapEnabled,
                            optFpsCapValue = remoteCfg.optFpsCapValue.coerceIn(1, 240),
                            optPotatoMode = remoteCfg.optPotatoMode,
                            optPeriodicGc = remoteCfg.optPeriodicGc,
                            optClearCache = remoteCfg.optClearCache,
                            optDisableAnimations = remoteCfg.optDisableAnimations,
                            optScaleDisplay = remoteCfg.optScaleDisplay,
                            optDisplayDpi = remoteCfg.optDisplayDpi.coerceIn(240, 1000),
                            optLightWatchdog = remoteCfg.optLightWatchdog,
                            optStripTexturesAndClothing = remoteCfg.optStripTexturesAndClothing,
                            optStripWorldLighting = remoteCfg.optStripWorldLighting,
                            optDisableOverlayPulse = remoteCfg.optDisableOverlayPulse,
                            optSlowOverlayStats = remoteCfg.optSlowOverlayStats,
                            optSlowHeartbeat = remoteCfg.optSlowHeartbeat,
                            optLockRefreshRate = remoteCfg.optLockRefreshRate,
                            optHideCoreGuiAndReassert3d = remoteCfg.optHideCoreGuiAndReassert3d,
                            customUserScript = remoteCfg.customUserScript,
                            defaultPlaceId = incomingPlaceId.ifBlank { current.defaultPlaceId },
                            defaultVipLink = incomingVipLink.ifBlank { current.defaultVipLink },
                            lastAppliedRemoteConfigMs = remoteCfg.updatedAtMs
                        )
                    }
                    if (incomingPlaceId.isNotBlank() || incomingVipLink.isNotBlank()) {
                        repository.updateAccounts { list ->
                            list.map { acc ->
                                acc.copy(
                                    placeId = incomingPlaceId.ifBlank { acc.placeId },
                                    vipLink = incomingVipLink.ifBlank { acc.vipLink }
                                )
                            }
                        }
                    }
                    if (scriptChanged || optChanged) {
                        AutoexecInstaller.installToAllTargets(
                            context = applicationContext,
                            customPaths = settings.customAutoexecPaths,
                            safTreeUris = settings.safTreeUris,
                            autoLowGraphics = remoteCfg.autoLowGraphics,
                            autoMuteAudio = remoteCfg.autoMuteAudio,
                            customUserScript = remoteCfg.customUserScript,
                            ultraLowMode = remoteCfg.ultraLowMode,
                            disable3dRender = remoteCfg.optDisable3dRender,
                            fpsCapEnabled = remoteCfg.optFpsCapEnabled,
                            fpsCapValue = remoteCfg.optFpsCapValue,
                            potatoMode = remoteCfg.optPotatoMode,
                            periodicGc = remoteCfg.optPeriodicGc,
                            stripTexturesAndClothing = remoteCfg.optStripTexturesAndClothing,
                            stripWorldLighting = remoteCfg.optStripWorldLighting,
                            slowHeartbeat = remoteCfg.optSlowHeartbeat,
                            hideCoreGuiAndReassert3d = remoteCfg.optHideCoreGuiAndReassert3d
                        )
                    }
                    val mapNote = if (incomingPlaceId.isNotBlank()) " (เลขแมพ $incomingPlaceId)" else ""
                    WatchdogRuntimeHub.addLog(
                        "CONFIG",
                        "รับการตั้งค่า/เลขแมพ$mapNote จากเครื่องหลัก (Master) ตอนเริ่มทำงานแล้ว"
                    )
                }
            }
    }

    private suspend fun runWorkerSyncTick(settings: WatchdogSettings) {
        val deviceId = repository.ensureDeviceId()
        val deviceName = settings.deviceName.ifBlank { "Cloud-01" }
        val rooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
            WatchdogRuntimeHub.setRooted(it)
        }

        // 1. Lightweight 10s check ONLY for remote commands (START_ALL / STOP_ALL / DEPLOY / LOGOUT)
        val commands = FirebaseVaultClient.fetchCommandsForDevice(
            baseUrl = settings.firebaseDbUrl,
            passcode = settings.syncPasscode,
            deviceId = deviceId,
            deviceName = deviceName
        ).getOrElse {
            WatchdogRuntimeHub.setSyncStatusText("ซิงก์ Firebase ขัดข้อง: ${it.message}")
            return
        }

        var sawDeployCommand = false
        for (cmd in commands) {
            when (cmd.action) {
                RemoteCommand.ACTION_DEPLOY_ENTRY -> {
                    sawDeployCommand = true
                    executeDeployCommand(cmd, settings, deviceName, rooted, deviceId)
                }
                RemoteCommand.ACTION_REMOTE_LOGOUT -> executeRemoteLogoutCommand(cmd, settings)
                RemoteCommand.ACTION_REMOTE_LOGOUT_ALL -> executeRemoteLogoutAllCommand(settings)
                RemoteCommand.ACTION_START_ALL -> {
                    WatchdogRuntimeHub.addLog("REMOTE", "ได้รับคำสั่ง Start ทุกจอจากเครื่องหลัก")
                    triggerLaunchAll()
                }
                RemoteCommand.ACTION_STOP_ALL -> {
                    executeRemoteStopAllCommand()
                }
            }
            FirebaseVaultClient.deleteCommand(settings.firebaseDbUrl, settings.syncPasscode, cmd.id)
        }

        // 2. Compute whether any pending delivery/key reply needs to be polled
        val enabledAccounts = repository.accountsFlow.first().filter { it.enabled }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value
        val requestedSlots = computeRequestedSlots(settings, enabledAccounts, runtimeMap, rooted)

        if (requestedSlots > 0 || sawDeployCommand) {
            awaitingCookieDelivery = true
        }

        // 3. Only check transient cookie deliveries when Worker actually requested cookies
        if (rooted && awaitingCookieDelivery) {
            val deliveries = FirebaseVaultClient.fetchDeliveriesForDevice(
                baseUrl = settings.firebaseDbUrl,
                passcode = settings.syncPasscode,
                deviceId = deviceId
            ).getOrDefault(emptyList())
            if (deliveries.isNotEmpty()) {
                for (entry in deliveries) {
                    val applied = applyDeliveredEntryToFreeSlot(entry, settings, deviceName)
                    if (applied) {
                        FirebaseVaultClient.deleteDelivery(settings.firebaseDbUrl, settings.syncPasscode, deviceId, entry.id)
                    } else {
                        break
                    }
                }
            }
            if (requestedSlots == 0 && !sawDeployCommand) {
                awaitingCookieDelivery = false
            }
        }

        // 4. Only check transient Delta key replies when at least one clone awaits a key
        val hasPendingKey = lastKeyRequestPushMs.isNotEmpty() || enabledAccounts.any { acc ->
            runtimeMap[acc.packageName]?.status == CloneStatus.KEY_REQUIRED ||
                WatchdogRuntimeHub.getSentKeyLink(acc.packageName).isNotBlank()
        }
        if (rooted && hasPendingKey) {
            consumePendingKeyReplies(settings, deviceId)
        }

        // 5. Event-driven status push: write ONLY when state changes or 4m keepalive elapses
        pushWorkerSnapshotIfNeeded(settings)
    }

    private suspend fun computeRequestedSlots(
        settings: WatchdogSettings,
        enabledAccounts: List<CloneAccount>,
        runtimeMap: Map<String, CloneRuntimeState>,
        rooted: Boolean
    ): Int {
        if (!settings.followMaster || !rooted) return 0
        return enabledAccounts.count { acc ->
            val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
            val isFree = st != CloneStatus.IN_GAME && st != CloneStatus.WAITING && st != CloneStatus.KEY_REQUIRED
            if (!isFree) return@count false
            val check = CookieValidator.checkPackage(applicationContext, acc.packageName)
            check.cookieMissing || check.validity == CookieValidity.INVALID_OR_LOCKED
        }
    }

    private suspend fun pushWorkerSnapshotIfNeeded(
        settings: WatchdogSettings,
        force: Boolean = false
    ) {
        if (settings.deviceMode != DeviceMode.WORKER || !settings.isSyncConfigured) return
        workerPushMutex.withLock {
            val deviceId = repository.ensureDeviceId()
            val deviceName = settings.deviceName.ifBlank { "Cloud-01" }
            val rooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                WatchdogRuntimeHub.setRooted(it)
            }
            val enabledAccounts = repository.accountsFlow.first().filter { it.enabled }
            val runtimeMap = WatchdogRuntimeHub.runtimeStates.value
            val slotStates = enabledAccounts.map { acc ->
                val rt = runtimeMap[acc.packageName]
                val status = rt?.status ?: CloneStatus.DISCONNECTED
                WorkerSlotState(
                    packageName = acc.packageName,
                    status = status.name,
                    username = rt?.onlineUsername?.ifBlank { null } ?: acc.robloxUsername,
                    entryId = acc.activeVaultEntryId,
                    placeId = rt?.activePlaceId?.ifBlank { null } ?: acc.placeId,
                    lastSeenMs = maxOf(rt?.lastHeartbeatMs ?: 0L, rt?.lastLaunchMs ?: 0L)
                )
            }
            val activeSlots = slotStates.count {
                it.status == CloneStatus.IN_GAME.name ||
                    it.status == CloneStatus.WAITING.name ||
                    it.status == CloneStatus.KEY_REQUIRED.name
            }
            val freeSlots = (enabledAccounts.size - activeSlots).coerceAtLeast(0)
            val requestedSlots = computeRequestedSlots(settings, enabledAccounts, runtimeMap, rooted)
            if (requestedSlots > 0) {
                awaitingCookieDelivery = true
            }

            val now = System.currentTimeMillis()
            val stateSig = buildString {
                append(deviceName).append('|')
                append(activeSlots).append('|')
                append(freeSlots).append('|')
                append(requestedSlots).append('|')
                slotStates.forEach { st ->
                    append(st.packageName).append(':').append(st.status).append(':').append(st.username).append(';')
                }
            }
            val shouldPush = force ||
                stateSig != lastPushedWorkerSig ||
                (now - lastWorkerPushMs) >= workerKeepaliveMs

            if (!shouldPush) return@withLock

            val snapshot = WorkerStatusSnapshot(
                deviceId = deviceId,
                deviceName = deviceName,
                totalSlots = enabledAccounts.size,
                activeSlots = activeSlots,
                freeSlots = freeSlots,
                requestedSlots = requestedSlots,
                updatedAtMs = now,
                slotStatuses = slotStates
            )

            FirebaseVaultClient.pushWorkerStatus(
                baseUrl = settings.firebaseDbUrl,
                passcode = settings.syncPasscode,
                snapshot = snapshot
            ).onSuccess {
                lastPushedWorkerSig = stateSig
                lastWorkerPushMs = now
                val reqPart = if (requestedSlots > 0) " • ขอ $requestedSlots" else ""
                WatchdogRuntimeHub.setSyncStatusText("ซิงก์สำเร็จ ($deviceName • ว่าง $freeSlots/${enabledAccounts.size}$reqPart)")
            }.onFailure { err ->
                WatchdogRuntimeHub.setSyncStatusText("อัปเดตสถานะไม่สำเร็จ: ${err.message}")
            }
        }
    }

    private fun handleClipboardChangedForKeyLink() {
        val raw = runCatching {
            clipboardManager?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(applicationContext)
                ?.toString()
                .orEmpty()
        }.getOrDefault("")
        val url = DeltaKeyHelper.extractHttpUrl(raw) ?: return
        if (!DeltaKeyHelper.isLikelyKeySystemUrl(url)) return
        val nowMs = System.currentTimeMillis()
        if (url == lastListenerPushedUrl && (nowMs - lastListenerPushedMs) < listenerDedupCooldownMs) return

        serviceScope.launch {
            val settings = repository.settingsFlow.first()
            val accounts = repository.accountsFlow.first().filter { it.enabled }
            if (accounts.isEmpty()) return@launch
            val runtimeMap = WatchdogRuntimeHub.runtimeStates.value

            // All clones share the exact same key & link: record for every clone awaiting a key
            // and push ONE clean shared request to Master immediately (no blocking on multi-clone).
            val keyRequiredPkgs = accounts.filter {
                runtimeMap[it.packageName]?.status == CloneStatus.KEY_REQUIRED
            }.map { it.packageName }.toMutableSet()

            if (keyRequiredPkgs.isEmpty()) {
                val fgPkg = if (RootHelper.isRooted()) {
                    RootHelper.getForegroundPackage(accounts.map { it.packageName }.toSet())
                } else {
                    null
                }
                if (fgPkg != null && runtimeMap[fgPkg]?.status != CloneStatus.IN_GAME) {
                    keyRequiredPkgs.add(fgPkg)
                    WatchdogRuntimeHub.updateRuntimeState(
                        fgPkg,
                        CloneStatus.KEY_REQUIRED,
                        runtimeMap[fgPkg]?.processRunning ?: true
                    )
                }
            }

            lastAutoCapturedUrl = url
            val recordTargets = if (keyRequiredPkgs.isNotEmpty()) keyRequiredPkgs else accounts.map { it.packageName }.toSet()
            recordTargets.forEach { WatchdogRuntimeHub.recordSentKeyLink(it, url) }

            if (settings.isSyncConfigured) {
                val pushed = maybePushSharedKeyRequest(
                    allEnabled = accounts,
                    keyRequiredPkgs = keyRequiredPkgs,
                    settings = settings,
                    forcedLink = url
                )
                if (pushed) {
                    lastListenerPushedUrl = url
                    lastListenerPushedMs = System.currentTimeMillis()
                }
            } else {
                lastListenerPushedUrl = url
                lastListenerPushedMs = System.currentTimeMillis()
                WatchdogRuntimeHub.addLog(
                    "KEY",
                    "ดักจับลิงก์รับคีย์อัตโนมัติพร้อมคัดลอกแล้ว (ใช้ร่วมกันทุกจอ)"
                )
            }
        }
    }

    private suspend fun tryAutoCaptureKeyLink(): String {
        if (!clipboardAppOpAttempted) {
            clipboardAppOpAttempted = true
            DeltaKeyHelper.grantBackgroundClipboardPermission(applicationContext.packageName)
        }

        // 1. Best-effort background clipboard check (strictly allowlisted key-system hosts only)
        val fromClipboard = withContext(Dispatchers.Main) {
            runCatching {
                val cm = clipboardManager
                    ?: (applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                val raw = cm.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(applicationContext)
                    ?.toString()
                    .orEmpty()
                val url = DeltaKeyHelper.extractHttpUrl(raw)
                if (url != null && DeltaKeyHelper.isLikelyKeySystemUrl(url)) url else null
            }.getOrNull()
        }
        if (!fromClipboard.isNullOrBlank()) return fromClipboard

        // 2. Fallback: scan recent logcat for ACTION_VIEW key-system intents
        return DeltaKeyHelper.sniffRecentKeyLinkFromLogcat().orEmpty()
    }

    private suspend fun maybePushSharedKeyRequest(
        allEnabled: List<CloneAccount>,
        keyRequiredPkgs: Set<String>,
        settings: WatchdogSettings,
        forcedLink: String = ""
    ): Boolean {
        val now = System.currentTimeMillis()
        val prevSavedLink = lastAutoCapturedUrl.ifBlank {
            keyRequiredPkgs.firstNotNullOfOrNull { WatchdogRuntimeHub.getSentKeyLink(it).takeIf(String::isNotBlank) }.orEmpty()
        }
        var savedLink = prevSavedLink
        var capturedFreshLink = false

        val candidateLink = forcedLink.ifBlank { tryAutoCaptureKeyLink() }
        if (candidateLink.isNotBlank() && (forcedLink.isNotBlank() || candidateLink != prevSavedLink)) {
            lastAutoCapturedUrl = candidateLink
            savedLink = candidateLink
            val recordTargets = if (keyRequiredPkgs.isNotEmpty()) keyRequiredPkgs else allEnabled.map { it.packageName }.toSet()
            recordTargets.forEach { WatchdogRuntimeHub.recordSentKeyLink(it, candidateLink) }
            capturedFreshLink = true
        }

        // Only send key request to Master once we actually have a captured link
        if (savedLink.isBlank()) return false

        val sharedKey = KeyRequest.PACKAGE_ALL
        val lastPush = lastKeyRequestPushMs[sharedKey] ?: 0L
        if (!capturedFreshLink && (now - lastPush) < keyRequestThrottleMs) return false

        val deviceId = repository.ensureDeviceId()
        val deviceName = settings.deviceName.ifBlank { "Cloud-01" }
        val reqId = FirebaseVaultClient.buildKeyRequestId(deviceId, sharedKey)
        val displayLabel = if (keyRequiredPkgs.isNotEmpty()) {
            "ทุกจอ (${keyRequiredPkgs.size}/${allEnabled.size} จอรอคีย์)"
        } else {
            "ทุกจอ (${allEnabled.size} จอ)"
        }

        val req = KeyRequest(
            id = reqId,
            deviceId = deviceId,
            deviceName = deviceName,
            packageName = sharedKey,
            displayLabel = displayLabel,
            keyLink = savedLink,
            keyFilePath = "",
            keyStatus = KeyRequest.STATUS_LINK_READY,
            updatedAtMs = now
        )
        val res = FirebaseVaultClient.pushKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, req)
        res.onSuccess {
            lastKeyRequestPushMs[sharedKey] = now
            lastListenerPushedUrl = savedLink
            lastListenerPushedMs = now
            WatchdogRuntimeHub.addLog(
                "KEY",
                "ดักจับลิงก์รับคีย์อัตโนมัติและส่งไปยัง Master แล้ว ($displayLabel)"
            )
        }.onFailure { err ->
            WatchdogRuntimeHub.addLog(
                "KEY",
                "ส่งลิงก์รับคีย์ไปยัง Master ไม่สำเร็จ (จะลองใหม่): ${err.message}",
                isError = true
            )
        }
        return res.isSuccess
    }

    private suspend fun clearPendingKeyRequestIfNeeded(pkg: String, settings: WatchdogSettings) {
        val prevLink = WatchdogRuntimeHub.getSentKeyLink(pkg)
        WatchdogRuntimeHub.clearSentKeyLink(pkg)
        lastKeyRequestPushMs.remove(pkg)

        val stillWaiting = WatchdogRuntimeHub.runtimeStates.value.any { (otherPkg, state) ->
            otherPkg != pkg && state.status == CloneStatus.KEY_REQUIRED
        }
        if (!stillWaiting) {
            if (prevLink.isNotBlank() && prevLink == lastAutoCapturedUrl) {
                lastAutoCapturedUrl = ""
            }
            if (prevLink.isNotBlank() && prevLink == lastListenerPushedUrl) {
                lastListenerPushedUrl = ""
                lastListenerPushedMs = 0L
            }
            val hadShared = lastKeyRequestPushMs.remove(KeyRequest.PACKAGE_ALL) != null || prevLink.isNotBlank()
            if (hadShared && settings.isSyncConfigured) {
                val deviceId = repository.ensureDeviceId()
                val sharedReqId = FirebaseVaultClient.buildKeyRequestId(deviceId, KeyRequest.PACKAGE_ALL)
                FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, sharedReqId)
                val legacyReqId = FirebaseVaultClient.buildKeyRequestId(deviceId, pkg)
                FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, legacyReqId)
            }
        }
    }

    private suspend fun consumePendingKeyReplies(settings: WatchdogSettings, deviceId: String) {
        val replies = FirebaseVaultClient.fetchKeyRepliesForDevice(
            baseUrl = settings.firebaseDbUrl,
            passcode = settings.syncPasscode,
            deviceId = deviceId
        ).getOrDefault(emptyList())
        if (replies.isEmpty()) return

        val enabledAccounts = repository.accountsFlow.first().filter { it.enabled }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value

        for (reply in replies) {
            // Every clone on this device shares the same Delta key: broadcast the reply to ALL enabled clones
            val targetPkgs = enabledAccounts.map { it.packageName }.ifEmpty {
                listOf(reply.packageName).filter { it.isNotBlank() && it != KeyRequest.PACKAGE_ALL }
            }
            if (targetPkgs.isEmpty()) {
                FirebaseVaultClient.deleteKeyReply(settings.firebaseDbUrl, settings.syncPasscode, deviceId, reply.packageName)
                continue
            }

            var writtenCount = 0
            val failedPkgs = mutableListOf<String>()
            var lastErrMsg = ""
            val pkgsToRestart = mutableListOf<String>()

            for (pkg in targetPkgs) {
                val writeRes = DeltaKeyHelper.writeDeltaKey(
                    packageName = pkg,
                    keyValue = reply.keyValue,
                    preferredPath = if (pkg == reply.packageName) reply.targetPath else "",
                    allowGlobalPath = false
                )
                if (writeRes.isSuccess) {
                    writtenCount++
                    WatchdogRuntimeHub.clearSentKeyLink(pkg)
                    lastCookieLogKey.remove(pkg)
                    CookieValidator.invalidate(pkg)
                    if (runtimeMap[pkg]?.status != CloneStatus.IN_GAME) {
                        pkgsToRestart.add(pkg)
                    }
                } else {
                    failedPkgs.add(pkg)
                    lastErrMsg = writeRes.exceptionOrNull()?.message.orEmpty()
                }
            }

            val allSucceeded = failedPkgs.isEmpty()
            val retryKey = reply.packageName.ifBlank { KeyRequest.PACKAGE_ALL }
            val attempt = if (allSucceeded) 0 else (keyReplyRetryCounts[retryKey] ?: 0) + 1

            if (allSucceeded || attempt >= maxKeyReplyWriteRetries) {
                keyReplyRetryCounts.remove(retryKey)
                FirebaseVaultClient.deleteKeyReply(settings.firebaseDbUrl, settings.syncPasscode, deviceId, reply.packageName)
                val reqId = FirebaseVaultClient.buildKeyRequestId(deviceId, reply.packageName)
                FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, reqId)
                val sharedReqId = FirebaseVaultClient.buildKeyRequestId(deviceId, KeyRequest.PACKAGE_ALL)
                if (sharedReqId != reqId) {
                    FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, sharedReqId)
                }
                lastKeyRequestPushMs.remove(KeyRequest.PACKAGE_ALL)
                lastKeyRequestPushMs.remove(reply.packageName)
                lastAutoCapturedUrl = ""
                lastListenerPushedUrl = ""
                lastListenerPushedMs = 0L

                if (allSucceeded) {
                    WatchdogRuntimeHub.addLog(
                        "KEY",
                        "รับคีย์จาก Master -> เขียนลงครบ $writtenCount/${targetPkgs.size} จอสำเร็จ (รีสตาร์ท ${pkgsToRestart.size} จอที่รอคีย์)"
                    )
                } else {
                    WatchdogRuntimeHub.addLog(
                        "KEY",
                        "เขียนคีย์สำเร็จ $writtenCount/${targetPkgs.size} จอ ไม่สำเร็จ: ${failedPkgs.joinToString()} ($lastErrMsg)",
                        isError = true
                    )
                }
            } else {
                keyReplyRetryCounts[retryKey] = attempt
                WatchdogRuntimeHub.addLog(
                    "KEY",
                    "เขียนคีย์ได้ $writtenCount/${targetPkgs.size} จอ (ครั้งที่ $attempt/$maxKeyReplyWriteRetries) จะลองใหม่อัตโนมัติ: $lastErrMsg",
                    isError = true
                )
            }

            pkgsToRestart.forEach { pkg ->
                triggerRejoinOne(pkg, isAutoRejoin = false)
            }
        }
    }

    /**
     * Tier 1: Since every clone on the device shares the same Delta key, copy the valid key file
     * from any healthy IN_GAME clone into waiting/KEY_REQUIRED clones whose key is missing or older.
     * Avoids touching clones that already have the exact same key (just loading slowly).
     */
    private suspend fun syncKeyFromHealthyClone(
        allEnabled: List<CloneAccount>,
        inGamePkgs: List<String>,
        targetPkgs: Set<String>
    ): Boolean {
        val now = System.currentTimeMillis()
        val eligibleTargets = targetPkgs.filter { pkg ->
            pkg !in inGamePkgs && now - (lastKeyCloneSyncMs[pkg] ?: 0L) >= keyCloneSyncCooldownMs
        }
        if (eligibleTargets.isEmpty()) return false

        var sourcePkg: String? = null
        var sourceKey: String? = null
        for (pkg in inGamePkgs) {
            val k = DeltaKeyHelper.readDeltaKey(pkg)
            if (!k.isNullOrBlank()) {
                sourcePkg = pkg
                sourceKey = k
                break
            }
        }
        if (sourcePkg == null || sourceKey.isNullOrBlank()) return false

        val labelByPkg = allEnabled.associateBy { it.packageName }
        val sourceLabel = labelByPkg[sourcePkg]?.displayLabel?.ifBlank { sourcePkg } ?: sourcePkg
        var copiedCount = 0
        val copiedPkgs = mutableListOf<String>()

        for (targetPkg in eligibleTargets) {
            val currentTargetKey = DeltaKeyHelper.readDeltaKey(targetPkg)
            if (currentTargetKey == sourceKey) {
                lastKeyCloneSyncMs[targetPkg] = now
                continue
            }
            val writeRes = DeltaKeyHelper.writeDeltaKey(
                packageName = targetPkg,
                keyValue = sourceKey,
                allowGlobalPath = false
            )
            lastKeyCloneSyncMs[targetPkg] = now
            if (writeRes.isSuccess) {
                copiedCount++
                copiedPkgs.add(targetPkg)
                WatchdogRuntimeHub.clearSentKeyLink(targetPkg)
                lastCookieLogKey.remove(targetPkg)
                CookieValidator.invalidate(targetPkg)
            }
        }

        if (copiedCount > 0) {
            WatchdogRuntimeHub.addLog(
                "KEY",
                "คัดลอกคีย์จากจอที่เข้าเกมได้แล้ว ($sourceLabel) -> ใส่ให้ $copiedCount จออัตโนมัติ (ไม่ต้องขอคีย์ใหม่)"
            )
            copiedPkgs.forEach { triggerRejoinOne(it, isAutoRejoin = false) }
            return true
        }
        return false
    }

    private suspend fun executeDeployCommand(
        cmd: RemoteCommand,
        settings: WatchdogSettings,
        deviceName: String,
        rooted: Boolean,
        deviceId: String
    ) {
        if (!rooted) {
            WatchdogRuntimeHub.addLog("REMOTE", "คำสั่ง Deploy ล้มเหลว: เครื่องนี้ไม่มี Root (su)", isError = true)
            return
        }
        val enabled = repository.accountsFlow.first().filter { it.enabled }
        if (enabled.isEmpty()) {
            WatchdogRuntimeHub.addLog("REMOTE", "ไม่มีจอโคลนที่เปิดใช้งานสำหรับรับ Deploy", isError = true)
            return
        }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value
        val targetAcc = if (cmd.targetPackage.isNotBlank()) {
            enabled.firstOrNull { it.packageName == cmd.targetPackage }
        } else {
            enabled.firstOrNull { acc ->
                val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
                acc.activeVaultEntryId.isBlank() &&
                    st != CloneStatus.IN_GAME &&
                    st != CloneStatus.WAITING &&
                    st != CloneStatus.KEY_REQUIRED
            } ?: enabled.firstOrNull { acc ->
                val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
                st == CloneStatus.DISCONNECTED || st == CloneStatus.NEED_VERIFY
            }
        }
        if (targetAcc == null) {
            WatchdogRuntimeHub.addLog("REMOTE", "ไม่มีจอว่างสำหรับ Deploy (${cmd.entryId})", isError = true)
            return
        }

        // Prefer lightweight transient delivery queue first, then fall back to vault snapshot
        val deliveries = FirebaseVaultClient.fetchDeliveriesForDevice(
            settings.firebaseDbUrl, settings.syncPasscode, deviceId
        ).getOrDefault(emptyList())
        val deliveredEntry = deliveries.firstOrNull { it.id == cmd.entryId }
        val entry = deliveredEntry ?: run {
            val remoteEntries = FirebaseVaultClient.fetchAllAccounts(settings.firebaseDbUrl, settings.syncPasscode)
                .getOrNull()
                ?.also {
                    repository.replaceVaultEntries(it)
                    WatchdogRuntimeHub.setVaultEntries(it)
                }
                ?: repository.vaultEntriesFlow.first()
            remoteEntries.firstOrNull { it.id == cmd.entryId }
        }
        if (entry == null) {
            WatchdogRuntimeHub.addLog("REMOTE", "ไม่พบคุกกี้ที่สั่ง Deploy (${cmd.entryId})", isError = true)
            return
        }

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, targetAcc.packageName, entry.cookie)
        if (!injectRes.success) {
            WatchdogRuntimeHub.addLog("REMOTE", "Inject ล้มเหลว (เก็บคิวส่งไว้ลองใหม่): ${injectRes.message}", isError = true)
            return
        }
        if (deliveredEntry != null) {
            FirebaseVaultClient.deleteDelivery(settings.firebaseDbUrl, settings.syncPasscode, deviceId, deliveredEntry.id)
        }
        val oldEntryId = targetAcc.activeVaultEntryId
        if (oldEntryId.isNotBlank() && oldEntryId != entry.id) {
            lastSyncedFarmingIds.remove(oldEntryId)
            syncVaultEntryCategory(
                entryId = oldEntryId,
                newCategory = VaultCategory.READY,
                settings = settings,
                assignedPackage = "",
                clearAssignedDevice = true
            )
        }
        CookieValidator.invalidate(targetAcc.packageName)
        lastCookieLogKey.remove(targetAcc.packageName)
        lastCookieCheckMs.remove(targetAcc.packageName)
        lastCookieCheckResult.remove(targetAcc.packageName)
        lastInvalidTargetCategory.remove(targetAcc.packageName)
        forcedDisconnectPackages.remove(targetAcc.packageName)
        processFirstSeenMs.remove(targetAcc.packageName)
        lastSyncedFarmingIds.remove(entry.id)
        WatchdogRuntimeHub.clearRuntimeForCookieSwap(targetAcc.packageName)
        AutoexecInstaller.ensureInstalledForPackage(
            packageName = targetAcc.packageName,
            autoLowGraphics = settings.autoLowGraphics,
            autoMuteAudio = settings.autoMuteAudio,
            customUserScript = settings.customUserScript,
            ultraLowMode = settings.ultraLowMode,
            disable3dRender = settings.optDisable3dRender,
            fpsCapEnabled = settings.optFpsCapEnabled,
            fpsCapValue = settings.optFpsCapValue,
            potatoMode = settings.optPotatoMode,
            periodicGc = settings.optPeriodicGc,
            stripTexturesAndClothing = settings.optStripTexturesAndClothing,
            stripWorldLighting = settings.optStripWorldLighting,
            slowHeartbeat = settings.optSlowHeartbeat,
            hideCoreGuiAndReassert3d = settings.optHideCoreGuiAndReassert3d
        )

        val effectivePlaceId = cmd.placeId.ifBlank { targetAcc.placeId }.ifBlank { settings.defaultPlaceId }
        val effectiveVip = cmd.vipLink.ifBlank { targetAcc.vipLink }.ifBlank { settings.defaultVipLink }
        val updatedAcc = targetAcc.copy(
            activeVaultEntryId = entry.id,
            savedCookie = entry.cookie,
            placeId = effectivePlaceId,
            vipLink = effectiveVip
        )
        repository.updateActiveVaultBinding(targetAcc.packageName, entry.id, entry.cookie)
        syncVaultEntryCategory(
            entryId = entry.id,
            newCategory = VaultCategory.FARMING,
            settings = settings,
            assignedDevice = deviceName,
            assignedPackage = targetAcc.packageName,
            placeId = effectivePlaceId
        )

        val idx = enabled.indexOfFirst { it.packageName == targetAcc.packageName }.coerceAtLeast(0)
        val bounds = RootHelper.computeGridBounds(
            applicationContext,
            enabled.size,
            forceLandscape = true
        ).getOrNull(idx)
        WatchdogRuntimeHub.addLog("REMOTE", "Deploy ${entry.displayName()} -> ${targetAcc.displayLabel}")
        launchCloneSafe(
            account = updatedAcc,
            isAutoRejoin = false,
            settings = settings,
            freeformBounds = bounds,
            rooted = true,
            bypassCooldown = true
        )
    }

    private suspend fun applyDeliveredEntryToFreeSlot(
        entry: VaultAccountEntry,
        settings: WatchdogSettings,
        deviceName: String
    ): Boolean {
        val enabled = repository.accountsFlow.first().filter { it.enabled }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value
        // Only fill a truly unbound slot so an active/temporarily disconnected account is never overwritten
        val targetAcc = enabled.firstOrNull { acc ->
            val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
            acc.activeVaultEntryId.isBlank() &&
                st != CloneStatus.IN_GAME &&
                st != CloneStatus.WAITING &&
                st != CloneStatus.KEY_REQUIRED
        }
        if (targetAcc == null) {
            WatchdogRuntimeHub.addLog(
                "DELIVERY",
                "ยังไม่มีจอว่างสำหรับคุกกี้ ${entry.displayName()} (เก็บคิวส่งไว้รอ)",
                isError = false
            )
            return false
        }

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, targetAcc.packageName, entry.cookie)
        if (!injectRes.success) {
            WatchdogRuntimeHub.addLog(
                "DELIVERY",
                "ใส่คุกกี้ ${entry.displayName()} ไม่สำเร็จ (เก็บคิวส่งไว้ลองใหม่): ${injectRes.message}",
                isError = true
            )
            return false
        }
        CookieValidator.invalidate(targetAcc.packageName)
        lastCookieLogKey.remove(targetAcc.packageName)
        lastCookieCheckMs.remove(targetAcc.packageName)
        lastCookieCheckResult.remove(targetAcc.packageName)
        lastInvalidTargetCategory.remove(targetAcc.packageName)
        forcedDisconnectPackages.remove(targetAcc.packageName)
        processFirstSeenMs.remove(targetAcc.packageName)
        lastSyncedFarmingIds.remove(entry.id)
        WatchdogRuntimeHub.clearRuntimeForCookieSwap(targetAcc.packageName)
        AutoexecInstaller.ensureInstalledForPackage(
            packageName = targetAcc.packageName,
            autoLowGraphics = settings.autoLowGraphics,
            autoMuteAudio = settings.autoMuteAudio,
            customUserScript = settings.customUserScript,
            ultraLowMode = settings.ultraLowMode,
            disable3dRender = settings.optDisable3dRender,
            fpsCapEnabled = settings.optFpsCapEnabled,
            fpsCapValue = settings.optFpsCapValue,
            potatoMode = settings.optPotatoMode,
            periodicGc = settings.optPeriodicGc,
            stripTexturesAndClothing = settings.optStripTexturesAndClothing,
            stripWorldLighting = settings.optStripWorldLighting,
            slowHeartbeat = settings.optSlowHeartbeat,
            hideCoreGuiAndReassert3d = settings.optHideCoreGuiAndReassert3d
        )

        val effectivePlaceId = entry.placeId.ifBlank { targetAcc.placeId }.ifBlank { settings.defaultPlaceId }
        val effectiveVip = targetAcc.vipLink.ifBlank { settings.defaultVipLink }
        val updatedAcc = targetAcc.copy(
            activeVaultEntryId = entry.id,
            savedCookie = entry.cookie,
            placeId = effectivePlaceId,
            vipLink = effectiveVip
        )
        repository.updateActiveVaultBinding(targetAcc.packageName, entry.id, entry.cookie)
        syncVaultEntryCategory(
            entryId = entry.id,
            newCategory = VaultCategory.FARMING,
            settings = settings,
            assignedDevice = deviceName,
            assignedPackage = targetAcc.packageName,
            placeId = effectivePlaceId
        )

        val idx = enabled.indexOfFirst { it.packageName == targetAcc.packageName }.coerceAtLeast(0)
        val bounds = RootHelper.computeGridBounds(
            applicationContext,
            enabled.size,
            forceLandscape = true
        ).getOrNull(idx)
        WatchdogRuntimeHub.addLog("DELIVERY", "รับคุกกี้ ${entry.displayName()} -> ${targetAcc.displayLabel} (ลบคิวชั่วคราวแล้ว)")
        launchCloneSafe(
            account = updatedAcc,
            isAutoRejoin = false,
            settings = settings,
            freeformBounds = bounds,
            rooted = true,
            bypassCooldown = true
        )
        return true
    }

    private suspend fun executeRemoteStopAllCommand() {
        launchAllJob?.cancel()
        launchAllJob = null
        WatchdogRuntimeHub.setLaunchingAll(false)
        val accounts = repository.accountsFlow.first()
        var stopped = 0
        for (acc in accounts) {
            if (RootHelper.forceStopPackage(acc.packageName)) {
                stopped++
            }
            WatchdogRuntimeHub.clearRuntimeAfterLogout(acc.packageName)
        }
        WatchdogRuntimeHub.addLog("REMOTE", "ได้รับคำสั่งปิดทุกจอจากเครื่องหลัก (ปิดแล้ว $stopped จอ)")
        pushWorkerSnapshotIfNeeded(repository.settingsFlow.first())
        pushOverlayRowsSnapshot()
    }

    private suspend fun executeRemoteLogoutCommand(cmd: RemoteCommand, settings: WatchdogSettings) {
        val accounts = repository.accountsFlow.first()
        val targetAcc = when {
            cmd.targetPackage.isNotBlank() -> accounts.firstOrNull { it.packageName == cmd.targetPackage }
            cmd.entryId.isNotBlank() -> accounts.firstOrNull { it.activeVaultEntryId == cmd.entryId }
            else -> null
        } ?: return

        val entryIdToRelease = cmd.entryId.ifBlank { targetAcc.activeVaultEntryId }
        RootHelper.forceStopAndClearCookie(applicationContext, targetAcc.packageName)
        CookieValidator.invalidate(targetAcc.packageName)
        lastCookieLogKey.remove(targetAcc.packageName)
        lastCookieCheckMs.remove(targetAcc.packageName)
        lastCookieCheckResult.remove(targetAcc.packageName)
        lastInvalidTargetCategory.remove(targetAcc.packageName)
        forcedDisconnectPackages.remove(targetAcc.packageName)
        processFirstSeenMs.remove(targetAcc.packageName)
        repository.updateActiveVaultBinding(targetAcc.packageName, "", "")
        WatchdogRuntimeHub.clearRuntimeAfterLogout(targetAcc.packageName)
        if (entryIdToRelease.isNotBlank()) {
            syncVaultEntryCategory(
                entryId = entryIdToRelease,
                newCategory = VaultCategory.READY,
                settings = settings,
                assignedPackage = "",
                clearAssignedDevice = true
            )
            lastSyncedFarmingIds.remove(entryIdToRelease)
        }
        WatchdogRuntimeHub.addLog("REMOTE", "สั่งล็อกเอาต์ ${targetAcc.displayLabel} และคืนจอว่างแล้ว")
        pushWorkerSnapshotIfNeeded(settings)
        pushOverlayRowsSnapshot()
    }

    private suspend fun executeRemoteLogoutAllCommand(settings: WatchdogSettings) {
        launchAllJob?.cancel()
        launchAllJob = null
        WatchdogRuntimeHub.setLaunchingAll(false)
        val accounts = repository.accountsFlow.first()
        var loggedOut = 0
        for (acc in accounts) {
            val pkg = acc.packageName
            val entryIdToRelease = acc.activeVaultEntryId
            RootHelper.forceStopAndClearCookie(applicationContext, pkg)
            CookieValidator.invalidate(pkg)
            lastCookieLogKey.remove(pkg)
            lastCookieCheckMs.remove(pkg)
            lastCookieCheckResult.remove(pkg)
            lastInvalidTargetCategory.remove(pkg)
            forcedDisconnectPackages.remove(pkg)
            processFirstSeenMs.remove(pkg)
            repository.updateActiveVaultBinding(pkg, "", "")
            WatchdogRuntimeHub.clearRuntimeAfterLogout(pkg)
            if (entryIdToRelease.isNotBlank()) {
                syncVaultEntryCategory(
                    entryId = entryIdToRelease,
                    newCategory = VaultCategory.READY,
                    settings = settings,
                    assignedPackage = "",
                    clearAssignedDevice = true
                )
                lastSyncedFarmingIds.remove(entryIdToRelease)
            }
            loggedOut++
        }
        WatchdogRuntimeHub.addLog("REMOTE", "ได้รับคำสั่งออกจากระบบทั้งหมดจากเครื่องหลัก (คืนจอว่าง $loggedOut จอ)")
        pushWorkerSnapshotIfNeeded(settings, force = true)
        pushOverlayRowsSnapshot()
    }

    private suspend fun syncVaultEntryCategory(
        entryId: String,
        newCategory: VaultCategory,
        settings: WatchdogSettings,
        assignedDevice: String = settings.deviceName.ifBlank { "Cloud-01" },
        assignedPackage: String = "",
        placeId: String = "",
        clearAssignedDevice: Boolean = false
    ) {
        if (newCategory == VaultCategory.FARMING && lastSyncedFarmingIds.contains(entryId)) return
        val now = System.currentTimeMillis()
        var updatedEntry: VaultAccountEntry? = null
        repository.updateVaultEntries { list ->
            list.map { item ->
                if (item.id == entryId) {
                    val next = item.copy(
                        category = newCategory,
                        assignedDevice = if (clearAssignedDevice) "" else assignedDevice,
                        assignedPackage = assignedPackage,
                        placeId = placeId.ifBlank { item.placeId },
                        updatedAtMs = now
                    )
                    updatedEntry = next
                    next
                } else item
            }
        }
        val currentList = repository.vaultEntriesFlow.first()
        WatchdogRuntimeHub.setVaultEntries(currentList)
        val entryToPush = updatedEntry
        if (entryToPush != null && settings.isSyncConfigured) {
            FirebaseVaultClient.upsertAccount(settings.firebaseDbUrl, settings.syncPasscode, entryToPush)
                .onSuccess {
                    if (newCategory == VaultCategory.FARMING) lastSyncedFarmingIds.add(entryId)
                    else lastSyncedFarmingIds.remove(entryId)
                }
        }
    }

    /**
     * Launches ALL enabled clones sequentially, reserving grid slots for screen 2, screen 3, etc.
     * from the very first launch, then runs a final tiling pass to lock every window in place.
     */
    private fun triggerLaunchAll(selectedPackages: List<String>? = null) {
        if (launchAllJob?.isActive == true) {
            WatchdogRuntimeHub.addLog("SYSTEM", "กำลังเปิดทุกจออยู่แล้ว กรุณารอสักครู่")
            return
        }
        launchAllJob = serviceScope.launch {
            WatchdogRuntimeHub.setLaunchingAll(true)
            try {
                val settings = repository.settingsFlow.first()
                val allEnabled = repository.accountsFlow.first().filter { it.enabled }
                val enabled = if (!selectedPackages.isNullOrEmpty()) {
                    val allowed = selectedPackages.toSet()
                    allEnabled.filter { allowed.contains(it.packageName) }
                } else {
                    allEnabled
                }
                if (enabled.isEmpty()) {
                    WatchdogRuntimeHub.addLog("SYSTEM", "ยังไม่มีตัวโคลนที่เลือกไว้สำหรับเปิด", isError = true)
                    return@launch
                }

                val rooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                    WatchdogRuntimeHub.setRooted(it)
                }

                if (rooted && !clipboardAppOpAttempted) {
                    clipboardAppOpAttempted = true
                    DeltaKeyHelper.grantBackgroundClipboardPermission(applicationContext.packageName)
                }

                val enabledPkgs = enabled.map { it.packageName }
                if (rooted && settings.autoTileWindows) {
                    RootHelper.disableFreeformWindowSupport()
                    RootHelper.clearStuckFreeformTasks(enabledPkgs, removeStacks = true)
                    if (RootHelper.lockLandscapeOnce()) {
                        landscapeLockedByWatchdog = true
                    }
                    delay(700L)
                }

                // Compute FULL landscape grid up front (RoyXer XML method, no Freeform)
                var gridBounds = if (settings.autoTileWindows) {
                    RootHelper.computeGridBounds(
                        applicationContext,
                        enabled.size,
                        forceLandscape = true
                    )
                } else emptyList()

                WatchdogRuntimeHub.addLog(
                    "START",
                    "เริ่มเปิดที่เลือก ${enabled.size} จอ (จัดพิกัดหน้าต่าง • หน่วง ${settings.launchDelaySec} วิ)"
                )

                // Single clean launch pass per clone (avoids unnecessary second restart)
                enabled.forEachIndexed { index, account ->
                    val slotBounds = gridBounds.getOrNull(index)
                    launchCloneSafe(
                        account = account,
                        isAutoRejoin = false,
                        settings = settings,
                        freeformBounds = slotBounds,
                        rooted = rooted
                    )
                    pushOverlayRowsSnapshot()

                    if (index < enabled.lastIndex) {
                        delay(settings.launchDelaySec * 1000L)
                    }
                }
                pushOverlayRowsSnapshot()
            } finally {
                WatchdogRuntimeHub.setLaunchingAll(false)
            }
        }
    }

    private fun triggerRejoinOne(packageName: String, isAutoRejoin: Boolean) {
        serviceScope.launch {
            val settings = repository.settingsFlow.first()
            val accounts = repository.accountsFlow.first().filter { it.enabled }
            val index = accounts.indexOfFirst { it.packageName == packageName }
            val target = accounts.firstOrNull { it.packageName == packageName }
                ?: CloneAccount(packageName = packageName)
            val rooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                WatchdogRuntimeHub.setRooted(it)
            }
            val bounds = if (settings.autoTileWindows && index >= 0) {
                RootHelper.computeGridBounds(
                    applicationContext,
                    accounts.size,
                    forceLandscape = true
                ).getOrNull(index)
            } else null

            launchCloneSafe(
                account = target,
                isAutoRejoin = isAutoRejoin,
                settings = settings,
                freeformBounds = bounds,
                rooted = rooted
            )
            pushOverlayRowsSnapshot()
        }
    }

    private suspend fun performTileWindows() {
        val settings = repository.settingsFlow.first()
        val enabled = repository.accountsFlow.first().filter { it.enabled }
        val result = RootHelper.tileCloneWindows(
            applicationContext,
            enabled.map { it.packageName }
        )
        WatchdogRuntimeHub.addLog("TILE", result.message, isError = !result.success)
    }

    private suspend fun launchCloneSafe(
        account: CloneAccount,
        isAutoRejoin: Boolean,
        settings: WatchdogSettings,
        freeformBounds: Rect?,
        rooted: Boolean,
        bypassCooldown: Boolean = false
    ): Boolean {
        val pkg = account.packageName
        val nowMs = System.currentTimeMillis()
        if (isAutoRejoin && !bypassCooldown) {
            val lastAttempt = lastLaunchAttemptMs[pkg] ?: 0L
            if (nowMs - lastAttempt < autoRejoinCooldownMs) {
                return false
            }
        }
        if (!activeRejoinPackages.add(pkg)) {
            return false
        }
        lastLaunchAttemptMs[pkg] = nowMs
        try {
            val shouldTile = rooted && settings.autoTileWindows && freeformBounds != null
            val appliedFloatingXml = if (shouldTile && freeformBounds != null) {
                RootHelper.applyAppClonerFloatingBounds(
                    context = applicationContext,
                    packageName = pkg,
                    bounds = freeformBounds,
                    stopFirst = true
                ).onSuccess { xmlPath ->
                    WatchdogRuntimeHub.addLog(
                        pkg,
                        "จัดพิกัด [${freeformBounds.left},${freeformBounds.top},${freeformBounds.right},${freeformBounds.bottom}] -> ${xmlPath.substringAfterLast('/')}"
                    )
                }.onFailure { err ->
                    WatchdogRuntimeHub.addLog(
                        pkg,
                        "จัดพิกัด App Cloner ไม่สำเร็จ: ${err.message}",
                        isError = true
                    )
                }.isSuccess
            } else false

            if (!appliedFloatingXml && rooted && (settings.autoTileWindows || isAutoRejoin)) {
                RootHelper.forceStopPackage(pkg)
                delay(250L)
            }

            if (rooted && (settings.autoLowGraphics || settings.autoMuteAudio)) {
                RootHelper.applyRobloxLowGraphicsAndMute(
                    packageName = pkg,
                    lowGraphics = settings.autoLowGraphics,
                    muteAudio = settings.autoMuteAudio
                )
            }

            forcedDisconnectPackages.remove(pkg)
            WatchdogRuntimeHub.markLaunched(pkg, isAutoRejoin = isAutoRejoin)
            pushWorkerSnapshotIfNeeded(settings)
            // Always launch cleanly without Android Freeform (--windowingMode 5) so App Cloner manages its floating frame
            val result = RobloxLauncher.launchClone(
                context = applicationContext,
                account = account,
                freeformBounds = null,
                useRootFreeform = false
            )
            result.onSuccess { msg ->
                WatchdogRuntimeHub.addLog(pkg, msg, isError = false)
                if (rooted && settings.autoTileWindows) {
                    delay(600L)
                    RootHelper.clearStuckFreeformTasks(listOf(pkg))
                }
            }.onFailure { err ->
                WatchdogRuntimeHub.addLog(
                    pkg,
                    "เปิดแอปไม่สำเร็จ: ${err.message}",
                    isError = true
                )
            }
            return true
        } finally {
            activeRejoinPackages.remove(pkg)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, WatchdogForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rejoin)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "ปิด & กลับแอป", stopPending)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onDestroy() {
        runCatching { clipboardManager?.removePrimaryClipChangedListener(primaryClipListener) }
        stopWatchdogLoop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
