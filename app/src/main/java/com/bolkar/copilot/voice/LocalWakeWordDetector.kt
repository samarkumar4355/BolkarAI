package com.bolkar.copilot.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** Always-on, on-device wake phrase detection. Android's SpeechRecognizer is only
 * started after this listener has released the microphone. */
class LocalWakeWordDetector(
    context: Context,
    private val onWakeWord: () -> Unit,
    private val onStatus: (String) -> Unit,
) {
    companion object {
        private const val TAG = "BolKarWakeWord"
        private const val SAMPLE_RATE = 16_000
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requested = AtomicBoolean(false)
    @Volatile private var workerActive = false
    @Volatile private var destroyed = false
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var keywordSpotter: KeywordSpotter? = null

    @Synchronized
    fun start(assistantName: String = "PIP") {
        requested.set(true)
        if (workerActive) return
        workerActive = true
        scope.launch {
            try {
                if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requested.set(false)
                    onStatus("Microphone permission needed")
                    return@launch
                }
                val modelDir = WakeWordModelStore(appContext).ensureAvailable { status -> onStatus(status) }
                if (!requested.get()) return@launch
                runListener(modelDir, assistantName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requested.set(false)
                Log.e(TAG, "On-device wake listener could not start", error)
                onStatus("Wake listener unavailable · tap PIP to talk")
            } finally {
                releaseAudio()
                if (destroyed) {
                    try { keywordSpotter?.release() } catch (_: Exception) { }
                    keywordSpotter = null
                }
                synchronized(this@LocalWakeWordDetector) {
                    workerActive = false
                    // start() may have been requested while the previous AudioRecord
                    // was winding down; honor that request after fully releasing it.
                    if (requested.get() && !Thread.currentThread().isInterrupted) {
                        start(assistantName)
                    }
                }
            }
        }
    }

    fun stop() {
        requested.set(false)
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun destroy() {
        destroyed = true
        stop()
        if (!workerActive) {
            try { keywordSpotter?.release() } catch (_: Exception) { }
            keywordSpotter = null
        }
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun runListener(modelDir: File, assistantName: String) {
        if (!requested.get()) return
        val normalizedName = assistantName.trim().uppercase().replace(Regex("[^A-Z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ").trim().ifBlank { "PIP" }
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(modelDir, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                    decoder = File(modelDir, "decoder-epoch-12-avg-2-chunk-16-left-64.onnx").absolutePath,
                    joiner = File(modelDir, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                ),
                tokens = File(modelDir, "tokens.txt").absolutePath,
                modelType = "zipformer2",
                modelingUnit = "bpe",
                bpeVocab = File(modelDir, "bpe.model").absolutePath,
                numThreads = 2,
            ),
            keywordsScore = 1.7f,
            keywordsThreshold = 0.25f,
        )
        val spotter = keywordSpotter ?: KeywordSpotter(config = config).also { keywordSpotter = it }
        val stream = spotter.createStream("HEY $normalizedName")
        check(stream.ptr != 0L) { "Could not configure the Hey $normalizedName wake phrase" }

        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBufferBytes > 0) { "This phone cannot open a 16 kHz microphone stream" }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBufferBytes * 2, SAMPLE_RATE),
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Could not initialize the microphone" }
        audioRecord = recorder
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        recorder.startRecording()
        onStatus("Listening on this phone for “Hey $normalizedName”")

        val pcm = ShortArray(1_600) // 100 ms chunks keep wake-up responsive.
        var detected = false
        try {
            while (requested.get()) {
                val count = recorder.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) {
                    if (!requested.get()) break
                    throw IllegalStateException("Microphone read failed ($count)")
                }
                val samples = FloatArray(count) { pcm[it] / 32768.0f }
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                    if (spotter.getResult(stream).keyword.isNotBlank()) {
                        detected = true
                        requested.set(false)
                        break
                    }
                }
                if (detected) break
            }
        } finally {
            try { stream.release() } catch (_: Exception) { }
            releaseAudio()
        }
        if (detected) onWakeWord()
    }

    private fun releaseAudio() {
        val recorder = audioRecord
        audioRecord = null
        if (recorder != null) {
            try { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() } catch (_: Exception) { }
            try { recorder.release() } catch (_: Exception) { }
        }
    }
}

private class WakeWordModelStore(context: Context) {
    companion object {
        private const val MODEL_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01-mobile.tar.bz2"
        private const val MODEL_FOLDER = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01-mobile"
        private const val MAX_DOWNLOAD_BYTES = 32L * 1024L * 1024L
        private val REQUIRED_FILES = setOf(
            "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "decoder-epoch-12-avg-2-chunk-16-left-64.onnx",
            "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "tokens.txt",
            "bpe.model",
        )
    }

    private val root = File(context.noBackupFilesDir, "bolkar/wake-word")
    private val modelDir = File(root, MODEL_FOLDER)

    fun ensureAvailable(onStatus: (String) -> Unit): File {
        if (REQUIRED_FILES.all { File(modelDir, it).length() > 0L }) return modelDir
        root.mkdirs()
        val archive = File(root, "wake-model.tar.bz2.part")
        val extracted = File(root, "model-extracting")
        archive.delete()
        extracted.deleteRecursively()
        onStatus("Preparing private Hey PIP listener · downloading once")
        download(archive)
        onStatus("Preparing private Hey PIP listener · setting up on device")
        extracted.mkdirs()
        try {
            extractRequiredFiles(archive, extracted)
            check(REQUIRED_FILES.all { File(extracted, it).length() > 0L }) { "Wake model archive was incomplete" }
            modelDir.deleteRecursively()
            check(extracted.renameTo(modelDir)) { "Could not install the wake model" }
            return modelDir
        } finally {
            archive.delete()
            extracted.deleteRecursively()
        }
    }

    private fun download(destination: File) {
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "BolKar-Android")
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299) { "Wake model download failed (${connection.responseCode})" }
            val expectedSize = connection.contentLengthLong
            check(expectedSize > 0L && expectedSize <= MAX_DOWNLOAD_BYTES) { "Wake model download has an unexpected size" }
            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        copied += read
                        check(copied <= MAX_DOWNLOAD_BYTES) { "Wake model download is too large" }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                    check(copied == expectedSize) { "Wake model download was incomplete" }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun extractRequiredFiles(archive: File, destination: File) {
        var copiedBytes = 0L
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.substringAfterLast('/')
                if (name !in REQUIRED_FILES) continue
                check(entry.size in 1L..20L * 1024L * 1024L) { "Wake model file has an unexpected size" }
                val target = File(destination, name).canonicalFile
                check(target.parentFile == destination.canonicalFile) { "Invalid wake model path" }
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var fileBytes = 0L
                    while (true) {
                        val read = tar.read(buffer)
                        if (read < 0) break
                        fileBytes += read
                        copiedBytes += read
                        check(fileBytes <= entry.size && copiedBytes <= 30L * 1024L * 1024L) { "Wake model archive expanded unexpectedly" }
                        output.write(buffer, 0, read)
                    }
                    check(fileBytes == entry.size) { "Wake model file was incomplete" }
                }
            }
        }
    }

}
