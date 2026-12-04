package com.jarvis.assistant.voice.asr

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Live progress for one file of the offline ASR model installation. */
data class AsrDownloadProgress(
    val fileName: String,
    val fileIndex: Int,
    val fileCount: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
) {
    val percent: Int get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
    val remainingSeconds: Long get() = if (bytesPerSecond > 0L && totalBytes > downloadedBytes)
        (totalBytes - downloadedBytes) / bytesPerSecond else -1L
}

/** Downloads pinned, offline French ASR model files into JARVIS private storage. */
object AsrModelInstaller {
    private data class ModelFile(
        val name: String,
        val url: String,
        val minimumBytes: Long,
        val directory: String,
    )

    private const val SHERPA_REVISION = "3db9565d9633758d6b87b9a7b3dc09ebfb6b2c73"
    private const val WHISPER_REVISION = "fb5ed9369c26eaf08392504d8446da431e0fffb9"
    private const val MAX_ATTEMPTS = 3

    private val files = listOf(
        ModelFile(
            "encoder-epoch-29-avg-9-with-averaged-model.int8.onnx",
            "https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14/resolve/$SHERPA_REVISION/encoder-epoch-29-avg-9-with-averaged-model.int8.onnx",
            100_000_000L, "sherpa-fr"
        ),
        ModelFile(
            "decoder-epoch-29-avg-9-with-averaged-model.onnx",
            "https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14/resolve/$SHERPA_REVISION/decoder-epoch-29-avg-9-with-averaged-model.onnx",
            1_000_000L, "sherpa-fr"
        ),
        ModelFile(
            "joiner-epoch-29-avg-9-with-averaged-model.onnx",
            "https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14/resolve/$SHERPA_REVISION/joiner-epoch-29-avg-9-with-averaged-model.onnx",
            700_000L, "sherpa-fr"
        ),
        ModelFile(
            "tokens.txt",
            "https://huggingface.co/shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14/resolve/$SHERPA_REVISION/tokens.txt",
            10_000L, "sherpa-fr"
        ),
        ModelFile(
            "whisper-tiny.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/$WHISPER_REVISION/ggml-tiny.bin",
            70_000_000L, ""
        ),
    )

    fun isInstalled(context: Context): Boolean {
        val root = context.filesDir
        val sherpa = File(root, "sherpa-fr")
        return files.all { item ->
            val file = if (item.directory.isEmpty()) File(root, item.name)
                else File(sherpa, item.name)
            file.isFile && file.length() >= item.minimumBytes
        }
    }

    fun install(context: Context, onProgress: (AsrDownloadProgress) -> Unit, onStatus: (String) -> Unit = {}) {
        val available = StatFs(context.filesDir.absolutePath).availableBytes
        require(available >= 260L * 1024L * 1024L) {
            "Espace insuffisant. Libère au moins 260 Mo avant l'installation des moteurs vocaux."
        }
        val root = context.filesDir
        val sherpaDirectory = File(root, "sherpa-fr")
        check(sherpaDirectory.exists() || sherpaDirectory.mkdirs()) {
            "Impossible de créer le dossier privé des modèles Sherpa."
        }

        files.forEachIndexed { index, item ->
            val destination = if (item.directory.isEmpty()) File(root, item.name)
                else File(sherpaDirectory, item.name)
            if (destination.isFile && destination.length() >= item.minimumBytes) {
                onStatus("Modèle déjà présent : ${item.name}")
                return@forEachIndexed
            }

            val temporary = File(destination.parentFile, destination.name + ".part")
            var completed = false
            var lastFailure: Exception? = null

            for (attempt in 1..MAX_ATTEMPTS) {
                var connection: HttpURLConnection? = null
                try {
                    val existingBytes = if (temporary.isFile) temporary.length() else 0L
                    onStatus(
                        if (existingBytes > 0L)
                            "Reprise ${index + 1}/${files.size} : ${item.name} (${attempt}/$MAX_ATTEMPTS)"
                        else
                            "Téléchargement ${index + 1}/${files.size} : ${item.name} (${attempt}/$MAX_ATTEMPTS)"
                    )

                    connection = (URL(item.url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 25_000
                        readTimeout = 90_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "JARVIS-Android/0.4")
                        if (existingBytes > 0L) setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                    connection.connect()
                    val response = connection.responseCode
                    check(response == HttpURLConnection.HTTP_OK || response == HttpURLConnection.HTTP_PARTIAL) {
                        "Serveur indisponible pour ${item.name} (HTTP $response)."
                    }

                    // Some servers ignore Range and return the whole file (200): restart cleanly.
                    val append = response == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                    if (existingBytes > 0L && !append) temporary.delete()
                    val initialBytes = if (append) existingBytes else 0L
                    val responseLength = connection.contentLengthLong
                    val rangeTotal = connection.getHeaderField("Content-Range")
                        ?.substringAfterLast('/')?.toLongOrNull()
                    val totalBytes = rangeTotal ?: if (responseLength > 0L) initialBytes + responseLength else -1L
                    val startedAt = System.nanoTime()
                    var downloadedBytes = initialBytes

                    connection.inputStream.use { input ->
                        FileOutputStream(temporary, append).use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloadedBytes += count
                                val elapsedSeconds = ((System.nanoTime() - startedAt) / 1_000_000_000.0).coerceAtLeast(0.1)
                                val speed = ((downloadedBytes - initialBytes) / elapsedSeconds).toLong()
                                onProgress(AsrDownloadProgress(
                                    fileName = item.name,
                                    fileIndex = index + 1,
                                    fileCount = files.size,
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes,
                                    bytesPerSecond = speed,
                                ))
                            }
                            output.fd.sync()
                        }
                    }

                    val actualBytes = temporary.length()
                    check(actualBytes >= item.minimumBytes) {
                        "Le serveur a interrompu ${item.name} ($actualBytes octets). Nouvelle tentative."
                    }
                    check(totalBytes <= 0L || actualBytes == totalBytes) {
                        "Téléchargement partiel de ${item.name} ($actualBytes/$totalBytes octets). Nouvelle tentative."
                    }
                    if (destination.exists()) destination.delete()
                    check(temporary.renameTo(destination)) {
                        "Impossible de finaliser le fichier ${item.name}."
                    }
                    completed = true
                    break
                } catch (error: Exception) {
                    lastFailure = error
                    onStatus("Échec de ${item.name}, tentative $attempt/$MAX_ATTEMPTS : ${error.message ?: "connexion interrompue"}")
                    if (attempt < MAX_ATTEMPTS) {
                        try { Thread.sleep(1200L * attempt) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("Installation interrompue.", error)
                        }
                    }
                } finally {
                    connection?.disconnect()
                }
            }

            check(completed) {
                "Impossible de télécharger ${item.name} après $MAX_ATTEMPTS tentatives. Vérifie la connexion puis relance : le fichier partiel sera repris si le serveur l'autorise. Détail : ${lastFailure?.message ?: "erreur inconnue"}"
            }
        }
        check(isInstalled(context)) { "Vérification finale des modèles vocaux échouée." }
        onStatus("Les deux modèles vocaux sont installés et vérifiés.")
    }
}
