package com.example.ui.components

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import com.example.data.CloneAccount
import com.example.data.CloneResourceMetrics
import com.example.system.RootHelper
import com.example.system.VirtualDisplayManager
import com.example.ui.theme.BgObsidian
import com.example.ui.theme.CaramelDeep
import com.example.ui.theme.CaramelLight
import com.example.ui.theme.CrimsonContainer
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.OnAccentDark
import com.example.ui.theme.SurfaceSlate
import com.example.ui.theme.SurfaceSlateHigh
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WaffleBorder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun VirtualScreenViewerDialog(
    account: CloneAccount,
    displayTitle: String,
    virtualDisplayId: Int?,
    allVirtualDisplayPackages: List<String> = emptyList(),
    fallbackThumbnail: Bitmap?,
    metrics: CloneResourceMetrics?,
    onFetchFrame: suspend (String) -> Bitmap?,
    onTap: (Float, Float) -> Unit,
    onSwipe: (Float, Float, Float, Float) -> Unit,
    onSendKey: (Int) -> Unit,
    onSendText: (String) -> Unit,
    onBringToMainScreen: () -> Unit,
    onStop: () -> Unit,
    onRejoin: () -> Unit,
    onDismiss: () -> Unit
) {
    var liveBitmap by remember(account.packageName) { mutableStateOf(fallbackThumbnail) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var lastTapOffset by remember { mutableStateOf<Offset?>(null) }
    var lastTapNormalized by remember(account.packageName) { mutableStateOf<Pair<Float, Float>?>(null) }
    var showTextBar by remember(account.packageName) { mutableStateOf(true) }
    var textInput by remember(account.packageName) { mutableStateOf("") }
    var sendStatus by remember(account.packageName) { mutableStateOf<String?>(null) }
    var lastSentText by remember(account.packageName) { mutableStateOf<String?>(null) }
    var pendingAutoPasteText by remember(account.packageName) { mutableStateOf<String?>(null) }
    var isTextFieldFocused by remember(account.packageName) { mutableStateOf(false) }
    var blockCloneKeyboard by remember(account.packageName) { mutableStateOf(true) }
    var preferDirectSurface by remember(account.packageName) { mutableStateOf(true) }
    var directSurfaceActive by remember(account.packageName) { mutableStateOf(false) }
    var directSurfaceFailed by remember(account.packageName) { mutableStateOf(false) }
    var directSurfaceSize by remember(account.packageName) {
        mutableStateOf(VirtualDisplayManager.DEFAULT_WIDTH to VirtualDisplayManager.DEFAULT_HEIGHT)
    }
    var directSurfaceCrop by remember(account.packageName) { mutableStateOf<IntArray?>(null) }
    var autoDetectedCrop by remember(account.packageName) { mutableStateOf<IntArray?>(null) }
    var autoCropLocked by remember(account.packageName) { mutableStateOf(false) }
    var autoCropAttempts by remember(account.packageName) { mutableStateOf(0) }
    var autoCropTimedOut by remember(account.packageName) { mutableStateOf(false) }
    var holdFallbackDuringScan by remember(account.packageName) { mutableStateOf(true) }
    val lastCropScanMs = remember(account.packageName) { LongArray(1) }
    var trimCaptionBar by remember(account.packageName) { mutableStateOf(false) }
    var trimCaptionUserOverridden by remember(account.packageName) { mutableStateOf(false) }
    var attachedClientSurface by remember(account.packageName) { mutableStateOf<Surface?>(null) }
    var cloneTapSeq by remember(account.packageName) { mutableStateOf(0) }
    var pendingFocusKeyboard by remember { mutableStateOf(false) }
    val activeSyncTargets = remember(account.packageName, allVirtualDisplayPackages) {
        (listOf(account.packageName) + allVirtualDisplayPackages).distinct()
    }
    var syncAllEnabled by remember(account.packageName) { mutableStateOf(false) }
    val textFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val surfaceScope = rememberCoroutineScope()
    val touchChannel = remember(account.packageName) { Channel<suspend () -> Unit>(Channel.UNLIMITED) }
    LaunchedEffect(touchChannel) {
        for (op in touchChannel) {
            runCatching { op() }
        }
    }
    DisposableEffect(touchChannel) {
        onDispose { touchChannel.close() }
    }
    LaunchedEffect(showTextBar, pendingFocusKeyboard) {
        if (showTextBar && pendingFocusKeyboard) {
            delay(80L)
            runCatching {
                textFocusRequester.requestFocus()
                keyboardController?.show()
            }
            pendingFocusKeyboard = false
        }
    }
    val density = LocalDensity.current
    val rippleHalfPx = with(density) { 11.dp.toPx() }

    val isVirtualActive = virtualDisplayId != null && virtualDisplayId > 0
    val canSyncAll = isVirtualActive && activeSyncTargets.size > 1
    val effectiveTargets: () -> List<String> = {
        if (syncAllEnabled && canSyncAll) activeSyncTargets else listOf(account.packageName)
    }

    val useDirectSurfaceNow = isVirtualActive && preferDirectSurface && !directSurfaceFailed

    val effectiveDirectCrop = remember(
        directSurfaceActive,
        directSurfaceCrop,
        autoCropLocked,
        autoDetectedCrop,
        directSurfaceSize,
        trimCaptionBar
    ) {
        if (!directSurfaceActive) {
            null
        } else {
            val dispW = directSurfaceSize.first.coerceAtLeast(1)
            val dispH = directSurfaceSize.second.coerceAtLeast(1)
            val dispArea = dispW.toLong() * dispH.toLong()
            fun isTightSubRect(r: IntArray?): Boolean {
                if (r == null || r.size != 4) return false
                val cl = r[0].coerceIn(0, dispW - 1)
                val ct = r[1].coerceIn(0, dispH - 1)
                val cr = r[2].coerceIn(cl + 1, dispW)
                val cb = r[3].coerceIn(ct + 1, dispH)
                val cw = cr - cl
                val ch = cb - ct
                if (cw < 40 || ch < 24) return false
                return cw.toLong() * ch.toLong() < (dispArea * 96L / 100L)
            }
            val base = when {
                isTightSubRect(directSurfaceCrop) -> directSurfaceCrop
                autoCropLocked && isTightSubRect(autoDetectedCrop) -> autoDetectedCrop
                trimCaptionBar -> intArrayOf(0, 0, dispW, dispH)
                else -> null
            } ?: return@remember null
            val cl = base[0].coerceIn(0, dispW - 1)
            var ct = base[1].coerceIn(0, dispH - 1)
            val cr = base[2].coerceIn(cl + 1, dispW)
            val cb = base[3].coerceIn(ct + 1, dispH)
            if (trimCaptionBar) {
                val rawH = cb - ct
                if (rawH >= 120) {
                    val barPx = (dispH * 0.11f).roundToInt().coerceIn(24, 52)
                    ct = (ct + barPx).coerceAtMost(cb - (rawH / 2).coerceAtLeast(60))
                }
            }
            intArrayOf(cl, ct, cr, cb)
        }
    }
    val effectiveCropKey = effectiveDirectCrop?.joinToString(",").orEmpty()

    val currentDirectActive by rememberUpdatedState(directSurfaceActive)
    val currentDirectSize by rememberUpdatedState(directSurfaceSize)
    val currentDirectCrop by rememberUpdatedState(directSurfaceCrop)
    val currentAutoCropLocked by rememberUpdatedState(autoCropLocked)
    val currentAutoCropAttempts by rememberUpdatedState(autoCropAttempts)
    val currentEffectiveCrop by rememberUpdatedState(effectiveDirectCrop)

    fun isMeaningfulCrop(dispSize: Pair<Int, Int>, crop: IntArray?): Boolean {
        if (crop == null || crop.size != 4) return false
        val dw = dispSize.first.coerceAtLeast(1)
        val dh = dispSize.second.coerceAtLeast(1)
        val cl = crop[0].coerceIn(0, dw - 1)
        val ct = crop[1].coerceIn(0, dh - 1)
        val cr = crop[2].coerceIn(cl + 1, dw)
        val cb = crop[3].coerceIn(ct + 1, dh)
        val cw = cr - cl
        val ch = cb - ct
        return cw >= 40 && ch >= 24 && cw.toLong() * ch.toLong() < (dw.toLong() * dh.toLong() * 96L / 100L)
    }

    fun applyTextureCrop(tv: TextureView, dispSize: Pair<Int, Int>, crop: IntArray?) {
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()
        val dw = dispSize.first.toFloat()
        val dh = dispSize.second.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f || crop == null || crop.size != 4) {
            tv.setTransform(null)
            tv.invalidate()
            return
        }
        val cl = crop[0].toFloat().coerceIn(0f, dw - 1f)
        val ct = crop[1].toFloat().coerceIn(0f, dh - 1f)
        val cr = crop[2].toFloat().coerceIn(cl + 1f, dw)
        val cb = crop[3].toFloat().coerceIn(ct + 1f, dh)
        val cropW = cr - cl
        val cropH = cb - ct
        if (cl <= 1f && ct <= 1f && cropW >= dw - 2f && cropH >= dh - 2f) {
            tv.setTransform(null)
            tv.invalidate()
            return
        }
        val sx = dw / cropW
        val sy = dh / cropH
        val tx = -(cl * (vw / dw)) * sx
        val ty = -(ct * (vh / dh)) * sy
        val matrix = Matrix().apply {
            setScale(sx, sy)
            postTranslate(tx, ty)
        }
        tv.setTransform(matrix)
        tv.invalidate()
    }

    LaunchedEffect(account.packageName, directSurfaceActive, effectiveCropKey) {
        if (directSurfaceActive) {
            VirtualDisplayManager.setDirectSurfaceCrop(account.packageName, effectiveDirectCrop)
        } else {
            VirtualDisplayManager.setDirectSurfaceCrop(account.packageName, null)
        }
    }

    // Safety timeout: reveal live GPU Surface even if the screen stays dark/loading during initial crop scan
    LaunchedEffect(account.packageName, directSurfaceActive, autoCropLocked) {
        if (directSurfaceActive && !autoCropLocked) {
            delay(1_200L)
            if (!autoCropLocked) {
                autoCropTimedOut = true
                holdFallbackDuringScan = false
            }
        }
    }

    // Gently refresh display size & fallback crop bounds over Binder while GPU Surface viewer is open
    LaunchedEffect(account.packageName, directSurfaceActive) {
        if (!directSurfaceActive) return@LaunchedEffect
        while (isActive) {
            val info = VirtualDisplayManager.querySessionCrop(account.packageName)
            if (info != null && info.exists) {
                val resChanged = info.width > 0 && info.height > 0 &&
                    (info.width != directSurfaceSize.first || info.height != directSurfaceSize.second)
                if (resChanged) {
                    directSurfaceSize = info.width to info.height
                    autoDetectedCrop = null
                    autoCropLocked = false
                    autoCropAttempts = 0
                    autoCropTimedOut = false
                    holdFallbackDuringScan = false
                    lastCropScanMs[0] = 0L
                }
                val nextCrop = info.cropRect
                directSurfaceCrop = nextCrop
                if (isMeaningfulCrop(directSurfaceSize, nextCrop)) {
                    holdFallbackDuringScan = false
                }
            }
            val cropResolved = currentAutoCropLocked || isMeaningfulCrop(directSurfaceSize, directSurfaceCrop)
            delay(if (cropResolved) 12_000L else 2_500L)
        }
    }

    // Tell background service ticker to pause polling this package while viewer is open,
    // and guarantee Binder Surface detachment when viewer closes.
    DisposableEffect(account.packageName, isVirtualActive) {
        if (isVirtualActive) {
            VirtualDisplayManager.activeViewerPackage = account.packageName
        }
        onDispose {
            if (VirtualDisplayManager.activeViewerPackage == account.packageName) {
                VirtualDisplayManager.activeViewerPackage = null
            }
            if (isVirtualActive) {
                val pkgToDetach = account.packageName
                val surfToRelease = attachedClientSurface
                attachedClientSurface = null
                directSurfaceActive = false
                directSurfaceCrop = null
                autoDetectedCrop = null
                autoCropLocked = false
                autoCropAttempts = 0
                lastCropScanMs[0] = 0L
                if (surfToRelease != null) {
                    Thread {
                        runCatching {
                            kotlinx.coroutines.runBlocking {
                                VirtualDisplayManager.detachDirectSurface(pkgToDetach)
                            }
                        }
                        runCatching { surfToRelease.release() }
                    }.start()
                }
            }
        }
    }

    // Maps touch Offset inside a ContentScale.Fit box to normalized (0..1) coordinates on the display surface
    fun mapToNormalized(offset: Offset): Pair<Float, Float>? {
        val boxW = viewSize.width.toFloat()
        val boxH = viewSize.height.toFloat()
        if (boxW <= 0f || boxH <= 0f) return null
        if (directSurfaceActive) {
            return (offset.x / boxW).coerceIn(0f, 1f) to (offset.y / boxH).coerceIn(0f, 1f)
        }
        val bmp = liveBitmap
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return (offset.x / boxW).coerceIn(0f, 1f) to (offset.y / boxH).coerceIn(0f, 1f)
        }
        val scale = minOf(boxW / bmp.width.toFloat(), boxH / bmp.height.toFloat())
        val drawnW = bmp.width * scale
        val drawnH = bmp.height * scale
        val left = (boxW - drawnW) / 2f
        val top = (boxH - drawnH) / 2f
        val nx = ((offset.x - left) / drawnW).coerceIn(0f, 1f)
        val ny = ((offset.y - top) / drawnH).coerceIn(0f, 1f)
        return nx to ny
    }

    // Fallback JPEG polling (~7-8 FPS) runs ONLY when direct zero-copy GPU Surface is not active.
    LaunchedEffect(account.packageName, isVirtualActive, directSurfaceActive) {
        if (!isVirtualActive || directSurfaceActive) return@LaunchedEffect
        while (isActive) {
            val frame = onFetchFrame(account.packageName)
            if (frame != null && !frame.isRecycled) {
                liveBitmap = frame
            }
            delay(130L)
        }
    }

    LaunchedEffect(fallbackThumbnail) {
        if (!isVirtualActive && fallbackThumbnail != null) {
            liveBitmap = fallbackThumbnail
        }
    }

    LaunchedEffect(lastTapOffset) {
        if (lastTapOffset != null) {
            delay(320L)
            lastTapOffset = null
        }
    }

    LaunchedEffect(sendStatus) {
        if (sendStatus != null) {
            delay(2200L)
            sendStatus = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            decorFitsSystemWindows = true
        )
    ) {
        val dialogView = LocalView.current
        LaunchedEffect(dialogView, isTextFieldFocused) {
            val win = (dialogView.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            @Suppress("DEPRECATION")
            val mode = if (isTextFieldFocused) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            win.setSoftInputMode(mode)
        }
        // Re-apply WM IME hide policy once when viewer opens in Virtual Display mode
        LaunchedEffect(account.packageName, isVirtualActive, blockCloneKeyboard) {
            if (!isVirtualActive || !blockCloneKeyboard) return@LaunchedEffect
            VirtualDisplayManager.hideImeIfShown(
                excludePackage = context.packageName,
                reapplyPolicy = true
            )
        }
        // Guard while viewing/tapping clone (paused immediately when focusing Ice Cream's own text box)
        LaunchedEffect(isVirtualActive, blockCloneKeyboard, isTextFieldFocused) {
            if (!isVirtualActive || !blockCloneKeyboard || isTextFieldFocused) return@LaunchedEffect
            while (isActive) {
                delay(1_400L)
                if (!isTextFieldFocused && blockCloneKeyboard) {
                    VirtualDisplayManager.hideImeIfShown(
                        excludePackage = context.packageName,
                        reapplyPolicy = false
                    )
                }
            }
        }
        // Immediate dismiss burst right after tapping inside the clone (catches Android 10 fallback keyboard)
        LaunchedEffect(dialogView, cloneTapSeq, blockCloneKeyboard) {
            if (cloneTapSeq == 0 || !blockCloneKeyboard) return@LaunchedEffect
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val delays = longArrayOf(50L, 140L, 280L, 480L)
            for (waitMs in delays) {
                delay(waitMs)
                if (!isTextFieldFocused && blockCloneKeyboard) {
                    keyboardController?.hide()
                    imm?.hideSoftInputFromWindow(dialogView.windowToken, 0)
                    VirtualDisplayManager.hideImeIfShown(
                        excludePackage = context.packageName,
                        reapplyPolicy = waitMs == 50L
                    )
                }
            }
        }
        BackHandler(enabled = true, onBack = onDismiss)
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(6.dp),
            shape = RoundedCornerShape(18.dp),
            color = BgObsidian,
            border = BorderStroke(1.dp, WaffleBorder.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Top Header Bar (always pinned above video surface)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(10f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(SurfaceSlateHigh)
                            .testTag("viewer_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "ย้อนกลับ",
                            tint = TextPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = displayTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = when {
                                    directSurfaceActive -> EmeraldContainer
                                    isVirtualActive -> SurfaceSlateHigh
                                    else -> SurfaceSlateHigh
                                },
                                border = BorderStroke(
                                    1.dp,
                                    when {
                                        directSurfaceActive -> EmeraldPrimary.copy(alpha = 0.6f)
                                        isVirtualActive -> CaramelLight.copy(alpha = 0.45f)
                                        else -> WaffleBorder.copy(alpha = 0.35f)
                                    }
                                )
                            ) {
                                Text(
                                    text = when {
                                        directSurfaceActive -> "GPU D$virtualDisplayId"
                                        isVirtualActive -> "JPEG D$virtualDisplayId"
                                        else -> "พรีวิวจอลอย"
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp
                                    ),
                                    color = when {
                                        directSurfaceActive -> EmeraldPrimary
                                        isVirtualActive -> CaramelLight
                                        else -> TextSecondary
                                    },
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        val cpuStr = metrics?.cpuPercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: "--%"
                        val ramStr = metrics?.ramMb?.let { "$it MB" } ?: "-- MB"
                        Text(
                            text = "${account.packageName} • CPU $cpuStr • RAM $ramStr",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isVirtualActive) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (preferDirectSurface && !directSurfaceFailed) EmeraldContainer else SurfaceSlateHigh,
                            border = BorderStroke(
                                1.dp,
                                if (preferDirectSurface && !directSurfaceFailed) EmeraldPrimary.copy(alpha = 0.6f)
                                else WaffleBorder.copy(alpha = 0.4f)
                            ),
                            modifier = Modifier
                                .height(44.dp)
                                .clickable {
                                    val next = !preferDirectSurface
                                    preferDirectSurface = next
                                    if (next) {
                                        directSurfaceFailed = false
                                        sendStatus = "กำลังเชื่อม GPU Surface..."
                                    } else {
                                        val pkgToDetach = account.packageName
                                        val surfToRelease = attachedClientSurface
                                        attachedClientSurface = null
                                        directSurfaceActive = false
                                        directSurfaceCrop = null
                                        autoDetectedCrop = null
                                        autoCropLocked = false
                                        autoCropAttempts = 0
                                        lastCropScanMs[0] = 0L
                                        surfaceScope.launch {
                                            VirtualDisplayManager.detachDirectSurface(pkgToDetach)
                                            runCatching { surfToRelease?.release() }
                                        }
                                        sendStatus = "สลับเป็นโหมด JPEG"
                                    }
                                }
                                .testTag("viewer_surface_mode_button")
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 9.dp)
                            ) {
                                Text(
                                    text = if (preferDirectSurface && !directSurfaceFailed) "GPU" else "JPEG",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = if (preferDirectSurface && !directSurfaceFailed) EmeraldPrimary else CaramelLight,
                                    maxLines = 1
                                )
                            }
                        }
                        if (directSurfaceActive) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (trimCaptionBar) EmeraldContainer else SurfaceSlateHigh,
                                border = BorderStroke(
                                    1.dp,
                                    if (trimCaptionBar) EmeraldPrimary.copy(alpha = 0.6f)
                                    else WaffleBorder.copy(alpha = 0.4f)
                                ),
                                modifier = Modifier
                                    .height(44.dp)
                                    .clickable {
                                        trimCaptionUserOverridden = true
                                        trimCaptionBar = !trimCaptionBar
                                        sendStatus = if (trimCaptionBar) {
                                            "เปิดตัดแท็บบนหน้าต่างลอยแล้ว"
                                        } else {
                                            "แสดงเต็มเฟรม Virtual Display"
                                        }
                                    }
                                    .testTag("viewer_trim_caption_button")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 9.dp)
                                ) {
                                    Text(
                                        text = if (trimCaptionBar) "ตัดบน" else "เต็มดิบ",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = FontWeight.Bold
                                        ),
                                        color = if (trimCaptionBar) EmeraldPrimary else TextSecondary,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (blockCloneKeyboard) EmeraldContainer else SurfaceSlateHigh,
                            border = BorderStroke(
                                1.dp,
                                if (blockCloneKeyboard) EmeraldPrimary.copy(alpha = 0.6f)
                                else WaffleBorder.copy(alpha = 0.4f)
                            ),
                            modifier = Modifier
                                .height(44.dp)
                                .clickable {
                                    blockCloneKeyboard = !blockCloneKeyboard
                                    sendStatus = if (blockCloneKeyboard) {
                                        "เปิดซ่อนคีย์บอร์ดจอโคลนแล้ว"
                                    } else {
                                        "ปิดการซ่อนคีย์บอร์ดชั่วคราว"
                                    }
                                }
                                .testTag("viewer_hide_kb_button")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 9.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Keyboard,
                                    contentDescription = "ซ่อนคีย์บอร์ดจอโคลน",
                                    tint = if (blockCloneKeyboard) EmeraldPrimary else TextSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = if (blockCloneKeyboard) "ซ่อน KB" else "เปิด KB",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (blockCloneKeyboard) EmeraldPrimary else TextSecondary,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    if (canSyncAll) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (syncAllEnabled) CaramelLight.copy(alpha = 0.24f) else SurfaceSlateHigh,
                            border = BorderStroke(
                                1.dp,
                                if (syncAllEnabled) CaramelLight.copy(alpha = 0.75f)
                                else WaffleBorder.copy(alpha = 0.4f)
                            ),
                            modifier = Modifier
                                .height(44.dp)
                                .clickable {
                                    syncAllEnabled = !syncAllEnabled
                                    sendStatus = if (syncAllEnabled) {
                                        "เปิดซิงก์ ${activeSyncTargets.size} จอ"
                                    } else {
                                        "ปิดซิงก์ (คุมจอเดียว)"
                                    }
                                }
                                .testTag("viewer_sync_all_button")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Sync,
                                    contentDescription = "ซิงก์ทุกจอ",
                                    tint = if (syncAllEnabled) CaramelLight else TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (syncAllEnabled) "ซิงก์ ${activeSyncTargets.size} จอ" else "ซิงก์",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (syncAllEnabled) CaramelLight else TextSecondary,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = CrimsonContainer,
                        border = BorderStroke(1.dp, CrimsonError.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .height(44.dp)
                            .clickable(onClick = onDismiss)
                            .testTag("viewer_close_button")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "ปิด",
                                tint = CrimsonError,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "ปิด",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = CrimsonError,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Center Interactive Screen Surface (strictly constrained to BOTH width and height so it never covers buttons in landscape)
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clipToBounds(),
                    contentAlignment = Alignment.Center
                ) {
                    val bmpForRatio = liveBitmap
                    val targetRatio = if (directSurfaceActive && effectiveDirectCrop != null) {
                        val cw = (effectiveDirectCrop[2] - effectiveDirectCrop[0]).coerceAtLeast(1)
                        val ch = (effectiveDirectCrop[3] - effectiveDirectCrop[1]).coerceAtLeast(1)
                        cw.toFloat() / ch.toFloat()
                    } else if (bmpForRatio != null && !bmpForRatio.isRecycled && bmpForRatio.width > 0 && bmpForRatio.height > 0) {
                        bmpForRatio.width.toFloat() / bmpForRatio.height.toFloat()
                    } else if (directSurfaceActive && directSurfaceSize.first > 0 && directSurfaceSize.second > 0) {
                        directSurfaceSize.first.toFloat() / directSurfaceSize.second.toFloat()
                    } else {
                        16f / 9f
                    }
                    val availW = maxWidth
                    val availH = maxHeight
                    val fittedW = if (availH > 0.dp && (availW / availH) > targetRatio) {
                        availH * targetRatio
                    } else {
                        availW
                    }
                    val fittedH = if (availH > 0.dp && (availW / availH) > targetRatio) {
                        availH
                    } else {
                        availW / targetRatio
                    }

                    Box(
                        modifier = Modifier
                            .width(fittedW)
                            .height(fittedH)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF070403))
                            .onSizeChanged { viewSize = it }
                            .pointerInput(isVirtualActive, directSurfaceActive, directSurfaceSize, effectiveCropKey, viewSize, liveBitmap?.width, liveBitmap?.height, activeSyncTargets, syncAllEnabled) {
                                if (!isVirtualActive) return@pointerInput
                                detectTapGestures { offset ->
                                    val coords = mapToNormalized(offset) ?: return@detectTapGestures
                                    focusManager.clearFocus()
                                    lastTapOffset = offset
                                    lastTapNormalized = coords
                                    cloneTapSeq++
                                    val autoPaste = pendingAutoPasteText
                                    if (autoPaste != null) {
                                        // Consume immediately so a second tap never double-pastes
                                        pendingAutoPasteText = null
                                        sendStatus = "กำลังวางเข้าจุดที่จิ้ม..."
                                    } else {
                                        sendStatus = null
                                    }
                                    val targets = effectiveTargets()
                                    val tw = if (directSurfaceActive) directSurfaceSize.first
                                        else liveBitmap?.width?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_WIDTH
                                    val th = if (directSurfaceActive) directSurfaceSize.second
                                        else liveBitmap?.height?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_HEIGHT
                                    touchChannel.trySend {
                                        coroutineScope {
                                            targets.map { targetPkg ->
                                                async {
                                                    VirtualDisplayManager.sendTap(
                                                        targetPkg,
                                                        coords.first,
                                                        coords.second,
                                                        tw,
                                                        th
                                                    )
                                                }
                                            }.awaitAll()
                                        }
                                        if (autoPaste != null) {
                                            delay(320L)
                                            val okCount = coroutineScope {
                                                targets.map { targetPkg ->
                                                    async {
                                                        VirtualDisplayManager.sendText(targetPkg, autoPaste)
                                                    }
                                                }.awaitAll().count { it }
                                            }
                                            sendStatus = if (targets.size > 1) {
                                                if (okCount > 0) "วางออโต้แล้ว $okCount/${targets.size} จอ" else "ส่งไม่สำเร็จ ลองกดวางใหม่"
                                            } else {
                                                if (okCount > 0) "วางออโต้เข้าจุดที่จิ้มแล้ว" else "ส่งไม่สำเร็จ ลองกดวางใหม่"
                                            }
                                        }
                                    }
                                }
                            }
                            .pointerInput(isVirtualActive, directSurfaceActive, directSurfaceSize, effectiveCropKey, viewSize, liveBitmap?.width, liveBitmap?.height, activeSyncTargets, syncAllEnabled) {
                                if (!isVirtualActive) return@pointerInput
                                var downTime = 0L
                                var lastMoveMs = 0L
                                var lastCoords = 0f to 0f
                                var activeDragTargets: List<String> = emptyList()
                                detectDragGestures(
                                    onDragStart = { start ->
                                        val coords = mapToNormalized(start) ?: return@detectDragGestures
                                        downTime = SystemClock.uptimeMillis()
                                        lastMoveMs = downTime
                                        lastCoords = coords
                                        lastTapOffset = start
                                        activeDragTargets = effectiveTargets()
                                        val targets = activeDragTargets
                                        val tw = if (directSurfaceActive) directSurfaceSize.first
                                            else liveBitmap?.width?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_WIDTH
                                        val th = if (directSurfaceActive) directSurfaceSize.second
                                            else liveBitmap?.height?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_HEIGHT
                                        val dt = downTime
                                        touchChannel.trySend {
                                            coroutineScope {
                                                targets.forEach { targetPkg ->
                                                    launch {
                                                        VirtualDisplayManager.sendTouch(
                                                            targetPkg,
                                                            MotionEvent.ACTION_DOWN,
                                                            coords.first,
                                                            coords.second,
                                                            dt,
                                                            tw,
                                                            th
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val coords = mapToNormalized(change.position) ?: return@detectDragGestures
                                        lastCoords = coords
                                        val now = SystemClock.uptimeMillis()
                                        if (now - lastMoveMs >= 40L) {
                                            lastMoveMs = now
                                            val targets = activeDragTargets.ifEmpty { effectiveTargets() }
                                            val tw = if (directSurfaceActive) directSurfaceSize.first
                                                else liveBitmap?.width?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_WIDTH
                                            val th = if (directSurfaceActive) directSurfaceSize.second
                                                else liveBitmap?.height?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_HEIGHT
                                            val dt = downTime
                                            touchChannel.trySend {
                                                coroutineScope {
                                                    targets.forEach { targetPkg ->
                                                        launch {
                                                            VirtualDisplayManager.sendTouch(
                                                                targetPkg,
                                                                MotionEvent.ACTION_MOVE,
                                                                coords.first,
                                                                coords.second,
                                                                dt,
                                                                tw,
                                                                th
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        val targets = activeDragTargets.ifEmpty { effectiveTargets() }
                                        activeDragTargets = emptyList()
                                        val tw = if (directSurfaceActive) directSurfaceSize.first
                                            else liveBitmap?.width?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_WIDTH
                                        val th = if (directSurfaceActive) directSurfaceSize.second
                                            else liveBitmap?.height?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_HEIGHT
                                        val dt = downTime
                                        val endCoords = lastCoords
                                        touchChannel.trySend {
                                            coroutineScope {
                                                targets.forEach { targetPkg ->
                                                    launch {
                                                        VirtualDisplayManager.sendTouch(
                                                            targetPkg,
                                                            MotionEvent.ACTION_UP,
                                                            endCoords.first,
                                                            endCoords.second,
                                                            dt,
                                                            tw,
                                                            th
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        val targets = activeDragTargets.ifEmpty { effectiveTargets() }
                                        activeDragTargets = emptyList()
                                        val tw = if (directSurfaceActive) directSurfaceSize.first
                                            else liveBitmap?.width?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_WIDTH
                                        val th = if (directSurfaceActive) directSurfaceSize.second
                                            else liveBitmap?.height?.takeIf { it > 0 } ?: VirtualDisplayManager.DEFAULT_HEIGHT
                                        val dt = downTime
                                        val endCoords = lastCoords
                                        touchChannel.trySend {
                                            coroutineScope {
                                                targets.forEach { targetPkg ->
                                                    launch {
                                                        VirtualDisplayManager.sendTouch(
                                                            targetPkg,
                                                            MotionEvent.ACTION_CANCEL,
                                                            endCoords.first,
                                                            endCoords.second,
                                                            dt,
                                                            tw,
                                                            th
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        // Zero-copy GPU Surface via Binder TextureView (falls back seamlessly to JPEG Bitmap if unavailable)
                        if (useDirectSurfaceNow) {
                            AndroidView(
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        // Non-opaque so transparent pixels around floating windows blend over solid #070403 instead of punching through the Dialog
                                        isOpaque = false
                                        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                                            val tv = v as TextureView
                                            applyTextureCrop(
                                                tv,
                                                currentDirectSize,
                                                currentEffectiveCrop
                                            )
                                        }
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            override fun onSurfaceTextureAvailable(
                                                st: SurfaceTexture,
                                                w: Int,
                                                h: Int
                                            ) {
                                                autoDetectedCrop = null
                                                autoCropLocked = false
                                                autoCropAttempts = 0
                                                lastCropScanMs[0] = 0L
                                                runCatching {
                                                    st.setDefaultBufferSize(
                                                        currentDirectSize.first.coerceAtLeast(320),
                                                        currentDirectSize.second.coerceAtLeast(180)
                                                    )
                                                }
                                                val surface = Surface(st)
                                                attachedClientSurface = surface
                                                val targetPkg = account.packageName
                                                val tvRef = this@apply
                                                surfaceScope.launch {
                                                    val res = VirtualDisplayManager.attachDirectSurface(
                                                        context = ctx.applicationContext,
                                                        packageName = targetPkg,
                                                        surface = surface
                                                    )
                                                    if (res.attached) {
                                                        if (attachedClientSurface !== surface) {
                                                            VirtualDisplayManager.detachDirectSurface(targetPkg)
                                                            runCatching { surface.release() }
                                                            return@launch
                                                        }
                                                        runCatching {
                                                            st.setDefaultBufferSize(res.width, res.height)
                                                        }
                                                        directSurfaceSize = res.width to res.height
                                                        val incomingCrop = res.cropRect
                                                        val dispPair = res.width to res.height
                                                        directSurfaceCrop = incomingCrop
                                                        autoDetectedCrop = null
                                                        autoCropLocked = false
                                                        autoCropAttempts = 0
                                                        autoCropTimedOut = false
                                                        lastCropScanMs[0] = 0L
                                                        holdFallbackDuringScan = !isMeaningfulCrop(dispPair, incomingCrop)
                                                        directSurfaceActive = true
                                                        tvRef.post {
                                                            applyTextureCrop(
                                                                tvRef,
                                                                currentDirectSize,
                                                                currentEffectiveCrop
                                                            )
                                                        }
                                                        sendStatus = "GPU Surface ทำงานแล้ว (${res.width}×${res.height})"
                                                    } else {
                                                        if (attachedClientSurface === surface) {
                                                            attachedClientSurface = null
                                                        }
                                                        runCatching { surface.release() }
                                                        directSurfaceActive = false
                                                        directSurfaceCrop = null
                                                        autoDetectedCrop = null
                                                        autoCropLocked = false
                                                        autoCropAttempts = 0
                                                        lastCropScanMs[0] = 0L
                                                        directSurfaceFailed = true
                                                        sendStatus = "สลับใช้โหมด JPEG อัตโนมัติ"
                                                    }
                                                }
                                            }

                                            override fun onSurfaceTextureSizeChanged(
                                                st: SurfaceTexture,
                                                w: Int,
                                                h: Int
                                            ) {
                                                applyTextureCrop(
                                                    this@apply,
                                                    currentDirectSize,
                                                    currentEffectiveCrop
                                                )
                                            }

                                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                                val pkgToDetach = account.packageName
                                                val surfToRelease = attachedClientSurface
                                                attachedClientSurface = null
                                                directSurfaceActive = false
                                                directSurfaceCrop = null
                                                autoDetectedCrop = null
                                                autoCropLocked = false
                                                autoCropAttempts = 0
                                                lastCropScanMs[0] = 0L
                                                if (surfToRelease != null) {
                                                    Thread {
                                                        runCatching {
                                                            kotlinx.coroutines.runBlocking {
                                                                VirtualDisplayManager.detachDirectSurface(pkgToDetach)
                                                            }
                                                        }
                                                        runCatching { surfToRelease.release() }
                                                    }.start()
                                                }
                                                return true
                                            }

                                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                                if (!currentDirectActive || currentAutoCropLocked) return
                                                val dispSize = currentDirectSize
                                                // Trust dumpsys window bounds when present; only pixel-scan as fallback
                                                if (isMeaningfulCrop(dispSize, currentDirectCrop)) {
                                                    holdFallbackDuringScan = false
                                                    return
                                                }
                                                val attempts = currentAutoCropAttempts
                                                if (attempts >= 40) return
                                                val now = SystemClock.uptimeMillis()
                                                if (now - lastCropScanMs[0] < 80L) return
                                                lastCropScanMs[0] = now
                                                autoCropAttempts = attempts + 1
                                                val hit = detectRenderedContentCrop(this@apply, dispSize.first, dispSize.second)
                                                if (hit != null && isMeaningfulCrop(dispSize, hit)) {
                                                    autoDetectedCrop = hit
                                                    autoCropLocked = true
                                                    holdFallbackDuringScan = false
                                                }
                                            }
                                        }
                                    }
                                },
                                update = { tv ->
                                    val cropToApply = effectiveDirectCrop
                                    if (tv.width > 0 && tv.height > 0) {
                                        applyTextureCrop(tv, directSurfaceSize, cropToApply)
                                    } else {
                                        tv.post {
                                            applyTextureCrop(
                                                tv,
                                                currentDirectSize,
                                                currentEffectiveCrop
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        val bmp = liveBitmap
                        val showFallbackOverlay = !directSurfaceActive ||
                            (holdFallbackDuringScan && effectiveDirectCrop == null && !autoCropTimedOut && bmp != null && !bmp.isRecycled)
                        if (showFallbackOverlay) {
                            if (bmp != null && !bmp.isRecycled) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = displayTitle,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.padding(16.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Monitor,
                                        contentDescription = null,
                                        tint = CaramelLight.copy(alpha = 0.6f),
                                        modifier = Modifier.size(38.dp)
                                    )
                                    Text(
                                        text = if (isVirtualActive) {
                                            "กำลังรอเฟรมภาพแรกจากจอ D$virtualDisplayId..."
                                        } else {
                                            "เปิดสวิตช์ Virtual Display แล้วกด Rejoin เพื่อดึงภาพสดและกดจอได้จากที่นี่"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMuted
                                    )
                                }
                            }
                        }

                        // Density-accurate target marker showing where tapped text will be inserted
                        val tap = lastTapOffset
                        if (tap != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .offset {
                                        IntOffset(
                                            x = (tap.x - rippleHalfPx).roundToInt(),
                                            y = (tap.y - rippleHalfPx).roundToInt()
                                        )
                                    }
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(CaramelLight.copy(alpha = 0.28f))
                                    .border(1.5.dp, CaramelLight, CircleShape)
                            )
                        }
                    }
                }

                val sendTextPayload: (String, String) -> Unit = { raw, successMsg ->
                    val clean = raw.replace("\n", " ").replace("\r", "").trim()
                    if (clean.isEmpty()) {
                        val retry = lastSentText
                        if (retry != null) {
                            textInput = retry
                            pendingAutoPasteText = retry
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            sendStatus = "พร้อมวาง: แตะช่องในจอโคลนได้เลย"
                        }
                    } else {
                        lastSentText = clean
                        // Keep all characters in textInput and arm next tap inside the clone
                        pendingAutoPasteText = clean
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        val targets = effectiveTargets()
                        // Send immediately into the currently focused box as well (if any)
                        touchChannel.trySend {
                            val okCount = coroutineScope {
                                targets.map { targetPkg ->
                                    async {
                                        VirtualDisplayManager.sendText(targetPkg, clean)
                                    }
                                }.awaitAll().count { it }
                            }
                            if (okCount == 0) {
                                sendStatus = "แตะช่องที่จะใส่ในจอโคลนเพื่อวาง"
                            } else if (targets.size > 1) {
                                sendStatus = "ส่งแล้ว $okCount/${targets.size} จอ (แตะช่องอื่นเพื่อวางต่อได้)"
                            } else {
                                sendStatus = successMsg
                            }
                        }
                    }
                }

                val sendTextToTappedSpot: () -> Unit = {
                    sendTextPayload(textInput, "ส่งแล้ว (ข้อความยังค้างอยู่ กดแตะช่องที่จะใส่ได้เลย)")
                }

                // Quick text input bar: tap Paste to arm direct 1-shot tap-to-paste on the clone, OR type & press Send
                AnimatedVisibility(visible = showTextBar && isVirtualActive) {
                    val isPasteArmed = pendingAutoPasteText != null
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = textInput,
                            onValueChange = { textInput = it },
                            placeholder = {
                                Text(
                                    text = if (isPasteArmed) {
                                        "พร้อมวาง 1 ที: แตะช่องในจอโคลนได้เลย"
                                    } else {
                                        sendStatus ?: if (lastTapNormalized != null) {
                                            "พิมพ์/วางข้อความแล้วกดส่ง (ไม่เข้ากดส่งซ้ำ)"
                                        } else {
                                            "แตะช่องในจอโคลนให้กะพริบก่อน"
                                        }
                                    },
                                    color = if (isPasteArmed) CaramelLight
                                        else if (sendStatus?.startsWith("ส่งไม่") == true || sendStatus == "คลิปบอร์ดว่าง") CrimsonError
                                        else if (sendStatus != null) EmeraldPrimary
                                        else TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { sendTextToTappedSpot() }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = CaramelLight,
                                unfocusedBorderColor = if (isPasteArmed) CaramelLight.copy(alpha = 0.75f)
                                    else WaffleBorder.copy(alpha = 0.4f),
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary,
                                focusedContainerColor = SurfaceSlate,
                                unfocusedContainerColor = SurfaceSlate
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(textFocusRequester)
                                .onFocusChanged { isTextFieldFocused = it.isFocused }
                                .testTag("viewer_text_input")
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (isPasteArmed) CaramelLight else SurfaceSlateHigh,
                            border = if (isPasteArmed) BorderStroke(1.5.dp, TextPrimary.copy(alpha = 0.5f)) else null,
                            modifier = Modifier
                                .size(44.dp)
                                .clickable {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = cm?.primaryClip
                                    val clipText = if (clip != null && clip.itemCount > 0) {
                                        clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                    } else {
                                        ""
                                    }
                                    val cleaned = clipText.replace("\n", " ").replace("\r", "").trim()
                                    if (cleaned.isEmpty()) {
                                        sendStatus = "คลิปบอร์ดว่าง"
                                    } else {
                                        // Put copied text straight into the input box so every character stays visible
                                        textInput = cleaned
                                        lastSentText = cleaned
                                        pendingAutoPasteText = cleaned
                                        keyboardController?.hide()
                                        focusManager.clearFocus()
                                        sendStatus = "วางลงช่องแล้ว กดส่งหรือแตะช่องในจอโคลน"
                                    }
                                }
                                .testTag("viewer_paste_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = "วางจากคลิปบอร์ดลงช่องข้อความ",
                                    tint = if (isPasteArmed) OnAccentDark else CaramelLight,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Surface(
                            shape = CircleShape,
                            color = CaramelDeep,
                            modifier = Modifier
                                .size(46.dp)
                                .clickable { sendTextToTappedSpot() }
                                .testTag("viewer_send_text_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = "ส่งเข้าจุดที่จิ้ม",
                                    tint = OnAccentDark,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }

                // Bottom Controls Bar (always pinned above edges)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(10f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isVirtualActive) {
                        ViewerActionPill(
                            label = "Back จอ",
                            icon = Icons.AutoMirrored.Rounded.ArrowBack,
                            bg = SurfaceSlateHigh,
                            fg = TextPrimary,
                            onClick = {
                                val targets = effectiveTargets()
                                if (targets.size > 1) {
                                    touchChannel.trySend {
                                        coroutineScope {
                                            targets.forEach { targetPkg ->
                                                launch {
                                                    VirtualDisplayManager.sendKey(targetPkg, KeyEvent.KEYCODE_BACK)
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    onSendKey(KeyEvent.KEYCODE_BACK)
                                }
                            },
                            modifier = Modifier
                                .weight(1.05f)
                                .testTag("viewer_display_back_key")
                        )
                        ViewerActionPill(
                            label = "พิมพ์",
                            icon = Icons.Rounded.Keyboard,
                            bg = if (showTextBar) CaramelLight.copy(alpha = 0.25f) else SurfaceSlateHigh,
                            fg = CaramelLight,
                            onClick = {
                                if (showTextBar) {
                                    keyboardController?.hide()
                                    focusManager.clearFocus()
                                    showTextBar = false
                                } else {
                                    showTextBar = true
                                    pendingFocusKeyboard = true
                                }
                            },
                            modifier = Modifier.weight(0.95f)
                        )
                        ViewerActionPill(
                            label = "เต็มจอ",
                            icon = Icons.Rounded.Fullscreen,
                            bg = SurfaceSlateHigh,
                            fg = EmeraldPrimary,
                            onClick = {
                                autoDetectedCrop = null
                                autoCropLocked = false
                                autoCropAttempts = 0
                                autoCropTimedOut = false
                                holdFallbackDuringScan = false
                                lastCropScanMs[0] = 0L
                                val targets = effectiveTargets()
                                touchChannel.trySend {
                                    coroutineScope {
                                        val vdW = directSurfaceSize.first.coerceAtLeast(320)
                                        val vdH = directSurfaceSize.second.coerceAtLeast(180)
                                        targets.forEach { targetPkg ->
                                            launch {
                                                val dispId = if (targetPkg == account.packageName) (virtualDisplayId ?: -1) else -1
                                                VirtualDisplayManager.forceFullscreen(targetPkg)
                                                RootHelper.ensureTaskFullscreenOnDisplay(targetPkg, vdW, vdH, dispId)
                                            }
                                        }
                                    }
                                    delay(500L)
                                    if (directSurfaceActive) {
                                        VirtualDisplayManager.querySessionCrop(account.packageName)?.let { info ->
                                            if (info.exists) {
                                                if (info.width > 0 && info.height > 0) {
                                                    directSurfaceSize = info.width to info.height
                                                }
                                                directSurfaceCrop = info.cropRect
                                            }
                                        }
                                    }
                                }
                                sendStatus = if (targets.size > 1) "สั่งเต็มจอ ${targets.size} จอแล้ว" else "สั่งขยายเต็มจอและวัดขอบภาพใหม่แล้ว"
                            },
                            modifier = Modifier
                                .weight(0.95f)
                                .testTag("viewer_force_fullscreen_button")
                        )
                    }
                    ViewerActionPill(
                        label = "Stop",
                        icon = Icons.Rounded.Stop,
                        bg = CrimsonContainer,
                        fg = CrimsonError,
                        onClick = {
                            onStop()
                            onDismiss()
                        },
                        modifier = Modifier.weight(0.95f)
                    )
                    ViewerActionPill(
                        label = "Rejoin",
                        icon = Icons.Rounded.Refresh,
                        bg = CaramelDeep,
                        fg = OnAccentDark,
                        onClick = onRejoin,
                        modifier = Modifier.weight(1.05f)
                    )
                }
            }
        }
    }
}

private fun detectRenderedContentCrop(
    tv: TextureView,
    dispW: Int,
    dispH: Int
): IntArray? {
    if (dispW <= 0 || dispH <= 0 || !tv.isAvailable) return null
    val sw = 160
    val sh = 90
    val bmp = runCatching { tv.getBitmap(sw, sh) }.getOrNull() ?: return null
    return try {
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 16 || bh < 16) return null
        val pixels = IntArray(bw * bh)
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        val rowCounts = IntArray(bh)
        val colCounts = IntArray(bw)
        for (y in 0 until bh) {
            val rowOff = y * bw
            var rc = 0
            for (x in 0 until bw) {
                val px = pixels[rowOff + x]
                val a = (px ushr 24) and 0xFF
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (a > 20 && (r > 12 || g > 12 || b > 12)) {
                    rc++
                    colCounts[x]++
                }
            }
            rowCounts[y] = rc
        }
        // Ignore tiny isolated dots, pills, or cursor indicators in black margins
        val minColCount = (bh * 0.15f).roundToInt().coerceAtLeast(10)
        val minRowCount = (bw * 0.12f).roundToInt().coerceAtLeast(12)
        var minX = -1
        var maxX = -1
        for (x in 0 until bw) {
            if (colCounts[x] >= minColCount) {
                if (minX < 0) minX = x
                maxX = x
            }
        }
        var minY = -1
        var maxY = -1
        for (y in 0 until bh) {
            if (rowCounts[y] >= minRowCount) {
                if (minY < 0) minY = y
                maxY = y
            }
        }
        if (minX < 0 || maxX <= minX || minY < 0 || maxY <= minY) return null
        val scaleX = dispW.toFloat() / bw.toFloat()
        val scaleY = dispH.toFloat() / bh.toFloat()
        val cl = (minX * scaleX).roundToInt().coerceIn(0, dispW - 1)
        val ct = (minY * scaleY).roundToInt().coerceIn(0, dispH - 1)
        val cr = ((maxX + 1) * scaleX).roundToInt().coerceIn(cl + 1, dispW)
        val cb = ((maxY + 1) * scaleY).roundToInt().coerceIn(ct + 1, dispH)
        val cw = cr - cl
        val ch = cb - ct
        if (cw < dispW * 0.25f || ch < dispH * 0.25f) return null
        intArrayOf(cl, ct, cr, cb)
    } finally {
        if (!bmp.isRecycled) bmp.recycle()
    }
}

@Composable
private fun ViewerActionPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.25f)),
        modifier = modifier
            .height(48.dp)
            .clickable(onClick = onClick)
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp)
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
            Text(
                text = " $label",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
