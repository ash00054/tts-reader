package com.dramareader

import android.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

data class NowPlaying(val paragraph: Int, val start: Int, val end: Int, val speaker: String)

/** Run on a main-thread scope: registry access stays single-threaded; synthesis and audio writes hop off it. */
class RollingBufferManager(
    private val scope: CoroutineScope,
    private val engine: TtsEngineAdapter,
    val analyzer: DialogueAnalyzer
) {
    val bufferedMs = MutableStateFlow(0L)
    val now = MutableStateFlow<NowPlaying?>(null)
    val playing = MutableStateFlow(false)
    val cast = MutableStateFlow<List<Character>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    val speakerOverrides = mutableMapOf<Pair<Int, Int>, String>()
    val emotionOverrides = mutableMapOf<String, Emotion>()

    private val paused = MutableStateFlow(false)
    private var job: Job? = null
    private var track: AudioTrack? = null
    private val targetMs = 60_000L
    private val startupMs = 10_000L

    fun play(paragraphs: List<String>, from: Int = 0, fromChar: Int = 0, onFinished: () -> Unit = {}) {
        val old = job
        old?.cancel()
        job = scope.launch {
            old?.join()
            bufferedMs.value = 0; paused.value = false; error.value = null; playing.value = true
            try {
                run(paragraphs, from, fromChar)
                playing.value = false; now.value = null
                onFinished()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error.value = e.message ?: "Playback failed"; playing.value = false }
        }
    }

    private suspend fun run(paragraphs: List<String>, from: Int, fromChar: Int) = coroutineScope {
        val queue = Channel<Pair<SpeechSegment, PcmAudio>>(Channel.UNLIMITED)
        val primed = CompletableDeferred<Unit>()
        launch { // producer
            analyzer.reset()
            for (i in 0 until from) analyzer.analyze(paragraphs[i], i) // rebuild turn-taking
            for (i in from until paragraphs.size) {
                val segments = analyzer.enhance(analyzer.analyze(paragraphs[i], i))
                for (original in segments) {
                    if (i == from && original.start < fromChar) continue
                    bufferedMs.first { it < targetMs }
                    val segment = override(original)
                    val audio = engine.synthesize(segment)
                    bufferedMs.update { it + audio.durationMs }
                    queue.send(segment to audio)
                    if (bufferedMs.value >= startupMs) primed.complete(Unit)
                }
                cast.value = analyzer.registry.all.map { it.copy() }
            }
            primed.complete(Unit)
            queue.close()
        }
        primed.await()
        try {
            for ((segment, audio) in queue) {
                now.value = NowPlaying(segment.paragraphIndex, segment.start, segment.end, segment.speaker)
                write(audio)
            }
            drain()
        } finally { releaseTrack() }
    }

    private fun override(s: SpeechSegment): SpeechSegment {
        val speaker = speakerOverrides[s.paragraphIndex to s.start] ?: s.speaker
        val emotion = emotionOverrides[speaker]
        if (speaker == s.speaker && emotion == null) return s
        return ProsodyController.apply(s.text, analyzer.registry.get(speaker), emotion ?: s.emotion, 1f,
            s.addressee, s.paragraphIndex, s.start)
    }

    private var framesWritten = 0

    private fun newTrack(rate: Int): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT), rate / 2))
        .build()

    private suspend fun write(audio: PcmAudio) {
        if (track?.sampleRate != audio.sampleRate) {
            drain(); releaseTrack()
            track = newTrack(audio.sampleRate).also { it.play() }
        }
        var offset = 0
        while (offset < audio.samples.size) {
            paused.first { !it }
            val size = minOf(audio.sampleRate / 10, audio.samples.size - offset)
            val t = track!!
            val written = withContext(Dispatchers.IO) { t.write(audio.samples, offset, size) }
            check(written >= 0) { "Audio output error $written" }
            if (written == 0) delay(20)
            offset += written; framesWritten += written
            bufferedMs.update { (it - written * 1000L / audio.sampleRate).coerceAtLeast(0) }
        }
    }

    private suspend fun drain() {
        val t = track ?: return
        t.stop() // stream mode plays out what is already queued
        var last = -1
        while (t.playbackHeadPosition < framesWritten) {
            paused.first { !it }
            val head = t.playbackHeadPosition
            delay(100)
            if (head == last && !paused.value) break
            last = head
        }
    }

    private fun releaseTrack() { track?.release(); track = null; framesWritten = 0 }

    fun pause() { paused.value = true; playing.value = false; track?.pause() }
    fun resume() {
        if (job?.isActive != true) return
        paused.value = false; playing.value = true; track?.play()
    }
    val isPaused get() = job?.isActive == true && paused.value

    suspend fun stop() {
        val current = job ?: return
        current.cancelAndJoin()
        if (job !== current) return // a newer playback started while we waited
        job = null
        playing.value = false; now.value = null; bufferedMs.value = 0
    }

    /** One-off line on its own track (test pad, companion replies). The book pauses and stays paused. */
    suspend fun speakAside(text: String, speaker: Character, emotion: Emotion) {
        if (playing.value) pause()
        val audio = engine.synthesize(ProsodyController.apply(text, speaker, emotion, 1f, null, -1, 0))
        val t = newTrack(audio.sampleRate)
        try {
            t.play()
            withContext(Dispatchers.IO) { t.write(audio.samples, 0, audio.samples.size) }
            t.stop()
            delay(600)
        } finally { t.release() }
    }
}
