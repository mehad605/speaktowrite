package com.mhm.speaktowrite.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object ModelImporter {

    sealed class ImportResult {
        object Success : ImportResult()
        data class Error(val message: String) : ImportResult()
    }

    suspend fun importModel(context: Context, uri: Uri): ImportResult {
        return withContext(Dispatchers.IO) {
            val modelsRoot = File(context.filesDir, "models").apply { mkdirs() }
            val stagingDir = File(context.cacheDir, "import_stage_${System.currentTimeMillis()}")
            try {
                val displayName = resolveDisplayName(context, uri)
                val lower = displayName.lowercase()
                val baseName = sanitizeModelName(displayName)

                stagingDir.mkdirs()
                context.contentResolver.openInputStream(uri)?.use { fis ->
                    val bis = BufferedInputStream(fis)
                    when {
                        lower.endsWith(".zip") -> extractZip(bis, stagingDir)
                        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> extractTar(GZIPInputStream(bis), stagingDir)
                        lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") -> extractTar(BZip2CompressorInputStream(bis), stagingDir)
                        lower.endsWith(".tar") -> extractTar(bis, stagingDir)
                        else -> {
                            val stream: InputStream = try {
                                BZip2CompressorInputStream(bis)
                            } catch (_: Exception) {
                                bis
                            }
                            extractTar(stream, stagingDir)
                        }
                    }
                } ?: return@withContext ImportResult.Error("Could not open archive stream")

                val topEntries = stagingDir.listFiles()?.toList() ?: emptyList()
                if (topEntries.isEmpty()) {
                    return@withContext ImportResult.Error("Archive is empty.")
                }

                // If archive already contains a single top-level directory, promote it directly;
                // if it is a flat archive of files, wrap it under models/<sanitized_name>/.
                val targetDir = if (topEntries.size == 1 && topEntries.first().isDirectory) {
                    val folder = topEntries.first()
                    val dest = File(modelsRoot, sanitizeModelName(folder.name))
                    if (dest.exists()) dest.deleteRecursively()
                    if (!folder.renameTo(dest)) {
                        folder.copyRecursively(dest, overwrite = true)
                    }
                    dest
                } else {
                    val dest = File(modelsRoot, baseName)
                    if (dest.exists()) dest.deleteRecursively()
                    stagingDir.copyRecursively(dest, overwrite = true)
                    dest
                }

                val candidates = ModelDetector.detectAllCandidates(targetDir)
                val hasModelPayload = targetDir.walkTopDown().any {
                    it.name.endsWith(".onnx", true) ||
                        it.name.endsWith(".ort", true) ||
                        it.name == "final.mdl"
                }

                if (candidates.isNotEmpty() || hasModelPayload) {
                    candidates.firstOrNull()?.let {
                        ModelDetector.writeManifest(targetDir, it.architecture.name, it.isOnline)
                    }
                    ImportResult.Success
                } else {
                    targetDir.deleteRecursively()
                    ImportResult.Error("No valid Sherpa-ONNX / ORT model found in archive.")
                }
            } catch (e: Exception) {
                e.printStackTrace()
                ImportResult.Error("Failed to extract: ${e.message}")
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    internal fun sanitizeModelName(raw: String): String {
        val stripped = raw
            .removeSuffix(".tar.bz2")
            .removeSuffix(".tar.gz")
            .removeSuffix(".tbz2")
            .removeSuffix(".tgz")
            .removeSuffix(".zip")
            .removeSuffix(".tar")
        val cleaned = stripped.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return cleaned.ifBlank { "custom_model_${System.currentTimeMillis()}" }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx) ?: ""
            }
        }
        return uri.lastPathSegment ?: "custom_model"
    }

    private fun extractZip(bis: InputStream, outDir: File) {
        ZipInputStream(bis).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                require(ModelDownloader.isSafeArchiveDestination(outDir, entry.name)) {
                    "Path traversal: ${entry.name}"
                }
                val dest = File(outDir, entry.name)
                if (entry.isDirectory) dest.mkdirs()
                else {
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { zip.copyTo(it) }
                }
                entry = zip.nextEntry
            }
        }
    }

    private fun extractTar(stream: InputStream, outDir: File) {
        TarArchiveInputStream(stream).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                require(ModelDownloader.isSafeArchiveDestination(outDir, entry.name)) {
                    "Path traversal: ${entry.name}"
                }
                val dest = File(outDir, entry.name)
                if (entry.isDirectory) dest.mkdirs()
                else {
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { tar.copyTo(it) }
                }
                entry = tar.nextEntry
            }
        }
    }
}
