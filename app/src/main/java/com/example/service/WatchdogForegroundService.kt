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
    private val lastSyncedFarmingIds = mutableSetOf<String>()
    private val lastCookieLogKey = mutableMapOf<String, String>()
    private val lastCookieCheckMs = mutableMapOf<String, Long>()
    private val lastCookieCheckResult = mutableMapOf<String, CloneStatus>()
    private val lastInvalidTargetCategory = mutableMapOf<String, VaultCategory>()
    private val processFirstSeenMs = mutableMapOf<String, Long>()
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
    private var appliedScalePercent = 100
    private var cacheClearedForOpt = false
    private var bgAppsKilledForOpt = false
    private var lastDropCachesMs = 0L
    private val dropCachesIntervalMs = 5 * 60_000L
    private var lastTrimMemMs = 0L
    private val trimMemIntervalMs = 2 * 60_000L
    private var activeLaunchPackages: Set<String>? = null
    private val lastKeyRequestPushMs = mutableMapOf<String, Long>()
    private val keyRequestThrottleMs = 60_000L
    private var clipboardAppOpAttempted = false
    private var lastAutoCapturedUrl = ""
    private var lastListenerPushedUrl = ""
    private var lastPushedWorkerSig = ""
    private var lastWorkerPushMs = 0L
    private var workerConfigPulledOnStart = false
    private var awaitingCookieDelivery = false
    private val workerPushMutex = Mutex()
    private val workerKeepaliveMs = 4 * 60_000L
    private var clipboardManager: ClipboardManager? = null
    private val primaryClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        handleClipboardChangedForKeyLink()
    }

    override fun onCreate() {
        super.onCreate()
        repository = AppPreferencesRepository(applicationContext)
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
                    val accounts = repository.accountsFlow.first()
                    val enabled = accounts.filter { it.enabled }
                    val targetPkg = WatchdogRuntimeHub.resolveTargetPackage(payload, enabled)
                    if (targetPkg == null) {
                        WatchdogRuntimeHub.addLog(
                            "HEARTBEAT",
                            "ได้รับสัญญาณจาก ${payload.username.ifBlank { "ไม่ระบุชื่อ" }} แต่จับคู่จอโคลนไม่ได้ (pkg=${payload.packageName.ifBlank { "-" }}, place=${payload.placeId.ifBlank { "-" }})",
                            isError = true
                        )
                        return@launch
                    }
                    val prevStatus = WatchdogRuntimeHub.runtimeStates.value[targetPkg]?.status
                    WatchdogRuntimeHub.recordHeartbeat(targetPkg, payload)
                    lastCookieLogKey.remove(targetPkg)
                    if (prevStatus != CloneStatus.IN_GAME) {
                        WatchdogRuntimeHub.addLog(
                            targetPkg,
                            "รับสัญญาณ Heartbeat สำเร็จ (${payload.username.ifBlank { targetPkg }} • เข้าเกมแล้ว)"
                        )
                    }
                    repository.updateKnownUsername(targetPkg, payload.username, payload.userId)
                    val acc = enabled.firstOrNull { it.packageName == targetPkg }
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

    private fun startOverlayTicker() {
        if (overlayTickerJob?.isActive == true) return
        overlayTickerJob = serviceScope.launch {
            while (isActive) {
                val slowStats = runCatching { repository.settingsFlow.first().optSlowOverlayStats }.getOrDefault(true)
                if (WatchdogRuntimeHub.isOverlayShowing.value) {
                    pushOverlayRowsSnapshot()
                }
                delay(if (slowStats) 3_000L else 1_000L)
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
        WatchdogRuntimeHub.setWatchdogRunning(true)
        WatchdogRuntimeHub.addLog("WATCHDOG", "เริ่มเฝ้าดูตัวโคลนอัตโนมัติ")

        watchdogJob = serviceScope.launch {
            // Prepare permissions and tile already-open clones automatically on Start
            val initialSettings = repository.settingsFlow.first()
            val initialRooted = WatchdogRuntimeHub.isRooted.value ?: RootHelper.isRooted().also {
                WatchdogRuntimeHub.setRooted(it)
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

            while (isActive) {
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
                if (rooted && settings.optKillBackgroundApps && !bgAppsKilledForOpt) {
                    val ok = RootHelper.killBackgroundAndDropCaches()
                    bgAppsKilledForOpt = true
                    lastDropCachesMs = nowMs
                    WatchdogRuntimeHub.addLog(
                        "OPT",
                        if (ok) "ปิดแอปเบื้องหลังและล้างแคช Linux แล้ว (am kill-all + drop_caches)"
                        else "ส่งคำสั่งปิดแอปเบื้องหลังแล้ว (บางคำสั่งถูกระบบข้าม)",
                        isError = !ok
                    )
                } else if (rooted && settings.optKillBackgroundApps && (nowMs - lastDropCachesMs >= dropCachesIntervalMs)) {
                    lastDropCachesMs = nowMs
                    if (RootHelper.dropLinuxCaches()) {
                        WatchdogRuntimeHub.addLog("OPT", "ล้างแคช Linux ตามรอบแล้ว (drop_caches ทุก 5 นาที)")
                    }
                } else if (!settings.optKillBackgroundApps) {
                    bgAppsKilledForOpt = false
                    lastDropCachesMs = 0L
                }

                if (rooted && settings.optTrimCloneMemory && (nowMs - lastTrimMemMs >= trimMemIntervalMs)) {
                    val trimmed = RootHelper.trimCloneMemory(accounts.map { it.packageName })
                    lastTrimMemMs = nowMs
                    if (trimmed > 0) {
                        WatchdogRuntimeHub.addLog("OPT", "สะกิดคืนแรมตัวโคลนแล้ว ($trimmed จอ • RUNNING_CRITICAL)")
                    }
                }

                if (rooted && settings.optDisableAnimations && !animTweaksApplied) {
                    RootHelper.applySystemTweaks(disableAnimations = true, scaleDisplay = false)
                    animTweaksApplied = true
                    WatchdogRuntimeHub.addLog("OPT", "ปิดอนิเมชันระบบ Android แล้ว")
                } else if (rooted && !settings.optDisableAnimations && animTweaksApplied) {
                    RootHelper.restoreAnimations()
                    animTweaksApplied = false
                    WatchdogRuntimeHub.addLog("OPT", "คืนค่าอนิเมชันระบบ Android เดิมแล้ว")
                }

                if (rooted && settings.optScaleDisplay && settings.optScaleDisplayPercent < 100 && (!displayTweaksApplied || appliedScalePercent != settings.optScaleDisplayPercent)) {
                    val pct = settings.optScaleDisplayPercent.coerceIn(30, 100)
                    RootHelper.applySystemTweaks(disableAnimations = false, scaleDisplay = true, scalePercent = pct)
                    displayTweaksApplied = true
                    appliedScalePercent = pct
                    WatchdogRuntimeHub.addLog("OPT", "ลดความละเอียดหน้าจอลง ~${pct}% แล้ว")
                } else if (rooted && (!settings.optScaleDisplay || settings.optScaleDisplayPercent >= 100) && displayTweaksApplied) {
                    RootHelper.restoreDisplaySize()
                    displayTweaksApplied = false
                    appliedScalePercent = 100
                    WatchdogRuntimeHub.addLog("OPT", "คืนค่าขนาดหน้าจอเดิมแล้ว (100%)")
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
                        forceLandscape = true,
                        compact = settings.optCompactWindows
                    )
                } else {
                    emptyList()
                }

                var onlineCount = 0
                var keyCount = 0
                var initialStatePopulated = false
                accounts.forEachIndexed { idx, account ->
                    val prevStatus = WatchdogRuntimeHub.runtimeStates.value[account.packageName]?.status
                    val status = evaluateAccountStatus(account, settings, rooted)
                    if (prevStatus == null) {
                        initialStatePopulated = true
                    }
                    when (status) {
                        CloneStatus.IN_GAME -> onlineCount++
                        CloneStatus.KEY_REQUIRED -> {
                            keyCount++
                            // Never swap cookie or restart when Executor Key is awaited
                            if (rooted) {
                                if (settings.isSyncConfigured) {
                                    maybePushKeyRequest(account, settings)
                                } else if (WatchdogRuntimeHub.getSentKeyLink(account.packageName).isBlank()) {
                                    val autoLink = tryAutoCaptureKeyLink()
                                    if (autoLink.isNotBlank() && autoLink != lastAutoCapturedUrl) {
                                        lastAutoCapturedUrl = autoLink
                                        WatchdogRuntimeHub.recordSentKeyLink(account.packageName, autoLink)
                                        WatchdogRuntimeHub.addLog(
                                            account.packageName,
                                            "ดักจับลิงก์รับคีย์อัตโนมัติพร้อมคัดลอกแล้ว"
                                        )
                                    }
                                }
                            }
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
                                WatchdogRuntimeHub.addLog(
                                    account.packageName,
                                    "หลุดจากเกม -> กำลัง Rejoin จอที่ ${idx + 1}/${accounts.size}"
                                )
                                launchCloneSafe(
                                    account = account,
                                    isAutoRejoin = true,
                                    settings = settings,
                                    freeformBounds = gridBounds.getOrNull(idx),
                                    rooted = rooted
                                )
                                delay(settings.launchDelaySec * 1000L)
                            }
                        }
                        CloneStatus.WAITING -> Unit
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
        bgAppsKilledForOpt = false
        lastDropCachesMs = 0L
        lastTrimMemMs = 0L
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
        WatchdogRuntimeHub.setLaunchingAll(false)
        overlayWindow.hide()
        WatchdogRuntimeHub.setOverlayShowing(false)
        httpServer.stop()
        WatchdogRuntimeHub.setServerRunning(false)
    }

    private suspend fun evaluateAccountStatus(
        account: CloneAccount,
        settings: WatchdogSettings,
        rooted: Boolean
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
            CheckMethod.PROCESS -> if (rooted) RootHelper.isProcessRunning(account.packageName) else false
            CheckMethod.HYBRID -> if (rooted) RootHelper.isProcessRunning(account.packageName) else hbFresh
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

        val resolvedStatus = when {
            hbFresh -> CloneStatus.IN_GAME
            hasCapturedKeyLink && procRunning -> CloneStatus.KEY_REQUIRED
            else -> when (settings.checkMethod) {
                CheckMethod.HEARTBEAT -> when {
                    inGracePeriod && !needImmediateMissingCookieCheck -> CloneStatus.WAITING
                    rooted && RootHelper.isProcessRunning(pkg) ->
                        classifyStalledClone(account, launchedPastTimeout, fallbackWhenHealthy = CloneStatus.WAITING)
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
                            classifyStalledClone(account, launchedPastTimeout, fallbackWhenHealthy = CloneStatus.WAITING)
                        } else {
                            CloneStatus.WAITING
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

        // Pull next READY entry (sync from Firebase first when configured)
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

        val nextReady = availableEntries.firstOrNull { it.category == VaultCategory.READY }
        if (nextReady == null) {
            repository.updateActiveVaultBinding(pkg, "", "")
            WatchdogRuntimeHub.addLog(pkg, "ไม่มีคุกกี้ในช่องพร้อมใช้งานสำหรับสลับอัตโนมัติ", isError = true)
            return
        }

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, pkg, nextReady.cookie)
        if (!injectRes.success) {
            WatchdogRuntimeHub.addLog(pkg, "สลับคุกกี้ไม่สำเร็จ: ${injectRes.message}", isError = true)
            return
        }
        CookieValidator.invalidate(pkg)
        lastCookieLogKey.remove(pkg)
        lastCookieCheckMs.remove(pkg)
        lastCookieCheckResult.remove(pkg)
        lastInvalidTargetCategory.remove(pkg)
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
            rooted = true
        )
    }

    private fun startWorkerSyncLoop() {
        if (workerSyncJob?.isActive == true) return
        workerSyncJob = serviceScope.launch {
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
            while (isActive) {
                val settings = repository.settingsFlow.first()
                if (settings.deviceMode == DeviceMode.WORKER && settings.isSyncConfigured) {
                    runWorkerSyncTick(settings)
                }
                delay(10_000L)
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
                            optCompactWindows = remoteCfg.optCompactWindows,
                            optClearCache = remoteCfg.optClearCache,
                            optDisableAnimations = remoteCfg.optDisableAnimations,
                            optScaleDisplay = remoteCfg.optScaleDisplay,
                            optScaleDisplayPercent = remoteCfg.optScaleDisplayPercent.coerceIn(30, 100),
                            optLightWatchdog = remoteCfg.optLightWatchdog,
                            optStripTexturesAndClothing = remoteCfg.optStripTexturesAndClothing,
                            optStripWorldLighting = remoteCfg.optStripWorldLighting,
                            optKillBackgroundApps = remoteCfg.optKillBackgroundApps,
                            optTrimCloneMemory = remoteCfg.optTrimCloneMemory,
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
                    applyDeliveredEntryToFreeSlot(entry, settings, deviceName)
                    FirebaseVaultClient.deleteDelivery(settings.firebaseDbUrl, settings.syncPasscode, deviceId, entry.id)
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
        if (url == lastListenerPushedUrl) return

        serviceScope.launch {
            val settings = repository.settingsFlow.first()
            val accounts = repository.accountsFlow.first().filter { it.enabled }
            if (accounts.isEmpty()) return@launch
            val runtimeMap = WatchdogRuntimeHub.runtimeStates.value

            val targetAcc = accounts.firstOrNull { acc ->
                runtimeMap[acc.packageName]?.status == CloneStatus.KEY_REQUIRED &&
                    WatchdogRuntimeHub.getSentKeyLink(acc.packageName) != url
            } ?: accounts.firstOrNull { acc ->
                runtimeMap[acc.packageName]?.status == CloneStatus.KEY_REQUIRED
            } ?: accounts
                .filter { runtimeMap[it.packageName]?.status == CloneStatus.WAITING }
                .maxByOrNull { runtimeMap[it.packageName]?.lastLaunchMs ?: 0L }
                ?: accounts.firstOrNull {
                    runtimeMap[it.packageName]?.status != CloneStatus.IN_GAME
                }
                ?: return@launch

            lastListenerPushedUrl = url
            lastAutoCapturedUrl = url
            WatchdogRuntimeHub.recordSentKeyLink(targetAcc.packageName, url)
            val currentTargetRuntime = runtimeMap[targetAcc.packageName]
            if (currentTargetRuntime?.status != CloneStatus.IN_GAME) {
                WatchdogRuntimeHub.updateRuntimeState(
                    targetAcc.packageName,
                    CloneStatus.KEY_REQUIRED,
                    currentTargetRuntime?.processRunning ?: true
                )
            }
            if (settings.isSyncConfigured) {
                maybePushKeyRequest(targetAcc, settings, forcedLink = url)
            } else {
                WatchdogRuntimeHub.addLog(
                    targetAcc.packageName,
                    "ดักจับลิงก์รับคีย์อัตโนมัติพร้อมคัดลอกแล้ว"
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

    private suspend fun maybePushKeyRequest(
        account: CloneAccount,
        settings: WatchdogSettings,
        forcedLink: String = ""
    ) {
        val pkg = account.packageName
        val now = System.currentTimeMillis()
        val prevSavedLink = WatchdogRuntimeHub.getSentKeyLink(pkg)
        var savedLink = prevSavedLink
        var capturedFreshLink = false

        val candidateLink = forcedLink.ifBlank { tryAutoCaptureKeyLink() }
        if (candidateLink.isNotBlank() && (forcedLink.isNotBlank() || candidateLink != prevSavedLink)) {
            lastAutoCapturedUrl = candidateLink
            savedLink = candidateLink
            WatchdogRuntimeHub.recordSentKeyLink(pkg, candidateLink)
            capturedFreshLink = true
        }

        // Only send key requests to Master once we actually have a captured link
        if (savedLink.isBlank()) return

        val lastPush = lastKeyRequestPushMs[pkg] ?: 0L
        if (!capturedFreshLink && (now - lastPush) < keyRequestThrottleMs) return

        val deviceId = repository.ensureDeviceId()
        val deviceName = settings.deviceName.ifBlank { "Cloud-01" }
        val keyInfo = DeltaKeyHelper.inspectDeltaKey(pkg)
        val reqId = FirebaseVaultClient.buildKeyRequestId(deviceId, pkg)
        val rt = WatchdogRuntimeHub.runtimeStates.value[pkg]
        val displayLabel = rt?.onlineUsername?.ifBlank { null }
            ?: account.robloxUsername.ifBlank { account.displayLabel }

        val req = KeyRequest(
            id = reqId,
            deviceId = deviceId,
            deviceName = deviceName,
            packageName = pkg,
            displayLabel = displayLabel,
            keyLink = savedLink,
            keyFilePath = keyInfo?.path.orEmpty(),
            keyStatus = KeyRequest.STATUS_LINK_READY,
            updatedAtMs = now
        )
        FirebaseVaultClient.pushKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, req)
            .onSuccess {
                lastKeyRequestPushMs[pkg] = now
                val pathNote = keyInfo?.path?.substringAfter("/files/")?.takeIf { it.isNotBlank() }
                    ?: if (keyInfo != null) "license / delta_key" else "ยังไม่พบไฟล์คีย์"
                WatchdogRuntimeHub.addLog(
                    pkg,
                    "ดักจับลิงก์รับคีย์อัตโนมัติและส่งไปยัง Master แล้ว ($pathNote)"
                )
            }
    }

    private suspend fun clearPendingKeyRequestIfNeeded(pkg: String, settings: WatchdogSettings) {
        val prevLink = WatchdogRuntimeHub.getSentKeyLink(pkg)
        val hadPending = lastKeyRequestPushMs.remove(pkg) != null || prevLink.isNotBlank()
        if (prevLink.isNotBlank() && prevLink == lastAutoCapturedUrl) {
            lastAutoCapturedUrl = ""
        }
        WatchdogRuntimeHub.clearSentKeyLink(pkg)
        if (!hadPending || !settings.isSyncConfigured) return
        val deviceId = repository.ensureDeviceId()
        val reqId = FirebaseVaultClient.buildKeyRequestId(deviceId, pkg)
        FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, reqId)
    }

    private suspend fun consumePendingKeyReplies(settings: WatchdogSettings, deviceId: String) {
        val replies = FirebaseVaultClient.fetchKeyRepliesForDevice(
            baseUrl = settings.firebaseDbUrl,
            passcode = settings.syncPasscode,
            deviceId = deviceId
        ).getOrDefault(emptyList())
        if (replies.isEmpty()) return

        for (reply in replies) {
            val writeRes = DeltaKeyHelper.writeDeltaKey(
                packageName = reply.packageName,
                keyValue = reply.keyValue,
                preferredPath = reply.targetPath
            )
            // Always clean up transient reply node so it never loops repeatedly
            FirebaseVaultClient.deleteKeyReply(
                settings.firebaseDbUrl,
                settings.syncPasscode,
                deviceId,
                reply.packageName
            )
            val reqId = FirebaseVaultClient.buildKeyRequestId(deviceId, reply.packageName)
            FirebaseVaultClient.deleteKeyRequest(settings.firebaseDbUrl, settings.syncPasscode, reqId)
            val prevLink = WatchdogRuntimeHub.getSentKeyLink(reply.packageName)
            if (prevLink.isNotBlank() && prevLink == lastAutoCapturedUrl) {
                lastAutoCapturedUrl = ""
            }
            lastKeyRequestPushMs.remove(reply.packageName)
            WatchdogRuntimeHub.clearSentKeyLink(reply.packageName)
            lastCookieLogKey.remove(reply.packageName)
            CookieValidator.invalidate(reply.packageName)

            writeRes.onSuccess { writtenPath ->
                val shortPath = writtenPath.substringAfter("/files/", missingDelimiterValue = writtenPath)
                WatchdogRuntimeHub.addLog(
                    reply.packageName,
                    "รับคีย์จาก Master และเขียนลง $shortPath สำเร็จ -> เปิดจอใหม่"
                )
                triggerRejoinOne(reply.packageName, isAutoRejoin = false)
            }.onFailure { err ->
                WatchdogRuntimeHub.addLog(
                    reply.packageName,
                    "ใส่คีย์จาก Master ไม่สำเร็จ: ${err.message}",
                    isError = true
                )
            }
        }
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
        var entry = deliveries.firstOrNull { it.id == cmd.entryId }
        if (entry != null) {
            FirebaseVaultClient.deleteDelivery(settings.firebaseDbUrl, settings.syncPasscode, deviceId, entry.id)
        } else {
            val remoteEntries = FirebaseVaultClient.fetchAllAccounts(settings.firebaseDbUrl, settings.syncPasscode)
                .getOrNull()
                ?.also {
                    repository.replaceVaultEntries(it)
                    WatchdogRuntimeHub.setVaultEntries(it)
                }
                ?: repository.vaultEntriesFlow.first()
            entry = remoteEntries.firstOrNull { it.id == cmd.entryId }
        }
        if (entry == null) {
            WatchdogRuntimeHub.addLog("REMOTE", "ไม่พบคุกกี้ที่สั่ง Deploy (${cmd.entryId})", isError = true)
            return
        }

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, targetAcc.packageName, entry.cookie)
        if (!injectRes.success) {
            WatchdogRuntimeHub.addLog("REMOTE", "Inject ล้มเหลว: ${injectRes.message}", isError = true)
            return
        }
        CookieValidator.invalidate(targetAcc.packageName)
        lastCookieLogKey.remove(targetAcc.packageName)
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
            forceLandscape = true,
            compact = settings.optCompactWindows
        ).getOrNull(idx)
        WatchdogRuntimeHub.addLog("REMOTE", "Deploy ${entry.displayName()} -> ${targetAcc.displayLabel}")
        launchCloneSafe(
            account = updatedAcc,
            isAutoRejoin = false,
            settings = settings,
            freeformBounds = bounds,
            rooted = true
        )
    }

    private suspend fun applyDeliveredEntryToFreeSlot(
        entry: VaultAccountEntry,
        settings: WatchdogSettings,
        deviceName: String
    ) {
        val enabled = repository.accountsFlow.first().filter { it.enabled }
        val runtimeMap = WatchdogRuntimeHub.runtimeStates.value
        val targetAcc = enabled.firstOrNull { acc ->
            val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
            st != CloneStatus.IN_GAME && st != CloneStatus.WAITING && st != CloneStatus.KEY_REQUIRED &&
                acc.activeVaultEntryId.isBlank()
        } ?: enabled.firstOrNull { acc ->
            val st = runtimeMap[acc.packageName]?.status ?: CloneStatus.DISCONNECTED
            st == CloneStatus.DISCONNECTED || st == CloneStatus.NEED_VERIFY
        } ?: return

        val injectRes = RootHelper.injectRobloSecurityCookie(applicationContext, targetAcc.packageName, entry.cookie)
        if (!injectRes.success) {
            WatchdogRuntimeHub.addLog("DELIVERY", "ใส่คุกกี้ ${entry.displayName()} ไม่สำเร็จ: ${injectRes.message}", isError = true)
            return
        }
        CookieValidator.invalidate(targetAcc.packageName)
        lastCookieLogKey.remove(targetAcc.packageName)
        lastCookieCheckMs.remove(targetAcc.packageName)
        lastCookieCheckResult.remove(targetAcc.packageName)
        lastInvalidTargetCategory.remove(targetAcc.packageName)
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
            forceLandscape = true,
            compact = settings.optCompactWindows
        ).getOrNull(idx)
        WatchdogRuntimeHub.addLog("DELIVERY", "รับคุกกี้ ${entry.displayName()} -> ${targetAcc.displayLabel} (ลบคิวชั่วคราวแล้ว)")
        launchCloneSafe(
            account = updatedAcc,
            isAutoRejoin = false,
            settings = settings,
            freeformBounds = bounds,
            rooted = true
        )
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
                        forceLandscape = true,
                        compact = settings.optCompactWindows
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
                    forceLandscape = true,
                    compact = settings.optCompactWindows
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
            enabled.map { it.packageName },
            compact = settings.optCompactWindows
        )
        WatchdogRuntimeHub.addLog("TILE", result.message, isError = !result.success)
    }

    private suspend fun launchCloneSafe(
        account: CloneAccount,
        isAutoRejoin: Boolean,
        settings: WatchdogSettings,
        freeformBounds: Rect?,
        rooted: Boolean
    ): Boolean {
        val shouldTile = rooted && settings.autoTileWindows && freeformBounds != null
        val appliedFloatingXml = if (shouldTile && freeformBounds != null) {
            RootHelper.applyAppClonerFloatingBounds(
                context = applicationContext,
                packageName = account.packageName,
                bounds = freeformBounds,
                stopFirst = true
            ).onSuccess { xmlPath ->
                WatchdogRuntimeHub.addLog(
                    account.packageName,
                    "จัดพิกัด [${freeformBounds.left},${freeformBounds.top},${freeformBounds.right},${freeformBounds.bottom}] -> ${xmlPath.substringAfterLast('/')}"
                )
            }.onFailure { err ->
                WatchdogRuntimeHub.addLog(
                    account.packageName,
                    "จัดพิกัด App Cloner ไม่สำเร็จ: ${err.message}",
                    isError = true
                )
            }.isSuccess
        } else false

        if (!appliedFloatingXml && rooted && settings.autoTileWindows && !isAutoRejoin) {
            RootHelper.forceStopPackage(account.packageName)
            delay(250L)
        }

        if (rooted && (settings.autoLowGraphics || settings.autoMuteAudio)) {
            RootHelper.applyRobloxLowGraphicsAndMute(
                packageName = account.packageName,
                lowGraphics = settings.autoLowGraphics,
                muteAudio = settings.autoMuteAudio
            )
        }

        WatchdogRuntimeHub.markLaunched(account.packageName, isAutoRejoin = isAutoRejoin)
        pushWorkerSnapshotIfNeeded(settings)
        // Always launch cleanly without Android Freeform (--windowingMode 5) so App Cloner manages its floating frame
        val result = RobloxLauncher.launchClone(
            context = applicationContext,
            account = account,
            freeformBounds = null,
            useRootFreeform = false
        )
        result.onSuccess { msg ->
            WatchdogRuntimeHub.addLog(account.packageName, msg, isError = false)
            if (rooted && settings.autoTileWindows) {
                delay(600L)
                RootHelper.clearStuckFreeformTasks(listOf(account.packageName))
            }
        }.onFailure { err ->
            WatchdogRuntimeHub.addLog(
                account.packageName,
                "เปิดแอปไม่สำเร็จ: ${err.message}",
                isError = true
            )
        }
        return appliedFloatingXml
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
