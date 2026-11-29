package com.gocart.relay

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

data class BundleExtractResult(
    val ok: Boolean,
    val bundleDir: File,
    val message: String
)

object MobileZipManager {
    const val BUNDLE_DIR_NAME = "gocart_bundle"
    private const val STAGING_DIR_NAME = "gocart_bundle_staging"
    private const val BUFFER_SIZE = 16 * 1024
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 32L * 1024L * 1024L
    private const val MAX_ENTRY_COUNT = 2048

    private val REQUIRED_RELATIVE_PATHS = listOf(
        "cloud/__init__.py",
        "cloud/protocol.py",
        "cloud/cart_client.py"
    )

    fun getBundleDir(context: Context): File = File(context.filesDir, BUNDLE_DIR_NAME)

    /**
     * Pure-Kotlin helper verifying that [dir] contains the required `cloud/` package files.
     */
    fun isValidBundleDir(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        return REQUIRED_RELATIVE_PATHS.all { rel ->
            val file = File(dir, rel)
            if (!file.exists() || !file.isFile) {
                false
            } else if (rel.endsWith("__init__.py")) {
                true
            } else {
                file.length() > 0L
            }
        }
    }

    /**
     * Extracts a ZIP stream into [destDir] with strict canonical-path zip-slip protection.
     * Clears any pre-existing [destDir] first and validates required `cloud/` files.
     */
    @Throws(IOException::class, SecurityException::class)
    fun extractZipStream(inputStream: InputStream, destDir: File): File {
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        if (!destDir.mkdirs() && !destDir.isDirectory) {
            throw IOException("Failed to create bundle directory: ${destDir.absolutePath}")
        }

        val rootCanonical = destDir.canonicalPath
        val allowedPrefix = rootCanonical + File.separator
        val buffer = ByteArray(BUFFER_SIZE)
        var totalBytes = 0L
        var entryCount = 0

        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount += 1
                if (entryCount > MAX_ENTRY_COUNT) {
                    throw SecurityException("ZIP exceeds max allowed entries ($MAX_ENTRY_COUNT)")
                }

                val name = entry.name.replace('\\', '/').trimStart('/')
                if (name.isEmpty()) {
                    zis.closeEntry()
                    continue
                }

                val targetFile = File(destDir, name)
                val targetCanonical = targetFile.canonicalPath
                if (entry.isDirectory) {
                    if (targetCanonical != rootCanonical && !targetCanonical.startsWith(allowedPrefix)) {
                        throw SecurityException("Zip slip detected in directory entry: ${entry.name}")
                    }
                    if (!targetFile.exists() && !targetFile.mkdirs()) {
                        throw IOException("Failed to create directory: ${targetFile.absolutePath}")
                    }
                    zis.closeEntry()
                    continue
                }

                if (!targetCanonical.startsWith(allowedPrefix)) {
                    throw SecurityException("Zip slip detected in file entry: ${entry.name}")
                }

                val parent = targetFile.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw IOException("Failed to create parent directory: ${parent.absolutePath}")
                }

                FileOutputStream(targetFile).use { fos ->
                    while (true) {
                        val read = zis.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw SecurityException(
                                "ZIP exceeds max uncompressed limit ($MAX_TOTAL_UNCOMPRESSED_BYTES bytes)"
                            )
                        }
                        fos.write(buffer, 0, read)
                    }
                }
                zis.closeEntry()
            }
        }

        if (isValidBundleDir(destDir)) {
            return destDir
        }

        // Promote `cloud/` if the ZIP wrapped everything under a single top-level folder.
        val children = destDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        if (children.size == 1 && isValidBundleDir(children[0])) {
            val wrapperDir = children[0]
            val wrappedCloud = File(wrapperDir, "cloud")
            val promotedCloud = File(destDir, "cloud")
            if (!wrappedCloud.renameTo(promotedCloud)) {
                wrappedCloud.copyRecursively(promotedCloud, overwrite = true)
            }
            wrapperDir.deleteRecursively()
        }

        if (!isValidBundleDir(destDir)) {
            val missing = REQUIRED_RELATIVE_PATHS.filterNot { rel ->
                val f = File(destDir, rel)
                f.exists() && f.isFile && (rel.endsWith("__init__.py") || f.length() > 0L)
            }
            throw IOException("Invalid mobile_part.zip; missing required files: ${missing.joinToString(", ")}")
        }
        return destDir
    }

    /**
     * Reads [uri] via Android SAF [ContentResolver], extracts into staging,
     * validates required `cloud/` files, clears the old bundle, and moves staging into `filesDir/gocart_bundle`.
     */
    fun extractAndValidate(context: Context, uri: Uri): BundleExtractResult {
        val bundleDir = getBundleDir(context)
        val stagingDir = File(context.filesDir, STAGING_DIR_NAME)

        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return BundleExtractResult(
                    ok = false,
                    bundleDir = bundleDir,
                    message = "Unable to open selected ZIP URI"
                )
            stream.use { input ->
                extractZipStream(input, stagingDir)
            }

            if (bundleDir.exists()) {
                bundleDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(bundleDir)) {
                stagingDir.copyRecursively(bundleDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            if (!isValidBundleDir(bundleDir)) {
                return BundleExtractResult(
                    ok = false,
                    bundleDir = bundleDir,
                    message = "Bundle validation failed after move"
                )
            }

            BundleExtractResult(
                ok = true,
                bundleDir = bundleDir,
                message = "Bundle loaded (${bundleDir.name})"
            )
        } catch (sec: SecurityException) {
            stagingDir.deleteRecursively()
            BundleExtractResult(
                ok = false,
                bundleDir = bundleDir,
                message = sec.message ?: "Blocked unsafe ZIP entry"
            )
        } catch (exc: Exception) {
            stagingDir.deleteRecursively()
            BundleExtractResult(
                ok = false,
                bundleDir = bundleDir,
                message = exc.message ?: "ZIP extraction failed"
            )
        }
    }
}
