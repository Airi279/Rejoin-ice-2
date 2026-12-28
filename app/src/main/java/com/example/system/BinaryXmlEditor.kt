package com.example.system

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class ManifestPatchConfig(
    val newPackageName: String,
    val newAppLabel: String = "",
    val newVersionName: String = "",
    val newVersionCode: Int? = null,
    val enableFreeform: Boolean = true,
    val freeformWidthDp: Int = 640,
    val freeformHeightDp: Int = 360,
    val disableTrackingComponents: Boolean = true
)

data class ManifestPatchResult(
    val bytes: ByteArray,
    val originalPackage: String,
    val authoritiesRewritten: Int,
    val componentsDisabled: Int,
    val permissionsRewritten: Int
)

data class ManifestBasicInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Int
)

/**
 * Pure-Kotlin Android Binary XML (AXML) editor for AndroidManifest.xml.
 * Supports UTF-8 and UTF-16 string pools, preserves styles, keeps resource-mapped
 * framework attribute strings in the leading prefix, sorts attributes by ascending
 * resource ID, and updates idIndex/classIndex/styleIndex accurately.
 */
object BinaryXmlEditor {

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_END_NAMESPACE_TYPE = 0x0101
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103
    private const val RES_XML_CDATA_TYPE = 0x0104

    private const val STRING_POOL_UTF8_FLAG = 1 shl 8
    private const val ANDROID_NS_URI = "http://schemas.android.com/apk/res/android"

    private const val TYPE_STRING = 0x03
    private const val TYPE_DIMENSION = 0x05
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_BOOLEAN = 0x12

    // Verified AOSP android.R.attr resource IDs
    private const val ATTR_LABEL = 0x01010001
    private const val ATTR_NAME = 0x01010003
    private const val ATTR_PERMISSION = 0x01010006
    private const val ATTR_READ_PERMISSION = 0x01010007
    private const val ATTR_WRITE_PERMISSION = 0x01010008
    private const val ATTR_ENABLED = 0x0101000e
    private const val ATTR_AUTHORITIES = 0x01010018
    private const val ATTR_TARGET_ACTIVITY = 0x01010202
    private const val ATTR_VERSION_CODE = 0x0101021b
    private const val ATTR_VERSION_NAME = 0x0101021c
    private const val ATTR_MIN_WIDTH = 0x0101013f
    private const val ATTR_MIN_HEIGHT = 0x01010140
    private const val ATTR_DEFAULT_WIDTH = 0x010104f4
    private const val ATTR_DEFAULT_HEIGHT = 0x010104f5
    private const val ATTR_RESIZEABLE_ACTIVITY = 0x010104f6
    private const val ATTR_SHARED_USER_ID = 0x0101000b

    private val TRACKING_COMPONENT_PREFIXES = listOf(
        "com.google.firebase.analytics.",
        "com.google.firebase.crashlytics.",
        "com.google.firebase.messaging.",
        "com.google.firebase.iid.",
        "com.google.firebase.perf.",
        "com.google.android.gms.measurement.",
        "com.google.android.gms.ads.",
        "com.google.android.gms.analytics.",
        "com.appsflyer.",
        "com.adjust.sdk.",
        "com.onesignal.",
        "com.bugsnag.",
        "io.sentry.",
        "com.amplitude.",
        "com.mixpanel.",
        "io.branch.",
        "com.facebook.appevents.",
        "com.unity3d.ads.",
        "com.applovin.",
        "com.ironsource.",
        "com.flurry.",
        "com.braze.",
        "com.appboy."
    )

    private class XmlAttr(
        var ns: Int,
        var name: Int,
        var rawValue: Int,
        var valueType: Int,
        var valueData: Int
    )

    private sealed class XmlChunk(val type: Int, val lineNumber: Int, var comment: Int) {
        class StartNamespace(line: Int, comment: Int, var prefix: Int, var uri: Int) :
            XmlChunk(RES_XML_START_NAMESPACE_TYPE, line, comment)

        class EndNamespace(line: Int, comment: Int, var prefix: Int, var uri: Int) :
            XmlChunk(RES_XML_END_NAMESPACE_TYPE, line, comment)

        class StartElement(
            line: Int,
            comment: Int,
            var ns: Int,
            var name: Int,
            var idIndex: Int,
            var classIndex: Int,
            var styleIndex: Int,
            val attrs: MutableList<XmlAttr>
        ) : XmlChunk(RES_XML_START_ELEMENT_TYPE, line, comment)

        class EndElement(line: Int, comment: Int, var ns: Int, var name: Int) :
            XmlChunk(RES_XML_END_ELEMENT_TYPE, line, comment)

        class Cdata(
            line: Int,
            comment: Int,
            var data: Int,
            var typedSize: Short,
            var typedRes0: Byte,
            var typedType: Byte,
            var typedData: Int
        ) : XmlChunk(RES_XML_CDATA_TYPE, line, comment)
    }

