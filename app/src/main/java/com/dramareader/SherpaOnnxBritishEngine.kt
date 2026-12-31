package com.dramareader

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import kotlin.math.pow

class VoicePackDownloader(context: Context, private val http: OkHttpClient = OkHttpClient()) {
    private val name = "kokoro-int8-multi-lang-v1_0"
    private val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$name.tar.bz2"
    private val root = File(context.filesDir, "voices")
    val dir = File(root, name)
    val isInstalled get() = File(dir, ".complete").exists()

    suspend fun install(onBytes: (Long, Long) -> Unit): Unit = withContext(Dispatchers.IO) {
        if (isInstalled) return@withContext
        root.mkdirs()
        val archive = File(root, "$name.part")
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            check(r.isSuccessful) { "Voice download failed: HTTP ${r.code}" }
            val body = r.body!!
            body.byteStream().use { input ->
                archive.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 16); var total = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buffer); if (n < 0) break
                        out.write(buffer, 0, n); total += n; onBytes(total, body.contentLength())
                    }
                }
            }
        }
        TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
            while (true) {
                ensureActive()
                val entry = tar.nextEntry ?: break
                val out = File(root, entry.name)
                check(out.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Unsafe archive path" }
                if (entry.isDirectory) out.mkdirs()
                else if (entry.isFile) { out.parentFile?.mkdirs(); out.outputStream().use { tar.copyTo(it) } }
            }
        }
        archive.delete()
        File(dir, ".complete").createNewFile()
    }
}

/** Uses Kokoro once the voice pack is installed, and Android TTS until then or on failure. */
class SherpaOnnxBritishEngine(
    private val pack: VoicePackDownloader,
    private val fallback: TtsEngineAdapter
) : TtsEngineAdapter {
    private val speakers = mapOf("bf_alice" to 20, "bf_emma" to 21, "bf_isabella" to 22, "bf_lily" to 23,
        "bm_daniel" to 24, "bm_fable" to 25, "bm_george" to 26, "bm_lewis" to 27)
    private var tts: OfflineTts? = null
    private val lock = Mutex()

    private fun load(): OfflineTts = tts ?: pack.dir.let { d ->
        fun path(f: String) = File(d, f).absolutePath
        OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
            kokoro = OfflineTtsKokoroModelConfig(
                model = path("model.int8.onnx"), voices = path("voices.bin"), tokens = path("tokens.txt"),
                dataDir = path("espeak-ng-data"), lexicon = path("lexicon-gb-en.txt")),
            numThreads = 2, provider = "cpu"))).also { tts = it }
    }

    override suspend fun synthesize(segment: SpeechSegment): PcmAudio {
        if (!pack.isInstalled) return fallback.synthesize(segment)
        val neural = withContext(Dispatchers.Default) {
            lock.withLock {
                runCatching {
                    // Resampling by 'ratio' shifts pitch and timbre; the speed is pre-compensated.
                    val ratio = 2f.pow(segment.pitch / 12f)
                    val audio = load().generate(segment.text, speakers[segment.voiceId] ?: 21,
                        (segment.rate / ratio).coerceIn(0.5f, 2f))
                    val src = audio.samples
                    val pcm = ShortArray((src.size / ratio).toInt()) { i ->
                        val x = i * ratio; val j = x.toInt().coerceAtMost(src.lastIndex)
                        val next = src[minOf(j + 1, src.lastIndex)]
                        ((src[j] + (next - src[j]) * (x - j)) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    segment.finish(pcm, audio.sampleRate)
                }.getOrNull()
            }
        }
        return neural ?: fallback.synthesize(segment)
    }

    /** Call only after synthesis jobs have been cancelled. */
    override fun release() { tts?.release(); tts = null; fallback.release() }
}
