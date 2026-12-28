package com.example.system

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.android.apksig.ApkSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class CloneOptions(
    val packagePrefix: String = "com.roblox.clon",
    val appNamePrefix: String = "Roblox",
    val count: Int = 1,
    val startIndex: Int = 1,
    val versionName: String = "",
    val versionCode: Int? = null,
    val enableFreeform: Boolean = true,
    val enableBlackTab: Boolean = true,
    val freeformWidthDp: Int = 640,
    val freeformHeightDp: Int = 360,
    val disableTrackingComponents: Boolean = true,
    val arm64Only: Boolean = true,
    val installViaRoot: Boolean = true,
    val uninstallIfExists: Boolean = false,
    val stopAndRescan: Boolean = true
)

data class InstalledAppCandidate(
    val packageName: String,
    val label: String,
    val sourceDir: String,
    val isSplit: Boolean,
    val sizeMb: Long,
    val versionName: String
)

data class SourceApkInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Int,
    val sizeMb: Long,
    val isSplit: Boolean = false
)

object ApkClonerHelper {

    private const val MIN_FREE_OVERHEAD_BYTES = 128L * 1024L * 1024L
    private const val MAX_SOURCE_APK_BYTES = 700L * 1024L * 1024L

    fun formatCloneSuffix(index: Int, maxIndex: Int): String {
        val width = if (maxIndex >= 100) 3 else 2
        return index.toString().padStart(width, '0')
    }

    fun buildClonePackage(prefix: String, index: Int, maxIndex: Int): String {
        val cleaned = prefix.trim().trimEnd('.')
        return "$cleaned${formatCloneSuffix(index, maxIndex)}"
    }

    fun buildCloneLabel(prefix: String, index: Int, maxIndex: Int): String {
        val cleaned = prefix.trim().ifBlank { "Clone" }
        return "$cleaned ${formatCloneSuffix(index, maxIndex)}"
    }