    private class MutablePool(
        initialStrings: List<String>,
        initialResIds: List<Int>,
        val styles: List<IntArray>
    ) {
        // Indices [0 .. resIds.size - 1] correspond 1-to-1 with resIds
        private val resNames = mutableListOf<String>()
        private val resIds = mutableListOf<Int>()
        private val otherStrings = mutableListOf<String>()
        private val otherLookup = HashMap<String, Int>()
        private val resIdLookup = HashMap<Int, Int>()
        val oldToNew = IntArray(initialStrings.size)

        init {
            val resCount = minOf(initialResIds.size, initialStrings.size)
            for (i in 0 until resCount) {
                resNames.add(initialStrings[i])
                resIds.add(initialResIds[i])
                resIdLookup.putIfAbsent(initialResIds[i], i)
            }
            for (i in resCount until initialStrings.size) {
                val s = initialStrings[i]
                otherStrings.add(s)
                otherLookup.putIfAbsent(s, i - resCount)
            }
            for (i in initialStrings.indices) {
                oldToNew[i] = i
            }
        }

        val initialStringsCount: Int = initialStrings.size

        fun stringAtOriginal(oldIdx: Int, original: List<String>): String =
            if (oldIdx in original.indices) original[oldIdx] else ""

        /** Represents strings in a unified working space (resPrefix indexed 0..resCount-1, others resCount..). */
        private val workingStrings = initialStrings.toMutableList()
        private val workingLookup = HashMap<String, Int>().apply {
            initialStrings.forEachIndexed { idx, s -> putIfAbsent(s, idx) }
        }
        private val addedResAttrs = LinkedHashMap<Int, String>()

        fun intern(value: String): Int {
            val existing = workingLookup[value]
            if (existing != null) return existing
            val idx = workingStrings.size
            workingStrings.add(value)
            workingLookup[value] = idx
            return idx
        }

        fun ensureResAttr(name: String, resId: Int): Int {
            val existingResSlot = resIdLookup[resId]
            if (existingResSlot != null) return existingResSlot
            // Reserve as negative marker token resolved during finalization
            val existingToken = addedResAttrs.entries.indexOfFirst { it.key == resId }
            if (existingToken >= 0) {
                return -(existingToken + 100)
            }
            addedResAttrs[resId] = name
            val tokenIdx = addedResAttrs.size - 1
            return -(tokenIdx + 100)
        }

        fun getWorkingString(idx: Int): String =
            if (idx in workingStrings.indices) workingStrings[idx] else ""

        fun getResIdForWorkingIndex(idx: Int): Int = when {
            idx in resIds.indices -> resIds[idx]
            idx <= -100 -> {
                val tokenIdx = (-idx) - 100
                addedResAttrs.keys.elementAtOrNull(tokenIdx) ?: 0
            }
            else -> 0
        }

        fun isResAttr(idx: Int): Boolean = getResIdForWorkingIndex(idx) != 0

        data class FinalizedPool(
            val strings: List<String>,
            val resIds: IntArray,
            val styles: List<IntArray>,
            val remap: (Int) -> Int
        )

        fun finalizePool(): FinalizedPool {
            val oldResCount = resIds.size
            val newStrings = ArrayList<String>(workingStrings.size + addedResAttrs.size)
            val newResIds = ArrayList<Int>(oldResCount + addedResAttrs.size)

            // 1. Existing resource-mapped prefix
            for (i in 0 until oldResCount) {
                newStrings.add(workingStrings[i])
                newResIds.add(resIds[i])
            }
            // 2. Newly added framework attributes
            val addedStart = newStrings.size
            addedResAttrs.forEach { (rid, attrName) ->
                newStrings.add(attrName)
                newResIds.add(rid)
            }
            val addedCount = addedResAttrs.size
            // 3. Remaining non-resource-mapped strings
            for (i in oldResCount until workingStrings.size) {
                newStrings.add(workingStrings[i])
            }

            val remapFn: (Int) -> Int = { idx ->
                when {
                    idx < -1 && idx <= -100 -> addedStart + ((-idx) - 100)
                    idx < 0 -> idx
                    idx < oldResCount -> idx
                    idx < workingStrings.size -> idx + addedCount
                    else -> -1
                }
            }

            val remappedStyles = styles.map { arr ->
                val copy = arr.copyOf()
                var p = 0
                while (p + 2 < copy.size && copy[p] != -1) {
                    copy[p] = remapFn(copy[p])
                    p += 3
                }
                copy
            }

            return FinalizedPool(
                strings = newStrings,
                resIds = newResIds.toIntArray(),
                styles = remappedStyles,
                remap = remapFn
            )
        }
    }

    fun extractOriginalPackage(rawBytes: ByteArray): String? =
        extractManifestInfo(rawBytes)?.packageName

    fun extractManifestInfo(rawBytes: ByteArray): ManifestBasicInfo? {
        return runCatching {
            val parsed = parseAxml(rawBytes)
            val strings = parsed.strings
            val resIds = parsed.resIds

            fun readStringAttr(elem: XmlChunk.StartElement, nsUriMatchesAndroid: Boolean, name: String, resId: Int?): String? {
                val attr = elem.attrs.firstOrNull { a ->
                    val nsOk = if (nsUriMatchesAndroid) {
                        a.ns >= 0 && strings.getOrNull(a.ns) == ANDROID_NS_URI
                    } else {
                        a.ns == -1
                    }
                    if (!nsOk) return@firstOrNull false
                    val matchesRes = resId != null && a.name in resIds.indices && resIds[a.name] == resId
                    val matchesName = a.name in strings.indices && strings[a.name] == name
                    matchesRes || matchesName
                } ?: return null
                return when {
                    attr.valueType == TYPE_STRING && attr.valueData in strings.indices -> strings[attr.valueData]
                    attr.rawValue in strings.indices -> strings[attr.rawValue]
                    else -> null
                }
            }

            fun readIntAttr(elem: XmlChunk.StartElement, name: String, resId: Int): Int {
                val attr = elem.attrs.firstOrNull { a ->
                    val nsOk = a.ns >= 0 && strings.getOrNull(a.ns) == ANDROID_NS_URI
                    if (!nsOk) return@firstOrNull false
                    val matchesRes = a.name in resIds.indices && resIds[a.name] == resId
                    val matchesName = a.name in strings.indices && strings[a.name] == name
                    matchesRes || matchesName
                } ?: return 0
                return if (attr.valueType == TYPE_INT_DEC) attr.valueData else 0
            }

            val manifest = parsed.chunks.firstOrNull {
                it is XmlChunk.StartElement && strings.getOrNull(it.name) == "manifest"
            } as? XmlChunk.StartElement ?: return null

            val pkg = readStringAttr(manifest, nsUriMatchesAndroid = false, name = "package", resId = null)
                ?.trim().orEmpty()
            if (pkg.isEmpty()) return null

            val versionName = readStringAttr(manifest, nsUriMatchesAndroid = true, name = "versionName", resId = ATTR_VERSION_NAME).orEmpty()
            val versionCode = readIntAttr(manifest, name = "versionCode", resId = ATTR_VERSION_CODE)

            val appElem = parsed.chunks.firstOrNull {
                it is XmlChunk.StartElement && strings.getOrNull(it.name) == "application"
            } as? XmlChunk.StartElement
            val literalLabel = appElem?.let {
                readStringAttr(it, nsUriMatchesAndroid = true, name = "label", resId = ATTR_LABEL)
            }?.trim().orEmpty()

            ManifestBasicInfo(
                packageName = pkg,
                label = literalLabel,
                versionName = versionName,
                versionCode = versionCode
            )
        }.getOrNull()
    }

