package com.example.ui.components

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.system.ApkClonerHelper
import com.example.system.CloneOptions
import com.example.system.InstalledAppCandidate
import com.example.system.SourceApkInfo
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.BgObsidian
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
import kotlinx.coroutines.launch

@Composable
fun ApkInstallerDialog(
    isInstalling: Boolean,
    progressText: String?,
    onInstallFromUris: (List<Uri>, Boolean, Boolean) -> Unit,
    onInstallFromUrl: (String, Boolean, Boolean) -> Unit,
    onCloneApk: (Uri?, String?, CloneOptions) -> Unit = { _, _, _ -> },
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by rememberSaveable { mutableIntStateOf(0) } // 0 = โคลนแอป, 1 = ติดตั้ง APK
    var pickerError by remember { mutableStateOf<String?>(null) }

    // --- Tab 1: Existing APK installer state ---
    var apkUrl by rememberSaveable { mutableStateOf("") }
    var stopAndRescan by rememberSaveable { mutableStateOf(true) }
    var uninstallFirst by rememberSaveable { mutableStateOf(false) }

    val installPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            pickerError = null
            onInstallFromUris(uris, stopAndRescan, uninstallFirst)
        }
    }

    // --- Tab 0: App Cloner state ---
    var sourceUriString by rememberSaveable { mutableStateOf<String?>(null) }
    val sourceUri: Uri? = sourceUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
    var sourceAppPkg by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceInfo by remember { mutableStateOf<SourceApkInfo?>(null) }
    var installedApps by remember { mutableStateOf<List<InstalledAppCandidate>>(emptyList()) }
    var appMenuExpanded by remember { mutableStateOf(false) }
    var isInspectingSource by remember { mutableStateOf(false) }

    var packagePrefix by rememberSaveable { mutableStateOf("com.roblox.clon") }
    var appNamePrefix by rememberSaveable { mutableStateOf("Roblox") }
    var cloneCountText by rememberSaveable { mutableStateOf("1") }
    var startIndexText by rememberSaveable { mutableStateOf("1") }
    var versionNameText by rememberSaveable { mutableStateOf("") }
    var versionCodeText by rememberSaveable { mutableStateOf("") }
    var enableFreeform by remember { mutableStateOf(true) }
    var enableBlackTab by remember { mutableStateOf(true) }
    var freeformWidthText by remember { mutableStateOf("640") }
    var freeformHeightText by remember { mutableStateOf("360") }
    var disableTracking by remember { mutableStateOf(true) }
    var arm64Only by remember { mutableStateOf(true) }
    var installViaRoot by remember { mutableStateOf(true) }
    var cloneUninstallFirst by remember { mutableStateOf(false) }
    var cloneStopAndRescan by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        installedApps = ApkClonerHelper.listClonableInstalledApps(context)
    }

    fun handlePickedCloneUri(uri: Uri?) {
        if (uri == null) return
        pickerError = null
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        sourceUriString = uri.toString()
        sourceAppPkg = null
        sourceInfo = null
        isInspectingSource = true
        scope.launch {
            val info = runCatching { ApkClonerHelper.inspectApkUri(context, uri) }.getOrNull()
            sourceInfo = info
            if (info != null) {
                if (info.label.isNotBlank()) appNamePrefix = info.label
                if (info.packageName.isNotBlank()) {
                    packagePrefix = "${info.packageName.trimEnd('.')}.clon"
                }
                versionNameText = info.versionName
                versionCodeText = if (info.versionCode > 0) info.versionCode.toString() else ""
            } else {
                pickerError = "อ่านข้อมูลจากไฟล์ APK ที่เลือกไม่ได้ (ไฟล์อาจเสียหรือเข้าถึงไม่ได้) กรุณาลองเลือกใหม่ หรือใช้ปุ่ม \"แอปในเครื่อง\""
            }
            isInspectingSource = false
        }
    }

    val cloneSourcePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> handlePickedCloneUri(uri) }

    val cloneSourceFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri -> handlePickedCloneUri(uri) }

    val parsedCount = cloneCountText.toIntOrNull()?.coerceIn(1, 20) ?: 1
    val parsedStart = startIndexText.toIntOrNull()?.coerceIn(1, 999) ?: 1
    val maxIdx = parsedStart + parsedCount - 1
    val previewPkg = ApkClonerHelper.buildClonePackage(
        packagePrefix.ifBlank { "com.roblox.clon" },
        parsedStart,
        maxIdx
    )
    val previewLabel = ApkClonerHelper.buildCloneLabel(
        appNamePrefix.ifBlank { "Roblox" },
        parsedStart,
        maxIdx
    )
    val hasValidSource = (sourceUri != null || !sourceAppPkg.isNullOrBlank()) && sourceInfo?.isSplit != true

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = CaramelLight,
        unfocusedBorderColor = WaffleBorder.copy(alpha = 0.45f),
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        focusedContainerColor = SurfaceSlateHigh,
        unfocusedContainerColor = SurfaceSlateHigh
    )

    AlertDialog(
        onDismissRequest = { if (!isInstalling) onDismiss() },
        containerColor = BgObsidian,
        shape = RoundedCornerShape(20.dp),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (activeTab == 0) Icons.Outlined.ContentCopy else Icons.Outlined.CloudDownload,
                    contentDescription = null,
                    tint = EmeraldPrimary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = "โคลน",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 2-tab pill switcher
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("โคลนแอป" to 0, "ติดตั้ง APK" to 1).forEach { (label, idx) ->
                        val selected = activeTab == idx
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) EmeraldContainer else SurfaceSlate,
                            border = BorderStroke(
                                1.dp,
                                if (selected) EmeraldPrimary.copy(alpha = 0.7f) else WaffleBorder.copy(alpha = 0.35f)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = !isInstalling) { activeTab = idx }
                                .testTag(if (idx == 0) "clone_tab_button" else "install_tab_button")
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(vertical = 8.dp)
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (selected) EmeraldPrimary else TextSecondary
                                )
                            }
                        }
                    }
                }

                if (activeTab == 0) {
                    Text(
                        text = "เลือกไฟล์ .apk เดี่ยว หรือแอปที่ลงไว้ในเครื่อง ปรับแต่งแล้วเซ็นลายเซ็น v1/v2/v3 ใหม่อัตโนมัติ",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    // Source pickers
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                pickerError = null
                                try {
                                    cloneSourcePicker.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
                                } catch (_: Throwable) {
                                    try {
                                        cloneSourceFallbackPicker.launch("*/*")
                                    } catch (e: Throwable) {
                                        pickerError = "เปิดตัวเลือกไฟล์ในเครื่องไม่ได้ (${e.javaClass.simpleName}) กรุณาใช้ปุ่ม \"แอปในเครื่อง\""
                                    }
                                }
                            },
                            enabled = !isInstalling && !isInspectingSource,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.6f)),
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .testTag("clone_pick_apk_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = EmeraldPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("เลือกไฟล์ .apk", color = EmeraldPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { appMenuExpanded = true },
                                enabled = !isInstalling && !isInspectingSource && installedApps.isNotEmpty(),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, CaramelLight.copy(alpha = 0.6f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(42.dp)
                                    .testTag("clone_pick_app_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Apps,
                                    contentDescription = null,
                                    tint = CaramelLight,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("แอปในเครื่อง", color = CaramelLight, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            DropdownMenu(
                                expanded = appMenuExpanded,
                                onDismissRequest = { appMenuExpanded = false }
                            ) {
                                installedApps.take(30).forEach { app ->
                                    val splitTag = if (app.isSplit) " [Split]" else ""
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = "${app.label}$splitTag",
                                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = "${app.packageName} • ${app.sizeMb} MB",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TextSecondary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        },
                                        onClick = {
                                            appMenuExpanded = false
                                            pickerError = null
                                            sourceUriString = null
                                            sourceAppPkg = app.packageName
                                            isInspectingSource = true
                                            scope.launch {
                                                val info = ApkClonerHelper.inspectInstalledApp(context, app.packageName)
                                                sourceInfo = info
                                                if (info != null) {
                                                    if (info.label.isNotBlank()) appNamePrefix = info.label
                                                    packagePrefix = "${app.packageName.trimEnd('.')}.clon"
                                                    versionNameText = info.versionName
                                                    versionCodeText = if (info.versionCode > 0) info.versionCode.toString() else ""
                                                }
                                                isInspectingSource = false
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (isInspectingSource) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = EmeraldPrimary)
                            Text("กำลังอ่านข้อมูล APK...", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    } else if (sourceInfo != null) {
                        val info = sourceInfo!!
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (info.isSplit) AmberContainer.copy(alpha = 0.6f) else SurfaceSlate,
                            border = BorderStroke(
                                1.dp,
                                if (info.isSplit) AmberWarning.copy(alpha = 0.55f) else WaffleBorder.copy(alpha = 0.35f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "${info.label.ifBlank { info.packageName }} (${info.sizeMb} MB)",
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (info.isSplit) AmberWarning else TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (info.isSplit) {
                                        "${info.packageName} • เป็น Split APK (ตอนนี้รองรับเฉพาะไฟล์ .apk เดี่ยว)"
                                    } else {
                                        "${info.packageName} • v${info.versionName.ifBlank { "?" }} (${info.versionCode})"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (info.isSplit) AmberWarning else TextSecondary,
                                    maxLines = 2
                                )
                            }
                        }
                    }

                    // Count & Start index
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = cloneCountText,
                            onValueChange = { cloneCountText = it.filter(Char::isDigit).take(2) },
                            enabled = !isInstalling,
                            singleLine = true,
                            label = { Text("จำนวน (1-20)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = fieldColors,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = startIndexText,
                            onValueChange = { startIndexText = it.filter(Char::isDigit).take(3) },
                            enabled = !isInstalling,
                            singleLine = true,
                            label = { Text("เริ่มเลขที่") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = fieldColors,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    OutlinedTextField(
                        value = packagePrefix,
                        onValueChange = { packagePrefix = it.trim() },
                        enabled = !isInstalling,
                        singleLine = true,
                        label = { Text("คำนำหน้าแพ็กเกจ (Package Prefix)") },
                        supportingText = { Text("ตัวอย่าง: $previewPkg", color = TextMuted) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = appNamePrefix,
                        onValueChange = { appNamePrefix = it },
                        enabled = !isInstalling,
                        singleLine = true,
                        label = { Text("ชื่อแอปที่แสดง") },
                        supportingText = { Text("ตัวอย่าง: $previewLabel", color = TextMuted) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    // Optional version override
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = versionNameText,
                            onValueChange = { versionNameText = it.trim() },
                            enabled = !isInstalling,
                            singleLine = true,
                            label = { Text("versionName") },
                            colors = fieldColors,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = versionCodeText,
                            onValueChange = { versionCodeText = it.filter(Char::isDigit).take(9) },
                            enabled = !isInstalling,
                            singleLine = true,
                            label = { Text("versionCode") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = fieldColors,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Freeform floating window option
                    CompactCheckRow(
                        checked = enableFreeform,
                        enabled = !isInstalling,
                        label = "เปิดโหมดหน้าต่างลอย (resizeableActivity + ขนาดเริ่มต้น)",
                        accent = EmeraldPrimary,
                        onCheckedChange = { enableFreeform = it }
                    )
                    if (enableFreeform) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = freeformWidthText,
                                onValueChange = { freeformWidthText = it.filter(Char::isDigit).take(4) },
                                enabled = !isInstalling,
                                singleLine = true,
                                label = { Text("กว้าง (dp)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = fieldColors,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = freeformHeightText,
                                onValueChange = { freeformHeightText = it.filter(Char::isDigit).take(4) },
                                enabled = !isInstalling,
                                singleLine = true,
                                label = { Text("สูง (dp)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = fieldColors,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            CompactCheckRow(
                                checked = enableBlackTab,
                                enabled = !isInstalling,
                                label = "ใส่แท็บดำหัวหน้าต่างลอย (พับจอ / ขยาย / ปิด)",
                                accent = EmeraldPrimary,
                                onCheckedChange = { enableBlackTab = it }
                            )
                            Text(
                                text = "เปิดโหมดมืด + Freeform ให้แถบหัวหน้าต่างลอยเป็นสีดำ (ขึ้นกับรุ่น/ROM ของ Android)",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                                color = TextMuted,
                                modifier = Modifier.padding(start = 28.dp)
                            )
                        }
                    }

                    CompactCheckRow(
                        checked = disableTracking,
                        enabled = !isInstalling,
                        label = "ปิดตัวเสริม Analytics / Ads / Push ใน Manifest (ลดภาระพื้นหลัง)",
                        accent = EmeraldPrimary,
                        onCheckedChange = { disableTracking = it }
                    )
                    CompactCheckRow(
                        checked = arm64Only,
                        enabled = !isInstalling,
                        label = "เก็บเฉพาะ arm64-v8a (ลดขนาดไฟล์ถ้ามี arm64)",
                        accent = EmeraldPrimary,
                        onCheckedChange = { arm64Only = it }
                    )
                    CompactCheckRow(
                        checked = installViaRoot,
                        enabled = !isInstalling,
                        label = "ติดตั้งทันทีผ่าน Root (ถ้าปิดจะบันทึกไฟล์ลง Downloads)",
                        accent = CaramelLight,
                        onCheckedChange = { installViaRoot = it }
                    )
                    if (installViaRoot) {
                        CompactCheckRow(
                            checked = cloneStopAndRescan,
                            enabled = !isInstalling,
                            label = "ปิดจอเดิมก่อนลง + สแกนเข้าระบบรีจอยอัตโนมัติ",
                            accent = EmeraldPrimary,
                            onCheckedChange = { cloneStopAndRescan = it }
                        )
                        CompactCheckRow(
                            checked = cloneUninstallFirst,
                            enabled = !isInstalling,
                            label = "ลบตัวเก่าก่อนถ้าแพ็กเกจชน (ข้อมูล/คุกกี้แพ็กเกจนั้นจะหาย)",
                            accent = CaramelLight,
                            onCheckedChange = { cloneUninstallFirst = it }
                        )
                    }
                } else {
                    // Tab 1: Existing APK Installer
                    Text(
                        text = "เลือกไฟล์ .apk ในเครื่อง (เลือกพร้อมกันหลายไฟล์ได้) หรือวางลิงก์ดาวน์โหลดตรง ติดตั้งผ่าน Root (pm install -r -d)",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )

                    OutlinedButton(
                        onClick = {
                            pickerError = null
                            try {
                                installPickerLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
                            } catch (e: Throwable) {
                                pickerError = "เปิดตัวเลือกไฟล์ในเครื่องไม่ได้ (${e.javaClass.simpleName})"
                            }
                        },
                        enabled = !isInstalling,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.65f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .testTag("apk_pick_files_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = EmeraldPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("เลือกไฟล์ APK (ติดตั้งทั้งหมด)", color = EmeraldPrimary, fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedTextField(
                        value = apkUrl,
                        onValueChange = { apkUrl = it },
                        enabled = !isInstalling,
                        singleLine = true,
                        label = { Text("หรือวางลิงก์ APK (https://...)") },
                        placeholder = { Text("https://example.com/app.apk", color = TextMuted) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("apk_url_input")
                    )

                    CompactCheckRow(
                        checked = stopAndRescan,
                        enabled = !isInstalling,
                        label = "ปิดตัวโคลนก่อนติดตั้ง + สแกนหาตัวโคลนหลังติดตั้ง",
                        accent = EmeraldPrimary,
                        onCheckedChange = { stopAndRescan = it }
                    )

                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = uninstallFirst,
                                onCheckedChange = { if (!isInstalling) uninstallFirst = it },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = CaramelLight,
                                    uncheckedColor = TextMuted
                                ),
                                modifier = Modifier.testTag("apk_uninstall_first_checkbox")
                            )
                            Text(
                                text = "ลบตัวเก่าออกก่อน แล้วค่อยลงตัวใหม่",
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (uninstallFirst) CaramelLight else TextPrimary
                            )
                        }
                        if (uninstallFirst) {
                            Text(
                                text = "ใช้เวลาอัปเดตแล้วลายเซ็น/เวอร์ชันชน (คุกกี้และข้อมูลล็อกอินเดิมของแพ็กเกจนั้นจะถูกลบ)",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                                modifier = Modifier.padding(start = 48.dp)
                            )
                        }
                    }
                }

                if (!pickerError.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CrimsonContainer.copy(alpha = 0.75f),
                        border = BorderStroke(1.dp, CrimsonError.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = pickerError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = CrimsonError,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                if (isInstalling || !progressText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = EmeraldContainer.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (isInstalling) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = EmeraldPrimary
                                )
                            }
                            Text(
                                text = progressText.orEmpty().ifBlank { "กำลังดำเนินการ..." },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextPrimary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (activeTab == 0) {
                Button(
                    onClick = {
                        onCloneApk(
                            sourceUri,
                            sourceAppPkg,
                            CloneOptions(
                                packagePrefix = packagePrefix.trim(),
                                appNamePrefix = appNamePrefix.trim(),
                                count = parsedCount,
                                startIndex = parsedStart,
                                versionName = versionNameText.trim(),
                                versionCode = versionCodeText.toIntOrNull()?.takeIf { it > 0 },
                                enableFreeform = enableFreeform,
                                enableBlackTab = enableFreeform && enableBlackTab,
                                freeformWidthDp = freeformWidthText.toIntOrNull()?.coerceIn(280, 1920) ?: 640,
                                freeformHeightDp = freeformHeightText.toIntOrNull()?.coerceIn(200, 1080) ?: 360,
                                disableTrackingComponents = disableTracking,
                                arm64Only = arm64Only,
                                installViaRoot = installViaRoot,
                                uninstallIfExists = cloneUninstallFirst,
                                stopAndRescan = cloneStopAndRescan
                            )
                        )
                    },
                    enabled = !isInstalling && !isInspectingSource && hasValidSource && packagePrefix.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EmeraldPrimary,
                        contentColor = OnAccentDark
                    ),
                    modifier = Modifier.testTag("clone_start_button")
                ) {
                    Text(
                        text = if (installViaRoot) "เริ่มโคลน $parsedCount ตัว" else "บันทึก APK $parsedCount ตัว",
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Button(
                    onClick = { onInstallFromUrl(apkUrl.trim(), stopAndRescan, uninstallFirst) },
                    enabled = !isInstalling && apkUrl.trim().isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CaramelLight,
                        contentColor = OnAccentDark
                    ),
                    modifier = Modifier.testTag("apk_download_install_button")
                ) {
                    Text("โหลดและติดตั้ง", fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isInstalling
            ) {
                Text("ปิด", color = TextSecondary)
            }
        }
    )
}

@Composable
private fun CompactCheckRow(
    checked: Boolean,
    enabled: Boolean,
    label: String,
    accent: androidx.compose.ui.graphics.Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            enabled = enabled,
            onCheckedChange = { onCheckedChange(it) },
            colors = CheckboxDefaults.colors(
                checkedColor = accent,
                uncheckedColor = TextMuted
            )
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (checked) TextPrimary else TextSecondary
        )
    }
}
