package dev.abotmaker.ramblerenhancements.patches

import app.morphe.patcher.patch.ResourcePatchContext
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.InputStream
import java.util.logging.Logger

internal const val TINYASR_LIBRARY_NAME = "libtinyasr_rambler.so"
private const val TINYASR_RESOURCE_PREFIX = "tinyasr"
private val TINYASR_SUPPORTED_ABIS = setOf("arm64-v8a")
private val tinyAsrLogger = Logger.getLogger("RamblerTinyAsrResources")

/**
 * Copies the bundled TinyASR native JNI library into the patched Gboard APK for every supported
 * ABI already present in the target APK's `lib/` directory.
 *
 * Also ensures the newly added `.so` path is recorded in Morphe's `uncompressed-files.json` when
 * `android:extractNativeLibs="false"` so Morphe Patcher 2.1.0 stores it uncompressed and 16 KiB
 * page-aligned alongside Gboard's own native libraries.
 */
internal fun copyTinyAsrNativeLibraries(
    context: ResourcePatchContext,
    resourceOpener: (String) -> InputStream? = ::openBundledTinyAsrResource,
): Set<String> {
    val targetAbis = detectTinyAsrTargetAbis(context.listApkEntries("lib/"))
    if (targetAbis.isEmpty()) {
        tinyAsrLogger.info("Target APK contains no supported TinyASR native ABI; skipping native library injection.")
        return emptySet()
    }

    val addedPaths = linkedSetOf<String>()
    for (abi in targetAbis) {
        val apkPath = "lib/$abi/$TINYASR_LIBRARY_NAME"
        val resourcePath = "$TINYASR_RESOURCE_PREFIX/$apkPath"
        val stream = resourceOpener(resourcePath)
        if (stream == null) {
            tinyAsrLogger.warning("Missing bundled TinyASR native library resource: $resourcePath")
            continue
        }
        val destFile = context[apkPath, false]
        destFile.parentFile?.mkdirs()
        stream.use { input ->
            destFile.outputStream().use { output -> input.copyTo(output) }
        }
        addedPaths += apkPath
    }

    if (addedPaths.isNotEmpty()) {
        val manifestFile = context["AndroidManifest.xml"]
        val workingDir = manifestFile.parentFile
        val uncompressedJson = workingDir?.resolve("uncompressed-files.json")
        if (uncompressedJson != null && uncompressedJson.isFile) {
            ensurePathsInUncompressedJson(uncompressedJson, addedPaths)
        }
    }

    return addedPaths
}

internal fun detectTinyAsrTargetAbis(apkLibEntries: Collection<String>): Set<String> =
    apkLibEntries.mapNotNullTo(linkedSetOf()) { entry ->
        val parts = entry.split('/')
        if (parts.size >= 3 && parts[0] == "lib") parts[1] else null
    }.intersect(TINYASR_SUPPORTED_ABIS)

internal fun ensurePathsInUncompressedJson(jsonFile: File, pathsToAdd: Collection<String>): Boolean {
    if (!jsonFile.isFile || pathsToAdd.isEmpty()) return false
    val parsed = runCatching {
        JsonParser.parseString(jsonFile.readText(Charsets.UTF_8)).asJsonObject
    }.getOrNull() ?: return false

    val paths = parsed.getAsJsonArray("paths") ?: JsonArray().also { parsed.add("paths", it) }
    val existing = mutableSetOf<String>()
    for (i in 0 until paths.size()) {
        val elem = paths.get(i)
        if (elem.isJsonPrimitive) {
            existing += elem.asString
        }
    }

    var changed = false
    for (path in pathsToAdd) {
        if (existing.add(path)) {
            paths.add(path)
            changed = true
        }
    }
    if (changed) {
        jsonFile.writeText(
            GsonBuilder().setPrettyPrinting().create().toJson(parsed) + "\n",
            Charsets.UTF_8,
        )
    }
    return changed
}

internal fun openBundledTinyAsrResource(resourcePath: String): InputStream? =
    RamblerResourceStateStore::class.java.classLoader?.getResourceAsStream(resourcePath)
