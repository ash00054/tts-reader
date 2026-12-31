package com.dramareader

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlin.math.pow

/** Mono 16-bit PCM with the segment's pauses already included. */
class PcmAudio(val samples: ShortArray, val sampleRate: Int) {
    val durationMs: Long get() = samples.size * 1000L / sampleRate
}

interface TtsEngineAdapter {
    suspend fun synthesize(segment: SpeechSegment): PcmAudio
    fun release()
}

internal fun SpeechSegment.finish(body: ShortArray, sampleRate: Int): PcmAudio {
    val lead = sampleRate * pauseBeforeMs / 1000
    val out = ShortArray(lead + body.size + sampleRate * pauseAfterMs / 1000)
    for (i in body.indices) out[lead + i] = (body[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
    return PcmAudio(out, sampleRate)
}

class AndroidTtsEngine(private val context: Context) : TtsEngineAdapter {
    private val ready = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val lock = Mutex()

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { pending[id]?.complete(Unit) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { pending[id]?.completeExceptionally(IllegalStateException("TTS failed")) }
        })
    }

    override suspend fun synthesize(segment: SpeechSegment): PcmAudio = lock.withLock {
        check(ready.await()) { "No Android TTS engine available" }
        tts.language = Locale.UK
        val voices = runCatching {
            tts.voices.filter { it.locale.country == "GB" && !it.isNetworkConnectionRequired }.sortedBy { it.name }
        }.getOrDefault(emptyList())
        // Android voices carry no gender field; map each character to a stable en-GB voice.
        if (voices.isNotEmpty()) tts.voice = voices[segment.voiceId.hashCode().mod(voices.size)]
        tts.setPitch(2f.pow(segment.pitch / 12f))
        tts.setSpeechRate(segment.rate)
        val id = UUID.randomUUID().toString()
        val file = File(context.cacheDir, "$id.wav")
        val done = CompletableDeferred<Unit>().also { pending[id] = it }
        try {
            check(tts.synthesizeToFile(segment.text, Bundle(), file, id) == TextToSpeech.SUCCESS)
            withTimeout(30_000) { done.await() }
            withContext(Dispatchers.IO) { readWav(file, segment) }
        } finally { pending.remove(id); file.delete() }
    }

    private fun readWav(file: File, segment: SpeechSegment): PcmAudio {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12; var rate = 22050; var channels = 1
        while (at + 8 <= b.limit()) {
            val id = b.getInt(at); val size = b.getInt(at + 4)
            if (id == 0x20746d66) { channels = b.getShort(at + 10).toInt(); rate = b.getInt(at + 12) } // "fmt "
            if (id == 0x61746164) { // "data"
                val bytes = if (size <= 0) b.limit() - at - 8 else minOf(size, b.limit() - at - 8)
                return segment.finish(ShortArray(bytes / 2 / channels) { b.getShort(at + 8 + it * 2 * channels) }, rate)
            }
            at += 8 + size + (size and 1)
        }
        error("Invalid WAV from TTS engine")
    }

    override fun release() = tts.shutdown()
}