    suspend fun listClonableInstalledApps(context: Context): List<InstalledAppCandidate> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
            }.getOrDefault(emptyList())

            apps.asSequence()
                .filter { info ->
                    val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    (!isSystem || isUpdatedSystem) && info.packageName != context.packageName && !info.sourceDir.isNullOrBlank()
                }
                .mapNotNull { info ->
                    val apkFile = File(info.sourceDir)
                    if (!apkFile.exists() || !apkFile.canRead()) return@mapNotNull null
                    val isSplit = !info.splitSourceDirs.isNullOrEmpty()
                    val label = runCatching { pm.getApplicationLabel(info)?.toString() }.getOrNull()
                        ?.ifBlank { info.packageName } ?: info.packageName
                    val pkgInfo = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(info.packageName, 0)
                        }
                    }.getOrNull()
                    InstalledAppCandidate(
                        packageName = info.packageName,
                        label = label,
                        sourceDir = info.sourceDir,
                        isSplit = isSplit,
                        sizeMb = apkFile.length() / (1024L * 1024L),
                        versionName = pkgInfo?.versionName.orEmpty()
                    )
                }
                .sortedWith(
                    compareByDescending<InstalledAppCandidate> { it.packageName.contains("roblox", ignoreCase = true) }
                        .thenBy { it.isSplit }
                        .thenBy { it.label.lowercase(Locale.ROOT) }
                )
                .toList()
        }

    suspend fun inspectInstalledApp(context: Context, packageName: String): SourceApkInfo? =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val appInfo = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(packageName, 0)
                }
            }.getOrNull() ?: return@withContext null
            val pkgInfo = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(packageName, 0)
                }
            }.getOrNull()
            val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo?.longVersionCode?.toInt() ?: 0
            } else {
                @Suppress("DEPRECATION")
                pkgInfo?.versionCode ?: 0
            }
            val src = File(appInfo.sourceDir)
            SourceApkInfo(
                packageName = packageName,
                label = runCatching { pm.getApplicationLabel(appInfo)?.toString() }.getOrNull().orEmpty(),
                versionName = pkgInfo?.versionName.orEmpty(),
                versionCode = vCode,
                sizeMb = if (src.exists()) src.length() / (1024L * 1024L) else 0L,
                isSplit = !appInfo.splitSourceDirs.isNullOrEmpty()
            )
        }

    suspend fun inspectApkUri(context: Context, uri: Uri): SourceApkInfo? =
        withContext(Dispatchers.IO) {
            var displayName = ""
            var sizeBytes = -1L
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx).orEmpty()
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }

            // Fast path: stream only AndroidManifest.xml without copying the whole APK to disk
            val streamInfo = runCatching {
                val maxManifestBytes = 4 * 1024 * 1024
                var manifestBytes: ByteArray? = null
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    ZipInputStream(raw.buffered(64 * 1024)).use { zis ->
                        while (true) {
                            val entry = zis.nextEntry ?: break
                            if (entry.name == "AndroidManifest.xml") {
                                val out = ByteArrayOutputStream()
                                val buf = ByteArray(16 * 1024)
                                var total = 0
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    total += n
                                    if (total > maxManifestBytes) break
                                    out.write(buf, 0, n)
                                }
                                if (total in 8..maxManifestBytes) {
                                    manifestBytes = out.toByteArray()
                                }
                                break
                            }
                            zis.closeEntry()
                        }
                    }
                }
                manifestBytes?.let { BinaryXmlEditor.extractManifestInfo(it) }
            }.getOrNull()

            if (streamInfo != null) {
                val fileFallbackLabel = displayName
                    .removeSuffix(".apk")
                    .removeSuffix(".APK")
                    .trim()
                val resolvedLabel = streamInfo.label
                    .takeIf { it.isNotBlank() && !it.startsWith("@") }
                    ?: fileFallbackLabel.ifBlank { streamInfo.packageName }
                return@withContext SourceApkInfo(
                    packageName = streamInfo.packageName,
                    label = resolvedLabel,
                    versionName = streamInfo.versionName,
                    versionCode = streamInfo.versionCode,
                    sizeMb = if (sizeBytes > 0L) sizeBytes / (1024L * 1024L) else 0L,
                    isSplit = false
                )
            }

            // Fallback path for unusual APKs: only copy when file size is reasonable and storage allows
            val maxFallbackBytes = 180L * 1024L * 1024L
            val usableSpace = runCatching { context.cacheDir.usableSpace }.getOrDefault(0L)
            if (sizeBytes > maxFallbackBytes || (sizeBytes > 0L && usableSpace in 1 until (sizeBytes * 2L + 64L * 1024L * 1024L))) {
                return@withContext null
            }

            val tempDir = File(context.cacheDir, "apk_inspect_tmp").apply { mkdirs() }
            val tmpFile = File(tempDir, "inspect_${System.currentTimeMillis()}.apk")
            try {
                copyUriToFile(context, uri, tmpFile)
                val pm = context.packageManager
                val pkgInfo = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageArchiveInfo(tmpFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageArchiveInfo(tmpFile.absolutePath, 0)
                    }
                }.getOrNull() ?: return@withContext null
                val appInfo = pkgInfo.applicationInfo
                appInfo?.sourceDir = tmpFile.absolutePath
                appInfo?.publicSourceDir = tmpFile.absolutePath
                val label = appInfo?.let {
                    runCatching { pm.getApplicationLabel(it)?.toString() }.getOrNull()
                }.orEmpty()
                val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode.toInt()
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode
                }
                SourceApkInfo(
                    packageName = pkgInfo.packageName.orEmpty(),
                    label = label,
                    versionName = pkgInfo.versionName.orEmpty(),
                    versionCode = vCode,
                    sizeMb = tmpFile.length() / (1024L * 1024L),
                    isSplit = false
                )
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { tmpFile.delete() }
            }
        }

    suspend fun cloneApk(
        context: Context,
        sourceUri: Uri?,
        sourceAppPackage: String?,
        options: CloneOptions,
        onProgress: (String) -> Unit
    ): ApkInstallBatchResult = withContext(Dispatchers.IO) {
        val count = options.count.coerceIn(1, 20)
        val startIdx = options.startIndex.coerceIn(1, 999)
        val maxIdx = startIdx + count - 1
        val cleanPkgPrefix = options.packagePrefix.trim().trimEnd('.')
        if (!cleanPkgPrefix.matches(Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$"))) {
            return@withContext ApkInstallBatchResult(
                0,
                count,
                "รูปแบบชื่อแพ็กเกจไม่ถูกต้อง (ตัวอย่าง: com.roblox.clon)"
            )
        }

        val workDir = File(context.cacheDir, "apk_cloner_tmp").apply { mkdirs() }
        var copiedSource: File? = null
        val details = mutableListOf<String>()
        var succeeded = 0

        try {
            val sourceFile: File = when {
                sourceUri != null -> {
                    onProgress("กำลังคัดลอกไฟล์ APK ต้นฉบับ...")
                    val tmp = File(workDir, "src_${System.currentTimeMillis()}.apk")
                    copiedSource = tmp
                    val copyRes = runCatching { copyUriToFile(context, sourceUri, tmp) }
                    if (copyRes.isFailure) {
                        return@withContext ApkInstallBatchResult(
                            0,
                            count,
                            "อ่านไฟล์ APK ต้นฉบับไม่สำเร็จ: ${copyRes.exceptionOrNull()?.message}"
                        )
                    }
                    tmp
                }

                !sourceAppPackage.isNullOrBlank() -> {
                    val pm = context.packageManager
                    val info = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getApplicationInfo(sourceAppPackage, PackageManager.ApplicationInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getApplicationInfo(sourceAppPackage, 0)
                        }
                    }.getOrNull() ?: return@withContext ApkInstallBatchResult(
                        0,
                        count,
                        "ไม่พบแอปต้นฉบับ: $sourceAppPackage"
                    )
                    if (!info.splitSourceDirs.isNullOrEmpty()) {
                        return@withContext ApkInstallBatchResult(
                            0,
                            count,
                            "$sourceAppPackage เป็น Split APK — ตอนนี้รองรับเฉพาะไฟล์ .apk เดี่ยวครับ"
                        )
                    }
                    File(info.sourceDir).also {
                        if (!it.exists() || !it.canRead()) {
                            return@withContext ApkInstallBatchResult(0, count, "เข้าถึงไฟล์ APK ของ $sourceAppPackage ไม่ได้")
                        }
                    }
                }

                else -> return@withContext ApkInstallBatchResult(0, count, "กรุณาเลือกไฟล์ .apk หรือแอปต้นฉบับก่อน")
            }

            // Disk space guard (need ~3x APK size + 128 MB overhead for repack + signed output)
            val neededBytes = sourceFile.length() * 3L + MIN_FREE_OVERHEAD_BYTES
            val usableBytes = context.cacheDir.usableSpace
            if (usableBytes in 1 until neededBytes) {
                val needMb = neededBytes / (1024L * 1024L)
                val haveMb = usableBytes / (1024L * 1024L)
                return@withContext ApkInstallBatchResult(
                    0,
                    count,
                    "พื้นที่ว่างไม่พอสำหรับโคลน (ต้องใช้ ~$needMb MB, มีเหลือ $haveMb MB)"
                )
            }

            onProgress("กำลังเตรียมกุญแจเซ็นลายเซ็น APK...")
            val (privateKey, cert) = loadOrCreateSigningKey(context)
            val signerConfig = ApkSigner.SignerConfig.Builder("CERT", privateKey, listOf(cert)).build()

            // Inspect minSdk so apksig selects matching signature schemes
            val minSdk = runCatching {
                val pm = context.packageManager
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(sourceFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(sourceFile.absolutePath, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    pkgInfo?.applicationInfo?.minSdkVersion ?: 21
                } else {
                    21
                }
            }.getOrDefault(21).coerceIn(1, 24)

            for (offset in 0 until count) {
                val idx = startIdx + offset
                val newPkg = buildClonePackage(cleanPkgPrefix, idx, maxIdx)
                val newLabel = buildCloneLabel(options.appNamePrefix, idx, maxIdx)
                if (newPkg == context.packageName) {
                    details.add("$newPkg: ข้าม (ชนกับแอปหลัก Ice Cream)")
                    continue
                }
                val unsignedFile = File(workDir, "unsigned_${idx}_${System.currentTimeMillis()}.apk")
                val signedFile = File(workDir, "signed_${idx}_${System.currentTimeMillis()}.apk")
                try {
                    onProgress("[${offset + 1}/$count] กำลังแก้ Manifest → $newPkg")
                    val patchConfig = ManifestPatchConfig(
                        newPackageName = newPkg,
                        newAppLabel = newLabel,
                        newVersionName = options.versionName.trim(),
                        newVersionCode = options.versionCode,
                        enableFreeform = options.enableFreeform,
                        freeformWidthDp = options.freeformWidthDp,
                        freeformHeightDp = options.freeformHeightDp,
                        disableTrackingComponents = options.disableTrackingComponents
                    )
                    val patchRes = repackUnsignedApk(
                        sourceApk = sourceFile,
                        unsignedOut = unsignedFile,
                        patchConfig = patchConfig,
                        arm64Only = options.arm64Only
                    )

                    onProgress("[${offset + 1}/$count] กำลังเซ็นลายเซ็น APK (v1/v2/v3) → $newPkg")
                    ApkSigner.Builder(listOf(signerConfig))
                        .setInputApk(unsignedFile)
                        .setOutputApk(signedFile)
                        .setMinSdkVersion(minSdk)
                        .setV1SigningEnabled(true)
                        .setV2SigningEnabled(true)
                        .setV3SigningEnabled(true)
                        .build()
                        .sign()

                    // Remove unsigned copy immediately to minimize peak storage
                    runCatching { unsignedFile.delete() }

                    val extraNote = buildList {
                        if (patchRes.authoritiesRewritten > 0) add("auth:${patchRes.authoritiesRewritten}")
                        if (patchRes.componentsDisabled > 0) add("ปิดตัวเสริม:${patchRes.componentsDisabled}")
                    }.joinToString(", ")

                    if (options.installViaRoot) {
                        onProgress("[${offset + 1}/$count] กำลังติดตั้ง $newPkg ผ่าน Root...")
                        ApkInstallerHelper.installLocalApkViaRoot(
                            context = context,
                            apkFile = signedFile,
                            label = "$newLabel ($newPkg)",
                            uninstallBeforeInstall = options.uninstallIfExists,
                            onProgress = onProgress
                        ).onSuccess { msg ->
                            succeeded++
                            details.add(if (extraNote.isNotBlank()) "$msg [$extraNote]" else msg)
                        }.onFailure { err ->
                            details.add(err.message ?: "$newPkg: ติดตั้งไม่สำเร็จ")
                        }
                    } else {
                        val fileName = "${newPkg}.apk"
                        onProgress("[${offset + 1}/$count] กำลังบันทึก $fileName ลง Downloads...")
                        val saveRes = saveApkToDownloads(context, signedFile, fileName)
                        saveRes.onSuccess { dest ->
                            succeeded++
                            details.add("บันทึกแล้ว: $dest" + if (extraNote.isNotBlank()) " [$extraNote]" else "")
                        }.onFailure { err ->
                            details.add("$newPkg: บันทึกไฟล์ไม่สำเร็จ (${err.message})")
                        }
                    }
                } catch (t: Throwable) {
                    details.add("$newPkg: ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    runCatching { unsignedFile.delete() }
                    runCatching { signedFile.delete() }
                }
            }
        } finally {
            runCatching { copiedSource?.delete() }
            runCatching { workDir.deleteRecursively() }
        }

        val actionWord = if (options.installViaRoot) "โคลนและติดตั้ง" else "โคลนและบันทึกไฟล์"
        val summary = if (succeeded == count) {
            "${actionWord}สำเร็จ $succeeded/$count ตัว"
        } else {
            val firstErr = details.firstOrNull { !it.contains("สำเร็จ") && !it.contains("บันทึกแล้ว") }.orEmpty()
            "${actionWord}สำเร็จ $succeeded/$count ตัว" + if (firstErr.isNotBlank()) " ($firstErr)" else ""
        }
        ApkInstallBatchResult(succeeded, count, summary, details)
    }

    private fun repackUnsignedApk(
        sourceApk: File,
        unsignedOut: File,
        patchConfig: ManifestPatchConfig,
        arm64Only: Boolean
    ): ManifestPatchResult {
        var patchResult: ManifestPatchResult? = null
        val buf = ByteArray(64 * 1024)
        ZipFile(sourceApk).use { zip ->
            val allEntries = zip.entries().toList()
            val hasArm64 = allEntries.any { it.name.startsWith("lib/arm64-v8a/") }
            val shouldFilterAbi = arm64Only && hasArm64

            ZipOutputStream(FileOutputStream(unsignedOut)).use { zos ->
                for (entry in allEntries) {
                    val name = entry.name
                    if (entry.isDirectory) continue
                    if (isOldSignatureEntry(name)) continue
                    if (shouldFilterAbi && isOtherAbiEntry(name)) continue

                    if (name == "AndroidManifest.xml") {
                        val rawManifest = zip.getInputStream(entry).use { it.readBytes() }
                        val patched = BinaryXmlEditor.patchManifest(rawManifest, patchConfig)
                        patchResult = patched
                        val outEntry = ZipEntry("AndroidManifest.xml").apply {
                            method = ZipEntry.DEFLATED
                            time = entry.time
                        }
                        zos.putNextEntry(outEntry)
                        zos.write(patched.bytes)
                        zos.closeEntry()
                        continue
                    }

                    val forceStored = name == "resources.arsc" || entry.method == ZipEntry.STORED
                    if (forceStored) {
                        // Compute CRC32 and exact size via streaming pass without loading giant libs into RAM
                        val crc = CRC32()
                        var totalSize = 0L
                        zip.getInputStream(entry).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                crc.update(buf, 0, n)
                                totalSize += n
                            }
                        }
                        val outEntry = ZipEntry(name).apply {
                            method = ZipEntry.STORED
                            size = totalSize
                            compressedSize = totalSize
                            this.crc = crc.value
                            time = entry.time
                        }
                        zos.putNextEntry(outEntry)
                        zip.getInputStream(entry).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                zos.write(buf, 0, n)
                            }
                        }
                        zos.closeEntry()
                    } else {
                        val outEntry = ZipEntry(name).apply {
                            method = ZipEntry.DEFLATED
                            time = entry.time
                        }
                        zos.putNextEntry(outEntry)
                        zip.getInputStream(entry).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                zos.write(buf, 0, n)
                            }
                        }
                        zos.closeEntry()
                    }
                }
            }
        }
        return patchResult ?: error("ไม่พบไฟล์ AndroidManifest.xml ภายใน APK ต้นฉบับ")
    }

    private fun isOldSignatureEntry(name: String): Boolean {
        if (!name.startsWith("META-INF/")) return false
        val upper = name.substringAfter("META-INF/").uppercase(Locale.ROOT)
        if (upper.contains("/")) return false
        return upper == "MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC") ||
            upper.startsWith("SIG-")
    }

    private fun isOtherAbiEntry(name: String): Boolean {
        if (!name.startsWith("lib/")) return false
        val abi = name.removePrefix("lib/").substringBefore('/')
        return abi.isNotEmpty() && abi != "arm64-v8a"
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        val buf = ByteArray(64 * 1024)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_SOURCE_APK_BYTES) {
                        error("ไฟล์ APK ใหญ่เกิน 700 MB")
                    }
                    output.write(buf, 0, n)
                }
            }
        } ?: error("ไม่สามารถเปิดอ่านไฟล์ APK ที่เลือกได้")
    }

    private fun saveApkToDownloads(context: Context, signedApk: File, fileName: String): Result<String> =
        runCatching {
            val buf = ByteArray(64 * 1024)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/IceCreamClones")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("สร้างไฟล์ใน Downloads ไม่สำเร็จ")
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        FileInputStream(signedApk).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: error("เขียนไฟล์ลง Downloads ไม่ได้")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    throw e
                }
                "Downloads/IceCreamClones/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "IceCreamClones"
                ).apply { mkdirs() }
                val dest = File(dir, fileName)
                FileInputStream(signedApk).use { input ->
                    FileOutputStream(dest).use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                dest.absolutePath
            }
        }

    // ---- Pure-Kotlin RSA-2048 + Self-Signed X.509v3 Certificate Generator ----

    private fun loadOrCreateSigningKey(context: Context): Pair<PrivateKey, X509Certificate> {
        val dir = File(context.filesDir, "cloner_keys").apply { mkdirs() }
        val keyFile = File(dir, "cloner_key.pk8")
        val certFile = File(dir, "cloner_cert.der")
        if (keyFile.exists() && certFile.exists()) {
            val loaded = runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                priv to cert
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val pair = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509V3(pair.public.encoded, pair.private)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        runCatching {
            keyFile.writeBytes(pair.private.encoded)
            keyFile.setReadable(true, true)
            keyFile.setWritable(true, true)
            certFile.writeBytes(certDer)
            certFile.setReadable(true, true)
            certFile.setWritable(true, true)
        }
        return pair.private to cert
    }

    private fun buildSelfSignedX509V3(spkiDer: ByteArray, privateKey: PrivateKey): ByteArray {
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val sigAlgId = derSeq(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)), // sha256WithRSAEncryption
            derNull()
        )
        val name = derSeq(
            derSet(derSeq(derOid(byteArrayOf(0x55, 0x04, 0x03)), derUtf8String("IceCream Cloner"))), // CN
            derSet(derSeq(derOid(byteArrayOf(0x55, 0x04, 0x0A)), derUtf8String("IceCream"))) // O
        )
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.add(Calendar.DAY_OF_MONTH, -1)
        val notBefore = derTime(cal.time)
        cal.add(Calendar.YEAR, 25)
        val notAfter = derTime(cal.time)
        val validity = derSeq(notBefore, notAfter)

        val version = derTagged(0xA0, derInteger(BigInteger.valueOf(2))) // v3
        val tbs = derSeq(
            version,
            derInteger(serial),
            sigAlgId,
            name,
            validity,
            name,
            spkiDer
        )
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(tbs)
        val sigBytes = signer.sign()
        return derSeq(tbs, sigAlgId, derBitString(sigBytes))
    }

    private fun derLength(len: Int): ByteArray {
        if (len < 128) return byteArrayOf(len.toByte())
        val tmp = ByteArrayOutputStream()
        var v = len
        while (v > 0) {
            tmp.write(v and 0xFF)
            v = v ushr 8
        }
        val rev = tmp.toByteArray().reversedArray()
        return byteArrayOf((0x80 or rev.size).toByte()) + rev
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        out.write(derLength(content.size))
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return derWrap(0x30, out.toByteArray())
    }

    private fun derSet(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return derWrap(0x31, out.toByteArray())
    }

    private fun derTagged(tag: Int, content: ByteArray): ByteArray = derWrap(tag, content)

    private fun derOid(bytes: ByteArray): ByteArray = derWrap(0x06, bytes)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())

    private fun derUtf8String(value: String): ByteArray = derWrap(0x0C, value.toByteArray(StandardCharsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray = derWrap(0x03, byteArrayOf(0x00) + bytes)

    private fun derTime(date: Date): ByteArray {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = date }
        val year = cal.get(Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derWrap(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derWrap(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }
    }
}