    fun patchManifest(rawBytes: ByteArray, config: ManifestPatchConfig): ManifestPatchResult {
        val parsed = parseAxml(rawBytes)
        val originalStrings = parsed.strings
        val pool = MutablePool(originalStrings, parsed.resIds, parsed.styles)
        val chunks = parsed.chunks.toMutableList()

        // Find original android namespace URI string index
        var androidNsIdx = -1
        for (c in chunks) {
            if (c is XmlChunk.StartNamespace && originalStrings.getOrNull(c.uri) == ANDROID_NS_URI) {
                androidNsIdx = c.uri
                break
            }
        }
        if (androidNsIdx == -1) {
            androidNsIdx = pool.intern(ANDROID_NS_URI)
        }

        // Locate original package name
        val manifestElem = chunks.firstOrNull {
            it is XmlChunk.StartElement && originalStrings.getOrNull(it.name) == "manifest"
        } as? XmlChunk.StartElement
            ?: error("ไม่พบแท็ก <manifest> ใน AndroidManifest.xml")

        val pkgAttr = manifestElem.attrs.firstOrNull {
            it.ns == -1 && originalStrings.getOrNull(it.name) == "package"
        } ?: error("ไม่พบแอตทริบิวต์ package ใน AndroidManifest.xml")

        val origPkg = when {
            pkgAttr.valueType == TYPE_STRING -> originalStrings.getOrNull(pkgAttr.valueData).orEmpty()
            else -> originalStrings.getOrNull(pkgAttr.rawValue).orEmpty()
        }.trim()
        require(origPkg.isNotEmpty()) { "ชื่อแพ็กเกจต้นฉบับว่างเปล่า" }

        val newPkg = config.newPackageName.trim()
        require(newPkg.matches(Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$"))) {
            "รูปแบบชื่อแพ็กเกจไม่ถูกต้อง: $newPkg"
        }

        // Helper functions for attributes
        fun attrName(attr: XmlAttr): String {
            val resId = pool.getResIdForWorkingIndex(attr.name)
            return if (attr.name >= 0) pool.getWorkingString(attr.name) else resId.toString()
        }

        fun getAttrString(elem: XmlChunk.StartElement, ns: Int, name: String, resId: Int? = null): String? {
            val attr = elem.attrs.firstOrNull { a ->
                a.ns == ns && (
                    (resId != null && pool.getResIdForWorkingIndex(a.name) == resId) ||
                        (a.name >= 0 && pool.getWorkingString(a.name) == name)
                    )
            } ?: return null
            return when {
                attr.valueType == TYPE_STRING && attr.valueData >= 0 -> pool.getWorkingString(attr.valueData)
                attr.rawValue >= 0 -> pool.getWorkingString(attr.rawValue)
                else -> null
            }
        }

        fun setStringAttr(elem: XmlChunk.StartElement, ns: Int, name: String, resId: Int?, value: String) {
            val strIdx = pool.intern(value)
            val existing = elem.attrs.firstOrNull { a ->
                a.ns == ns && (
                    (resId != null && pool.getResIdForWorkingIndex(a.name) == resId) ||
                        (a.name >= 0 && pool.getWorkingString(a.name) == name)
                    )
            }
            if (existing != null) {
                existing.rawValue = strIdx
                existing.valueType = TYPE_STRING
                existing.valueData = strIdx
            } else {
                val nameIdx = if (ns == androidNsIdx && resId != null) {
                    pool.ensureResAttr(name, resId)
                } else {
                    pool.intern(name)
                }
                elem.attrs.add(XmlAttr(ns, nameIdx, strIdx, TYPE_STRING, strIdx))
            }
        }

        fun setBoolAttr(elem: XmlChunk.StartElement, name: String, resId: Int, value: Boolean) {
            val intVal = if (value) -1 else 0
            val existing = elem.attrs.firstOrNull { a ->
                a.ns == androidNsIdx && (
                    pool.getResIdForWorkingIndex(a.name) == resId ||
                        (a.name >= 0 && pool.getWorkingString(a.name) == name)
                    )
            }
            if (existing != null) {
                existing.rawValue = -1
                existing.valueType = TYPE_INT_BOOLEAN
                existing.valueData = intVal
            } else {
                val nameIdx = pool.ensureResAttr(name, resId)
                elem.attrs.add(XmlAttr(androidNsIdx, nameIdx, -1, TYPE_INT_BOOLEAN, intVal))
            }
        }

        fun setIntAttr(elem: XmlChunk.StartElement, name: String, resId: Int, value: Int) {
            val existing = elem.attrs.firstOrNull { a ->
                a.ns == androidNsIdx && (
                    pool.getResIdForWorkingIndex(a.name) == resId ||
                        (a.name >= 0 && pool.getWorkingString(a.name) == name)
                    )
            }
            if (existing != null) {
                existing.rawValue = -1
                existing.valueType = TYPE_INT_DEC
                existing.valueData = value
            } else {
                val nameIdx = pool.ensureResAttr(name, resId)
                elem.attrs.add(XmlAttr(androidNsIdx, nameIdx, -1, TYPE_INT_DEC, value))
            }
        }

        fun qualifyClassName(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return raw
            return when {
                trimmed.startsWith(".") -> "$origPkg$trimmed"
                !trimmed.contains(".") -> "$origPkg.$trimmed"
                else -> trimmed
            }
        }

        fun rewritePermissionIfScoped(raw: String): Pair<String, Boolean> {
            val trimmed = raw.trim()
            return if (trimmed.startsWith("$origPkg.")) {
                "$newPkg.${trimmed.removePrefix("$origPkg.")}" to true
            } else {
                raw to false
            }
        }

        fun isTrackingComponent(className: String): Boolean {
            val lower = className.lowercase()
            if (lower.contains("fileprovider") || lower.contains("roblox") || lower.contains("billing") || lower.contains("auth")) {
                return false
            }
            return TRACKING_COMPONENT_PREFIXES.any { lower.startsWith(it) }
        }

        var authoritiesRewritten = 0
        var componentsDisabled = 0
        var permissionsRewritten = 0

        // 1. Update <manifest>
        setStringAttr(manifestElem, -1, "package", null, newPkg)
        if (config.newVersionName.isNotBlank()) {
            setStringAttr(manifestElem, androidNsIdx, "versionName", ATTR_VERSION_NAME, config.newVersionName.trim())
        }
        if (config.newVersionCode != null && config.newVersionCode > 0) {
            setIntAttr(manifestElem, "versionCode", ATTR_VERSION_CODE, config.newVersionCode)
        }
        // Remove sharedUserId so cloned package never fails with INSTALL_FAILED_SHARED_USER_INCOMPATIBLE
        manifestElem.attrs.removeAll { a ->
            a.ns == androidNsIdx && (
                pool.getResIdForWorkingIndex(a.name) == ATTR_SHARED_USER_ID ||
                    (a.name >= 0 && pool.getWorkingString(a.name) == "sharedUserId")
                )
        }

        // 2. Walk chunks with element stack to track launcher activities & existing <layout> tags
        data class ActivityMeta(
            val startChunk: XmlChunk.StartElement,
            var hasMainAction: Boolean = false,
            var hasLauncherCategory: Boolean = false,
            var hasLayoutChild: Boolean = false
        )

        val tagStack = ArrayDeque<String>()
        val activityStack = ArrayDeque<ActivityMeta>()
        val layoutInsertions = mutableListOf<Pair<XmlChunk.EndElement, XmlChunk.StartElement>>()

        for (chunk in chunks) {
            when (chunk) {
                is XmlChunk.StartElement -> {
                    val tag = if (chunk.name >= 0) pool.getWorkingString(chunk.name) else ""
                    val parentTag = tagStack.lastOrNull().orEmpty()

                    when (tag) {
                        "application" -> {
                            if (config.newAppLabel.isNotBlank()) {
                                setStringAttr(chunk, androidNsIdx, "label", ATTR_LABEL, config.newAppLabel.trim())
                            }
                            if (config.enableFreeform) {
                                setBoolAttr(chunk, "resizeableActivity", ATTR_RESIZEABLE_ACTIVITY, true)
                            }
                            getAttrString(chunk, androidNsIdx, "permission", ATTR_PERMISSION)?.let { perm ->
                                val (rewritten, changed) = rewritePermissionIfScoped(perm)
                                if (changed) {
                                    setStringAttr(chunk, androidNsIdx, "permission", ATTR_PERMISSION, rewritten)
                                    permissionsRewritten++
                                }
                            }
                        }

                        "permission", "uses-permission", "uses-permission-sdk-23", "permission-tree", "permission-group" -> {
                            getAttrString(chunk, androidNsIdx, "name", ATTR_NAME)?.let { perm ->
                                val (rewritten, changed) = rewritePermissionIfScoped(perm)
                                if (changed) {
                                    setStringAttr(chunk, androidNsIdx, "name", ATTR_NAME, rewritten)
                                    permissionsRewritten++
                                }
                            }
                        }

                        "activity", "activity-alias" -> {
                            val rawName = getAttrString(chunk, androidNsIdx, "name", ATTR_NAME)
                            if (!rawName.isNullOrBlank()) {
                                val qualified = qualifyClassName(rawName)
                                if (qualified != rawName) {
                                    setStringAttr(chunk, androidNsIdx, "name", ATTR_NAME, qualified)
                                }
                            }
                            if (tag == "activity-alias") {
                                val target = getAttrString(chunk, androidNsIdx, "targetActivity", ATTR_TARGET_ACTIVITY)
                                if (!target.isNullOrBlank()) {
                                    val qualified = qualifyClassName(target)
                                    if (qualified != target) {
                                        setStringAttr(chunk, androidNsIdx, "targetActivity", ATTR_TARGET_ACTIVITY, qualified)
                                    }
                                }
                            }
                            if (config.enableFreeform) {
                                setBoolAttr(chunk, "resizeableActivity", ATTR_RESIZEABLE_ACTIVITY, true)
                            }
                            getAttrString(chunk, androidNsIdx, "permission", ATTR_PERMISSION)?.let { perm ->
                                val (rewritten, changed) = rewritePermissionIfScoped(perm)
                                if (changed) {
                                    setStringAttr(chunk, androidNsIdx, "permission", ATTR_PERMISSION, rewritten)
                                    permissionsRewritten++
                                }
                            }
                            if (tag == "activity") {
                                activityStack.addLast(ActivityMeta(chunk))
                            }
                        }

                        "service", "receiver", "provider" -> {
                            val rawName = getAttrString(chunk, androidNsIdx, "name", ATTR_NAME).orEmpty()
                            val qualified = if (rawName.isNotBlank()) qualifyClassName(rawName) else rawName
                            if (rawName.isNotBlank() && qualified != rawName) {
                                setStringAttr(chunk, androidNsIdx, "name", ATTR_NAME, qualified)
                            }

                            if (tag == "provider") {
                                val rawAuth = getAttrString(chunk, androidNsIdx, "authorities", ATTR_AUTHORITIES)
                                if (!rawAuth.isNullOrBlank()) {
                                    val updatedAuth = rawAuth.split(';').joinToString(";") { part ->
                                        val auth = part.trim()
                                        when {
                                            auth.isEmpty() -> auth
                                            auth == origPkg -> newPkg
                                            auth.startsWith("$origPkg.") -> "$newPkg.${auth.removePrefix("$origPkg.")}"
                                            auth.startsWith(origPkg) -> "$newPkg${auth.removePrefix(origPkg)}"
                                            else -> "$newPkg.$auth"
                                        }
                                    }
                                    if (updatedAuth != rawAuth) {
                                        setStringAttr(chunk, androidNsIdx, "authorities", ATTR_AUTHORITIES, updatedAuth)
                                        authoritiesRewritten++
                                    }
                                }
                            }

                            listOf(
                                Triple("permission", ATTR_PERMISSION, true),
                                Triple("readPermission", ATTR_READ_PERMISSION, false),
                                Triple("writePermission", ATTR_WRITE_PERMISSION, false)
                            ).forEach { (attrN, attrId, _) ->
                                getAttrString(chunk, androidNsIdx, attrN, attrId)?.let { perm ->
                                    val (rewritten, changed) = rewritePermissionIfScoped(perm)
                                    if (changed) {
                                        setStringAttr(chunk, androidNsIdx, attrN, attrId, rewritten)
                                        permissionsRewritten++
                                    }
                                }
                            }

                            if (config.disableTrackingComponents && qualified.isNotBlank() && isTrackingComponent(qualified)) {
                                setBoolAttr(chunk, "enabled", ATTR_ENABLED, false)
                                componentsDisabled++
                            }
                        }

                        "layout" -> {
                            if (parentTag == "activity") {
                                activityStack.lastOrNull()?.hasLayoutChild = true
                            }
                        }

                        "action" -> {
                            if (parentTag == "intent-filter") {
                                val actName = getAttrString(chunk, androidNsIdx, "name", ATTR_NAME)
                                if (actName == "android.intent.action.MAIN") {
                                    activityStack.lastOrNull()?.hasMainAction = true
                                }
                            }
                        }

                        "category" -> {
                            if (parentTag == "intent-filter") {
                                val catName = getAttrString(chunk, androidNsIdx, "name", ATTR_NAME)
                                if (catName == "android.intent.category.LAUNCHER") {
                                    activityStack.lastOrNull()?.hasLauncherCategory = true
                                }
                            }
                        }
                    }

                    tagStack.addLast(tag)
                }

                is XmlChunk.EndElement -> {
                    val tag = if (chunk.name >= 0) pool.getWorkingString(chunk.name) else ""
                    if (tagStack.isNotEmpty()) tagStack.removeLast()
                    if (tag == "activity" && activityStack.isNotEmpty()) {
                        val meta = activityStack.removeLast()
                        if (meta.hasMainAction && meta.hasLauncherCategory) {
                            if (config.newAppLabel.isNotBlank()) {
                                val existingLabel = meta.startChunk.attrs.firstOrNull { a ->
                                    a.ns == androidNsIdx && (
                                        pool.getResIdForWorkingIndex(a.name) == ATTR_LABEL ||
                                            (a.name >= 0 && pool.getWorkingString(a.name) == "label")
                                        )
                                }
                                if (existingLabel != null) {
                                    setStringAttr(meta.startChunk, androidNsIdx, "label", ATTR_LABEL, config.newAppLabel.trim())
                                }
                            }
                            if (config.enableFreeform && !meta.hasLayoutChild) {
                                layoutInsertions.add(chunk to meta.startChunk)
                            }
                        }
                    }
                }

                else -> Unit
            }
        }

        // Insert <layout ... /> before END_ELEMENT of launcher activities lacking one
        if (layoutInsertions.isNotEmpty()) {
            val layoutNameIdx = pool.intern("layout")
            val dw = config.freeformWidthDp.coerceIn(280, 1920)
            val dh = config.freeformHeightDp.coerceIn(200, 1080)
            val minW = minOf(240, dw)
            val minH = minOf(160, dh)
            fun dpComplex(dp: Int): Int = (dp shl 8) or 0x01 // COMPLEX_UNIT_DIP | COMPLEX_RADIX_23p0

            for ((endElem, _) in layoutInsertions) {
                val pos = chunks.indexOf(endElem)
                if (pos < 0) continue
                val layoutAttrs = mutableListOf(
                    XmlAttr(androidNsIdx, pool.ensureResAttr("minWidth", ATTR_MIN_WIDTH), -1, TYPE_DIMENSION, dpComplex(minW)),
                    XmlAttr(androidNsIdx, pool.ensureResAttr("minHeight", ATTR_MIN_HEIGHT), -1, TYPE_DIMENSION, dpComplex(minH)),
                    XmlAttr(androidNsIdx, pool.ensureResAttr("defaultWidth", ATTR_DEFAULT_WIDTH), -1, TYPE_DIMENSION, dpComplex(dw)),
                    XmlAttr(androidNsIdx, pool.ensureResAttr("defaultHeight", ATTR_DEFAULT_HEIGHT), -1, TYPE_DIMENSION, dpComplex(dh))
                )
                val startLayout = XmlChunk.StartElement(endElem.lineNumber, -1, -1, layoutNameIdx, 0, 0, 0, layoutAttrs)
                val endLayout = XmlChunk.EndElement(endElem.lineNumber, -1, -1, layoutNameIdx)
                chunks.add(pos, startLayout)
                chunks.add(pos + 1, endLayout)
            }
        }

        // 3. Finalize StringPool (resId-mapped prefix + newly added res attrs + other strings)
        val finalized = pool.finalizePool()
        val remap = finalized.remap

        // Remap all string indices and sort START_ELEMENT attributes by ascending resource ID
        for (chunk in chunks) {
            when (chunk) {
                is XmlChunk.StartNamespace -> {
                    chunk.comment = remap(chunk.comment)
                    chunk.prefix = remap(chunk.prefix)
                    chunk.uri = remap(chunk.uri)
                }

                is XmlChunk.EndNamespace -> {
                    chunk.comment = remap(chunk.comment)
                    chunk.prefix = remap(chunk.prefix)
                    chunk.uri = remap(chunk.uri)
                }

                is XmlChunk.StartElement -> {
                    val origIdAttr = if (chunk.idIndex in 1..chunk.attrs.size) chunk.attrs[chunk.idIndex - 1] else null
                    val origClassAttr = if (chunk.classIndex in 1..chunk.attrs.size) chunk.attrs[chunk.classIndex - 1] else null
                    val origStyleAttr = if (chunk.styleIndex in 1..chunk.attrs.size) chunk.attrs[chunk.styleIndex - 1] else null

                    chunk.comment = remap(chunk.comment)
                    chunk.ns = remap(chunk.ns)
                    chunk.name = remap(chunk.name)
                    chunk.attrs.forEach { a ->
                        a.ns = remap(a.ns)
                        a.name = remap(a.name)
                        a.rawValue = remap(a.rawValue)
                        if (a.valueType == TYPE_STRING) {
                            a.valueData = remap(a.valueData)
                        }
                    }

                    // Sort: resource-ID framework attributes ascending, then non-framework attrs preserving order
                    val indexed = chunk.attrs.withIndex().sortedWith(
                        compareBy(
                            { iv ->
                                val rid = if (iv.value.name in finalized.resIds.indices) finalized.resIds[iv.value.name] else 0
                                if (rid != 0) 0 else 1
                            },
                            { iv ->
                                val rid = if (iv.value.name in finalized.resIds.indices) finalized.resIds[iv.value.name] else 0
                                if (rid != 0) rid.toLong() and 0xFFFFFFFFL else iv.index.toLong()
                            }
                        )
                    )
                    chunk.attrs.clear()
                    indexed.forEach { chunk.attrs.add(it.value) }

                    chunk.idIndex = if (origIdAttr != null) chunk.attrs.indexOfFirst { it === origIdAttr } + 1 else 0
                    chunk.classIndex = if (origClassAttr != null) chunk.attrs.indexOfFirst { it === origClassAttr } + 1 else 0
                    chunk.styleIndex = if (origStyleAttr != null) chunk.attrs.indexOfFirst { it === origStyleAttr } + 1 else 0
                }

                is XmlChunk.EndElement -> {
                    chunk.comment = remap(chunk.comment)
                    chunk.ns = remap(chunk.ns)
                    chunk.name = remap(chunk.name)
                }

                is XmlChunk.Cdata -> {
                    chunk.comment = remap(chunk.comment)
                    chunk.data = remap(chunk.data)
                    if (chunk.typedType.toInt() and 0xFF == TYPE_STRING) {
                        chunk.typedData = remap(chunk.typedData)
                    }
                }
            }
        }

        val outBytes = writeAxml(finalized, chunks)
        return ManifestPatchResult(
            bytes = outBytes,
            originalPackage = origPkg,
            authoritiesRewritten = authoritiesRewritten,
            componentsDisabled = componentsDisabled,
            permissionsRewritten = permissionsRewritten
        )
    }

    private data class ParsedAxml(
        val strings: List<String>,
        val resIds: List<Int>,
        val styles: List<IntArray>,
        val chunks: List<XmlChunk>
    )

    private fun parseAxml(data: ByteArray): ParsedAxml {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.short.toInt() and 0xFFFF
        val fileHeaderSize = buf.short.toInt() and 0xFFFF
        val fileSize = buf.int
        require(fileType == RES_XML_TYPE) { "ไม่ใช่ไฟล์ Android Binary XML" }
        require(fileHeaderSize >= 8 && fileSize <= data.size) { "ขนาดไฟล์ AndroidManifest.xml ไม่ถูกต้อง" }

        var pos = fileHeaderSize
        var strings: List<String> = emptyList()
        var resIds: List<Int> = emptyList()
        var styles: List<IntArray> = emptyList()
        val chunks = mutableListOf<XmlChunk>()

        while (pos + 8 <= fileSize) {
            buf.position(pos)
            val chunkType = buf.short.toInt() and 0xFFFF
            val headerSize = buf.short.toInt() and 0xFFFF
            val chunkSize = buf.int
            if (chunkSize < 8 || pos + chunkSize > fileSize) break

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    val stringCount = buf.int
                    val styleCount = buf.int
                    val flags = buf.int
                    val stringsStart = buf.int
                    val stylesStart = buf.int
                    val isUtf8 = (flags and STRING_POOL_UTF8_FLAG) != 0

                    val strOffsets = IntArray(stringCount) { buf.int }
                    val styleOffsets = IntArray(styleCount) { buf.int }

                    val poolStrings = ArrayList<String>(stringCount)
                    val baseStrPos = pos + stringsStart
                    for (i in 0 until stringCount) {
                        var p = baseStrPos + strOffsets[i]
                        if (isUtf8) {
                            val (_, next1) = readUtf8Len(data, p)
                            val (byteLen, next2) = readUtf8Len(data, next1)
                            p = next2
                            val safeLen = byteLen.coerceIn(0, (data.size - p).coerceAtLeast(0))
                            poolStrings.add(String(data, p, safeLen, StandardCharsets.UTF_8))
                        } else {
                            val (charLen, next) = readUtf16Len(data, p)
                            p = next
                            val byteLen = (charLen * 2).coerceIn(0, (data.size - p).coerceAtLeast(0))
                            poolStrings.add(String(data, p, byteLen, StandardCharsets.UTF_16LE))
                        }
                    }
                    strings = poolStrings

                    val parsedStyles = ArrayList<IntArray>(styleCount)
                    if (styleCount > 0 && stylesStart > 0) {
                        val baseStylePos = pos + stylesStart
                        for (i in 0 until styleCount) {
                            var sp = baseStylePos + styleOffsets[i]
                            val ints = mutableListOf<Int>()
                            while (sp + 4 <= pos + chunkSize) {
                                val v = buf.getInt(sp)
                                ints.add(v)
                                sp += 4
                                if (v == -1) break
                            }
                            parsedStyles.add(ints.toIntArray())
                        }
                    }
                    styles = parsedStyles
                }

                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - headerSize) / 4
                    val ids = ArrayList<Int>(count.coerceAtLeast(0))
                    buf.position(pos + headerSize)
                    for (i in 0 until count) {
                        ids.add(buf.int)
                    }
                    resIds = ids
                }

