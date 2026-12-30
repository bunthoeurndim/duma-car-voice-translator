package com.naomi.duma

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Downloads and unpacks the Vosk small English model (~40 MB) into
 * filesDir on first use, so the APK itself stays small.
 * Zip layout: vosk-model-small-en-us-0.15/{am,conf,graph,ivector,...}
 */
object ModelManager {

    private const val MODEL_NAME = "vosk-model-small-en-us-0.15"
    private const val MODEL_URL =
        "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var downloading = false

    fun modelDir(context: Context): File = File(context.filesDir, MODEL_NAME)

    fun isReady(context: Context): Boolean {
        val dir = modelDir(context)
        // A complete Vosk model has am/final.mdl; check it to avoid
        // treating a half-unzipped folder as ready.
        return File(dir, "am/final.mdl").exists()
    }

    /**
     * Download + unzip on a background thread.
     * [onProgress] receives 0..100 (download phase; -1 while unzipping),
     * [onDone] receives success. Both run on the main thread.
     */
    fun download(
        context: Context,
        onProgress: (Int) -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        if (isReady(context)) {
            onProgress(100)
            onDone(true)
            return
        }
        if (downloading) {
            DumaLog.log("Model download already in progress")
            return
        }
        downloading = true
        val appContext = context.applicationContext

        Thread {
            var success = false
            try {
                DumaLog.log("Downloading voice model (~40 MB)…")
                val zipFile = File(appContext.cacheDir, "$MODEL_NAME.zip")
                downloadZip(zipFile) { pct -> main.post { onProgress(pct) } }

                DumaLog.log("Unpacking voice model…")
                main.post { onProgress(-1) }
                unzip(zipFile, appContext.filesDir)
                zipFile.delete()

                success = isReady(appContext)
                if (success) DumaLog.log("Voice model ready")
                else DumaLog.log("ERROR: model unpacked but am/final.mdl missing")
            } catch (e: Exception) {
                DumaLog.log("Model download failed: ${e.message}")
            } finally {
                downloading = false
                main.post { onDone(success) }
            }
        }.start()
    }

    private fun downloadZip(dest: File, onProgress: (Int) -> Unit) {
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        conn.connect()
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException("HTTP ${conn.responseCode}")
        }
        val total = conn.contentLengthLong
        BufferedInputStream(conn.inputStream).use { input ->
            FileOutputStream(dest).use { output ->
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                var lastPct = -1
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    if (total > 0) {
                        val pct = (downloaded * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
            }
        }
        conn.disconnect()
    }

    private fun unzip(zipFile: File, destDir: File) {
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                // Zip-slip guard: never write outside filesDir.
                if (!outFile.canonicalPath.startsWith(destDir.canonicalPath)) {
                    throw IllegalStateException("Bad zip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { output ->
                        zip.copyTo(output)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }
}
