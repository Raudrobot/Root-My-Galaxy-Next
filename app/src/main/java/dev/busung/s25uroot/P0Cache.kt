package dev.busung.s25uroot

import android.content.Context
import java.io.File
import org.json.JSONObject

internal object P0Cache {

    private const val CACHE_FILE_NAME = "p0_cache.json"
    private const val OVERRIDE_FILE_NAME = "p0_override"

    private const val KEY_BOOT_TOKEN = "kernel_boot_id"
    private const val KEY_OFFSET = "offset"

    /**
     * Primary location reachable over adb without root on standard Android storage permissions:
     * `/sdcard/Android/data/dev.busung.s25uroot/files/p0_override` (or `cache/` fallback).
     */
    private fun overrideFile(context: Context): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(baseDir, OVERRIDE_FILE_NAME)
    }

    /**
     * Optional `/data/local/tmp` fallback if SELinux allows the app process to read it.
     */
    private val tmpOverrideFile = File("/data/local/tmp/s25uroot_p0_override")

    /**
     * Cache file stored under app-owned files directory.
     */
    private fun cacheFile(context: Context): File =
        File(context.filesDir, CACHE_FILE_NAME)

    fun offsetFor(context: Context, bootToken: String?): String? {
        if (bootToken == null) return null

        readManualOverride(context, bootToken)?.let { return it }

        val file = cacheFile(context)
        if (!file.isFile) return null

        return runCatching {
            val json = JSONObject(file.readText())
            val cachedBoot = json.optString(KEY_BOOT_TOKEN, "").trim()
            val offset = json.optString(KEY_OFFSET, "").trim()
            if (cachedBoot == bootToken && isValidHexOffset(offset)) {
                offset
            } else {
                null
            }
        }.getOrNull()
    }

    fun store(context: Context, bootToken: String, offset: String) {
        if (bootToken.isBlank() || !isValidHexOffset(offset)) return

        val file = cacheFile(context)
        val current = readJsonObject(file)
        if (current?.optString(KEY_BOOT_TOKEN) == bootToken &&
            current.optString(KEY_OFFSET) == offset
        ) {
            return
        }

        file.parentFile?.mkdirs()
        val json = JSONObject()
            .put(KEY_BOOT_TOKEN, bootToken)
            .put(KEY_OFFSET, offset)

        val tempFile = File(file.parentFile, "$CACHE_FILE_NAME.tmp")
        tempFile.writeText(json.toString())
        tempFile.renameTo(file)
    }

    fun entry(context: Context, bootToken: String? = kernelBootToken()): P0CacheEntry? {
        readManualOverride(context, bootToken)?.let { overrideOffset ->
            val sourceFile = activeOverrideFile(context)
            return P0CacheEntry(
                offset = overrideOffset,
                writtenAtMillis = sourceFile?.lastModified()?.takeIf { it > 0L },
                forThisBoot = true,
            )
        }

        val file = cacheFile(context)
        if (!file.isFile) return null

        val json = readJsonObject(file) ?: return null
        val token = json.optString(KEY_BOOT_TOKEN, "").takeIf(String::isNotBlank) ?: return null
        val offset = json.optString(KEY_OFFSET, "").takeIf(String::isNotBlank) ?: return null

        return P0CacheEntry(
            offset = offset,
            writtenAtMillis = file.lastModified().takeIf { it > 0L },
            forThisBoot = bootToken != null && token == bootToken,
        )
    }

    fun clear(context: Context): Boolean {
        if (RunInFlight.holder(context) != null) return false

        val cacheDeleted = !cacheFile(context).exists() || cacheFile(context).delete()
        val appOverride = overrideFile(context)
        val appOverrideDeleted = !appOverride.exists() || appOverride.delete()
        val tmpOverrideDeleted = !tmpOverrideFile.exists() || tmpOverrideFile.delete()

        return cacheDeleted && appOverrideDeleted && tmpOverrideDeleted
    }

    private fun activeOverrideFile(context: Context): File? {
        val appOverride = overrideFile(context)
        return when {
            appOverride.isFile -> appOverride
            tmpOverrideFile.isFile -> tmpOverrideFile
            else -> null
        }
    }

    private fun readManualOverride(context: Context, currentBootToken: String?): String? {
        val file = activeOverrideFile(context) ?: return null
        return runCatching {
            val raw = file.readText().trim()
            if (raw.startsWith("{")) {
                val json = JSONObject(raw)
                val targetBoot = json.optString(KEY_BOOT_TOKEN, "").trim()
                val offset = json.optString(KEY_OFFSET, "").trim()
                val bootMatches = targetBoot.isEmpty() || targetBoot == currentBootToken
                if (bootMatches && isValidHexOffset(offset)) offset.lowercase() else null
            } else if (isValidHexOffset(raw)) {
                raw.lowercase()
            } else {
                null
            }
        }.getOrNull()
    }

    private fun readJsonObject(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()) }.getOrNull()
    }

    private fun isValidHexOffset(value: String): Boolean =
        value.matches(Regex("^0x[0-9a-fA-F]+$"))
}

internal data class P0CacheEntry(
    val offset: String,
    val writtenAtMillis: Long?,
    val forThisBoot: Boolean,
) {
    fun summary(): ResidueFolderSummary = ResidueFolderSummary(
        res = if (forThisBoot) {
            R.string.residue_p0_summary_this_boot
        } else {
            R.string.residue_p0_summary_other_boot
        },
        args = listOf(offset, StagedResidue.ageLabelOf(writtenAtMillis)),
    )
}