                RES_XML_START_NAMESPACE_TYPE -> {
                    val line = buf.int
                    val comment = buf.int
                    buf.position(pos + headerSize)
                    val prefix = buf.int
                    val uri = buf.int
                    chunks.add(XmlChunk.StartNamespace(line, comment, prefix, uri))
                }

                RES_XML_END_NAMESPACE_TYPE -> {
                    val line = buf.int
                    val comment = buf.int
                    buf.position(pos + headerSize)
                    val prefix = buf.int
                    val uri = buf.int
                    chunks.add(XmlChunk.EndNamespace(line, comment, prefix, uri))
                }

                RES_XML_START_ELEMENT_TYPE -> {
                    val line = buf.int
                    val comment = buf.int
                    buf.position(pos + headerSize)
                    val ns = buf.int
                    val name = buf.int
                    val attrStart = buf.short.toInt() and 0xFFFF
                    val attrSize = buf.short.toInt() and 0xFFFF
                    val attrCount = buf.short.toInt() and 0xFFFF
                    val idIndex = buf.short.toInt() and 0xFFFF
                    val classIndex = buf.short.toInt() and 0xFFFF
                    val styleIndex = buf.short.toInt() and 0xFFFF
                    val attrs = ArrayList<XmlAttr>(attrCount)
                    val attrsBase = pos + headerSize + attrStart
                    for (i in 0 until attrCount) {
                        val ap = attrsBase + i * attrSize
                        if (ap + 20 > pos + chunkSize) break
                        buf.position(ap)
                        val aNs = buf.int
                        val aName = buf.int
                        val aRaw = buf.int
                        buf.short // typedValue.size (always 8)
                        buf.get() // res0
                        val aType = buf.get().toInt() and 0xFF
                        val aData = buf.int
                        attrs.add(XmlAttr(aNs, aName, aRaw, aType, aData))
                    }
                    chunks.add(XmlChunk.StartElement(line, comment, ns, name, idIndex, classIndex, styleIndex, attrs))
                }

