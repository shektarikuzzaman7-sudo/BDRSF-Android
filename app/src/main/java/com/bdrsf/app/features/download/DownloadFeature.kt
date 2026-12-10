// File: app/src/main/java/com/bdrsf/app/features/download/DownloadFeature.kt
package com.bdrsf.app.features.download

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.Toast
import com.bdrsf.app.bridge.AndroidBridge
import com.bdrsf.app.bridge.WebBridgeContract.Actions
import com.bdrsf.app.bridge.WebBridgeContract.BridgeResponse
import com.bdrsf.app.bridge.WebBridgeContract.Status
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * BDRSF সার্বজনীন ডাউনলোড ফিচার।
 * ওয়েবভিউ ডিরেক্ট ডাউনলোড, HTTP ফাইল এবং Base64 ইমেজ (QR কার্ড) গ্যালারি/ডাউনলোডে সেভ করে।
 */
class DownloadFeature(private val context: Context) {

    fun handleBridgeDownload(payload: JSONObject, callback: String?, bridge: AndroidBridge) {
        val url = payload.optString("url", "").trim()
        val base64Input = payload.optString("base64", "").trim()
        val rawSource = url.ifBlank { base64Input }
        val fileName = payload.optString("fileName", "download").trim()
        val mimeType = payload.optString("mimeType", "application/octet-stream").trim()

        if (rawSource.isBlank()) {
            bridge.sendResponseToWeb(
                BridgeResponse(action = Actions.DOWNLOAD_FILE, status = Status.ERROR, message = "ডাউনলোড ডাটা পাওয়া যায়নি"),
                callback
            )
            return
        }

        val success = if (rawSource.startsWith("data:", ignoreCase = true) || base64Input.isNotBlank()) {
            saveBase64ToGalleryAndDownloads(rawSource, fileName, mimeType)
        } else {
            executeDownload(rawSource, null, null, mimeType, fileName)
        }

        if (success) {
            bridge.sendResponseToWeb(
                BridgeResponse(action = Actions.DOWNLOAD_FILE, status = Status.SUCCESS, message = "ফাইল সফলভাবে সেভ হয়েছে"),
                callback
            )
        } else {
            bridge.sendResponseToWeb(
                BridgeResponse(action = Actions.DOWNLOAD_FILE, status = Status.ERROR, message = "ফাইল সেভ করা সম্ভব হয়নি"),
                callback
            )
        }
    }

    fun handleWebViewDownload(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?
    ) {
        if (url.isNullOrBlank()) return
        val trimmedUrl = url.trim()
        if (trimmedUrl.startsWith("data:", ignoreCase = true)) {
            saveBase64ToGalleryAndDownloads(
                trimmedUrl,
                "BDRSF_Card_${System.currentTimeMillis()}.png",
                mimetype?.takeIf { it.isNotBlank() } ?: "image/png"
            )
            return
        }
        executeDownload(trimmedUrl, userAgent, contentDisposition, mimetype, null)
    }

    private fun sanitizeFileName(rawName: String, fallbackPrefix: String, extension: String): String {
        val baseOnly = File(rawName).name
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}" }
        return if (baseOnly.contains(".")) baseOnly else "$baseOnly.$extension"
    }

    private fun saveBase64ToGalleryAndDownloads(
        dataUrl: String,
        customFileName: String,
        mimeType: String
    ): Boolean {
        return try {
            val resolvedMime = when {
                dataUrl.startsWith("data:", ignoreCase = true) && dataUrl.contains(";") ->
                    dataUrl.substringAfter("data:").substringBefore(";").trim().ifBlank { "image/png" }
                mimeType.isNotBlank() && mimeType != "application/octet-stream" -> mimeType
                else -> "image/png"
            }

            val cleanBase64 = if (dataUrl.contains(",")) {
                dataUrl.substringAfter(",")
            } else {
                dataUrl
            }.replace("\\s".toRegex(), "")

            if (cleanBase64.isEmpty()) return false

            val decodedBytes = Base64.decode(cleanBase64, Base64.DEFAULT)
            if (decodedBytes.isEmpty()) return false

            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(resolvedMime)
                ?.takeIf { it.isNotBlank() }
                ?: "png"
            val safeName = sanitizeFileName(customFileName, "BDRSF_QR", ext)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/BDRSF")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val resolver = context.contentResolver
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val itemUri = resolver.insert(collection, values) ?: return false

                val wroteOk = try {
                    resolver.openOutputStream(itemUri)?.use { output ->
                        output.write(decodedBytes)
                        output.flush()
                        true
                    } ?: false
                } catch (_: Exception) {
                    false
                }

                if (!wroteOk) {
                    try {
                        resolver.delete(itemUri, null, null)
                    } catch (_: Exception) {
                    }
                    return false
                }

                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val targetDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "BDRSF"
                )
                if (!targetDir.exists() && !targetDir.mkdirs()) {
                    return false
                }
                val outFile = File(targetDir, safeName)
                FileOutputStream(outFile).use { fos ->
                    fos.write(decodedBytes)
                    fos.flush()
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outFile.absolutePath),
                    arrayOf(resolvedMime),
                    null
                )
            }

            Toast.makeText(context, "গ্যালারিতে সেভ হয়েছে: $safeName", Toast.LENGTH_SHORT).show()
            true
        } catch (_: Exception) {
            Toast.makeText(context, "ইমেজ সেভ ব্যর্থ হয়েছে", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun executeDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        customFileName: String?
    ): Boolean {
        return try {
            val lowerUrl = url.lowercase()
            if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) {
                Toast.makeText(context, "অসমর্থিত ডাউনলোড লিঙ্ক", Toast.LENGTH_SHORT).show()
                return false
            }

            val fallbackExt = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimetype)
                ?.takeIf { it.isNotBlank() }
                ?: "bin"

            val guessedName = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val resolvedFileName = if (!customFileName.isNullOrBlank()) {
                sanitizeFileName(customFileName, "BDRSF_Download", fallbackExt)
            } else {
                sanitizeFileName(guessedName, "BDRSF_Download", fallbackExt)
            }

            val resolvedMime = mimetype?.trim()?.takeIf { it.isNotBlank() } ?: "application/octet-stream"

            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(resolvedMime)
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrBlank()) {
                    addRequestHeader("cookie", cookies)
                }
                if (!userAgent.isNullOrBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setDescription("ফাইল ডাউনলোড হচ্ছে...")
                setTitle(resolvedFileName)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, resolvedFileName)
            }

            val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: return false
            downloadManager.enqueue(request)
            Toast.makeText(context, "ডাউনলোড শুরু হয়েছে: $resolvedFileName", Toast.LENGTH_SHORT).show()
            true
        } catch (_: Exception) {
            Toast.makeText(context, "ডাউনলোড ব্যর্থ হয়েছে", Toast.LENGTH_SHORT).show()
            false
        }
    }
}
