package com.jarvis.assistant.voice.asr

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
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

            onStatus("Téléchargement ${index + 1}/${files.size} : ${item.name}")
            val temporary = File(destination.parentFile, destination.name + ".part")
            val connection = (URL(item.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 25_000
                readTimeout = 90_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JARVIS-Android/0.3")
            }
            try {
                connection.connect()
                check(connection.responseCode in 200..299) {
                    "Téléchargement impossible pour ${item.name} (HTTP ${connection.responseCode})."
                }
                val totalBytes = connection.contentLengthLong
                val startedAt = System.nanoTime()
                var downloadedBytes = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(temporary).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            downloadedBytes += count
                            val elapsedSeconds = ((System.nanoTime() - startedAt) / 1_000_000_000.0).coerceAtLeast(0.1)
                            val speed = (downloadedBytes / elapsedSeconds).toLong()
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
                check(temporary.isFile && temporary.length() >= item.minimumBytes) {
                    "Fichier incomplet : ${item.name}. Réessaie avec une connexion stable."
                }
                if (destination.exists()) destination.delete()
                check(temporary.renameTo(destination)) {
                    "Impossible de finaliser le fichier ${item.name}."
                }
            } finally {
                connection.disconnect()
                if (temporary.exists()) temporary.delete()
            }
        }
        check(isInstalled(context)) { "Vérification finale des modèles vocaux échouée." }
        onStatus("Les deux modèles vocaux sont installés et vérifiés.")
    }
}