                RES_XML_END_ELEMENT_TYPE -> {
                    val line = buf.int
                    val comment = buf.int
                    buf.position(pos + headerSize)
                    val ns = buf.int
                    val name = buf.int
                    chunks.add(XmlChunk.EndElement(line, comment, ns, name))
                }

                RES_XML_CDATA_TYPE -> {
                    val line = buf.int
                    val comment = buf.int
                    buf.position(pos + headerSize)
                    val cData = buf.int
                    val tSize = buf.short
                    val tRes0 = buf.get()
                    val tType = buf.get()
                    val tData = buf.int
                    chunks.add(XmlChunk.Cdata(line, comment, cData, tSize, tRes0, tType, tData))
                }
            }
            pos += chunkSize
        }

        return ParsedAxml(strings, resIds, styles, chunks)
    }

    private fun writeAxml(pool: MutablePool.FinalizedPool, chunks: List<XmlChunk>): ByteArray {
        val bodyOut = ByteArrayOutputStream()

        // 1. StringPool (UTF-16LE for universal Android compatibility including Thai & Unicode)
        val strPoolBytes = encodeStringPoolUtf16(pool.strings, pool.styles)
        bodyOut.write(strPoolBytes)

        // 2. ResourceMap
        if (pool.resIds.isNotEmpty()) {
            val resChunkSize = 8 + pool.resIds.size * 4
            val resBuf = ByteBuffer.allocate(resChunkSize).order(ByteOrder.LITTLE_ENDIAN)
            resBuf.putShort(RES_XML_RESOURCE_MAP_TYPE.toShort())
            resBuf.putShort(8)
            resBuf.putInt(resChunkSize)
            pool.resIds.forEach { resBuf.putInt(it) }
            bodyOut.write(resBuf.array())
        }

        // 3. XML Node Chunks
        for (chunk in chunks) {
            when (chunk) {
                is XmlChunk.StartNamespace -> {
                    val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                    b.putShort(RES_XML_START_NAMESPACE_TYPE.toShort())
                    b.putShort(16)
                    b.putInt(24)
                    b.putInt(chunk.lineNumber)
                    b.putInt(chunk.comment)
                    b.putInt(chunk.prefix)
                    b.putInt(chunk.uri)
                    bodyOut.write(b.array())
                }

                is XmlChunk.EndNamespace -> {
                    val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                    b.putShort(RES_XML_END_NAMESPACE_TYPE.toShort())
                    b.putShort(16)
                    b.putInt(24)
                    b.putInt(chunk.lineNumber)
                    b.putInt(chunk.comment)
                    b.putInt(chunk.prefix)
                    b.putInt(chunk.uri)
                    bodyOut.write(b.array())
                }

                is XmlChunk.StartElement -> {
                    val size = 36 + chunk.attrs.size * 20
                    val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
                    b.putShort(RES_XML_START_ELEMENT_TYPE.toShort())
                    b.putShort(16)
                    b.putInt(size)
                    b.putInt(chunk.lineNumber)
                    b.putInt(chunk.comment)
                    b.putInt(chunk.ns)
                    b.putInt(chunk.name)
                    b.putShort(20) // attrStart
                    b.putShort(20) // attrSize
                    b.putShort(chunk.attrs.size.toShort())
                    b.putShort(chunk.idIndex.toShort())
                    b.putShort(chunk.classIndex.toShort())
                    b.putShort(chunk.styleIndex.toShort())
                    for (a in chunk.attrs) {
                        b.putInt(a.ns)
                        b.putInt(a.name)
                        b.putInt(a.rawValue)
                        b.putShort(8)
                        b.put(0)
                        b.put(a.valueType.toByte())
                        b.putInt(a.valueData)
                    }
                    bodyOut.write(b.array())
                }

                is XmlChunk.EndElement -> {
                    val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                    b.putShort(RES_XML_END_ELEMENT_TYPE.toShort())
                    b.putShort(16)
                    b.putInt(24)
                    b.putInt(chunk.lineNumber)
                    b.putInt(chunk.comment)
                    b.putInt(chunk.ns)
                    b.putInt(chunk.name)
                    bodyOut.write(b.array())
                }

                is XmlChunk.Cdata -> {
                    val b = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
                    b.putShort(RES_XML_CDATA_TYPE.toShort())
                    b.putShort(16)
                    b.putInt(28)
                    b.putInt(chunk.lineNumber)
                    b.putInt(chunk.comment)
                    b.putInt(chunk.data)
                    b.putShort(chunk.typedSize)
                    b.put(chunk.typedRes0)
                    b.put(chunk.typedType)
                    b.putInt(chunk.typedData)
                    bodyOut.write(b.array())
                }
            }
        }

        val bodyBytes = bodyOut.toByteArray()
        val totalSize = 8 + bodyBytes.size
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(RES_XML_TYPE.toShort())
        out.putShort(8)
        out.putInt(totalSize)
        out.put(bodyBytes)
        return out.array()
    }

    private fun encodeStringPoolUtf16(strings: List<String>, styles: List<IntArray>): ByteArray {
        val strData = ByteArrayOutputStream()
        val strOffsets = IntArray(strings.size)
        for (i in strings.indices) {
            strOffsets[i] = strData.size()
            val s = strings[i]
            val utf16Len = s.length
            if (utf16Len >= 0x8000) {
                val hi = ((utf16Len shr 16) and 0x7FFF) or 0x8000
                val lo = utf16Len and 0xFFFF
                strData.write(hi and 0xFF)
                strData.write((hi shr 8) and 0xFF)
                strData.write(lo and 0xFF)
                strData.write((lo shr 8) and 0xFF)
            } else {
                strData.write(utf16Len and 0xFF)
                strData.write((utf16Len shr 8) and 0xFF)
            }
            val bytes = s.toByteArray(StandardCharsets.UTF_16LE)
            strData.write(bytes)
            // Null terminator (2 bytes for UTF-16LE)
            strData.write(0)
            strData.write(0)
        }
        // Pad string data to 4-byte boundary
        while (strData.size() % 4 != 0) strData.write(0)

        val styleData = ByteArrayOutputStream()
        val styleOffsets = IntArray(styles.size)
        for (i in styles.indices) {
            styleOffsets[i] = styleData.size()
            val arr = styles[i]
            val sb = ByteBuffer.allocate(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            arr.forEach { sb.putInt(it) }
            styleData.write(sb.array())
        }
        if (styles.isNotEmpty()) {
            // Standard trailing terminator pair for style pool
            styleData.write(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
            while (styleData.size() % 4 != 0) styleData.write(0)
        }

        val headerSize = 28
        val offsetsSize = (strings.size + styles.size) * 4
        val stringsStart = headerSize + offsetsSize
        val stylesStart = if (styles.isNotEmpty()) stringsStart + strData.size() else 0
        val totalSize = stringsStart + strData.size() + styleData.size()

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_STRING_POOL_TYPE.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(totalSize)
        buf.putInt(strings.size)
        buf.putInt(styles.size)
        buf.putInt(0) // UTF-16 flags
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        strOffsets.forEach { buf.putInt(it) }
        styleOffsets.forEach { buf.putInt(it) }
        buf.put(strData.toByteArray())
        if (styles.isNotEmpty()) {
            buf.put(styleData.toByteArray())
        }
        return buf.array()
    }

    private fun readUtf8Len(data: ByteArray, offset: Int): Pair<Int, Int> {
        val b0 = data[offset].toInt() and 0xFF
        return if ((b0 and 0x80) != 0) {
            val b1 = data[offset + 1].toInt() and 0xFF
            (((b0 and 0x7F) shl 8) or b1) to (offset + 2)
        } else {
            b0 to (offset + 1)
        }
    }

    private fun readUtf16Len(data: ByteArray, offset: Int): Pair<Int, Int> {
        val lo = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        return if ((lo and 0x8000) != 0) {
            val nextLo = (data[offset + 2].toInt() and 0xFF) or ((data[offset + 3].toInt() and 0xFF) shl 8)
            (((lo and 0x7FFF) shl 16) or nextLo) to (offset + 4)
        } else {
            lo to (offset + 2)
        }
    }
}
