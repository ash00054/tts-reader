package com.dramareader

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room.Room
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

class ReaderViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = TextIngestionRepository()
    private val pack = VoicePackDownloader(app)
    private val engine = SherpaOnnxBritishEngine(pack, AndroidTtsEngine(app))
    private val dao = Room.databaseBuilder(app, ReaderDb::class.java, "reader.db").build().dao()
    val player = RollingBufferManager(viewModelScope, engine, DialogueAnalyzer())
    private var bookId = ""
    var book by mutableStateOf<Book?>(null); private set
    var chapter by mutableIntStateOf(0); private set
    var position by mutableIntStateOf(0); private set
    var status by mutableStateOf<String?>(null)
    var voiceInstalled by mutableStateOf(pack.isInstalled); private set
    val paragraphs get() = book?.chapters?.getOrNull(chapter)?.paragraphs.orEmpty()

    init {
        viewModelScope.launch {
            player.now.filterNotNull().collect {
                position = it.paragraph
                dao.save(Progress(bookId, chapter, it.paragraph))
            }
        }
    }

    private fun task(label: String, block: suspend () -> Unit) = viewModelScope.launch {
        status = label
        try { block(); status = null }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { status = e.message ?: "That did not work" }
    }

    private suspend fun show(id: String, loaded: Book) {
        player.stop()
        bookId = id; book = loaded
        player.analyzer.registry.clear()
        dao.voices(id).forEach {
            player.analyzer.registry.put(Character(it.name, it.gender, it.archetype, VoiceProfile(it.voiceId, it.pitch, it.rate)))
        }
        player.speakerOverrides.clear(); player.emotionOverrides.clear()
        player.cast.value = player.analyzer.registry.all.map { it.copy() }
        val saved = dao.progress(id)
        chapter = (saved?.chapter ?: 0).coerceIn(0, (loaded.chapters.size - 1).coerceAtLeast(0))
        position = saved?.paragraph ?: 0
    }

    fun openEpub(uri: Uri) = task("Opening book") {
        val app = getApplication<Application>()
        val file = withContext(Dispatchers.IO) {
            val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "book.epub"
            File(app.filesDir, name.replace('/', '_')).also { f ->
                app.contentResolver.openInputStream(uri)!!.use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        }
        show(file.name, repo.loadEpub(file))
    }

    fun openUrl(url: String, autoPlay: Boolean = false) = task("Fetching chapter") {
        val c = repo.loadWebChapter(url.trim())
        // Same site and story folder share one cast across chapters.
        val id = url.trim().trimEnd('/').substringBeforeLast('/')
        if (id == bookId) { player.stop(); book = Book(c.title, listOf(c)); chapter = 0; position = 0 }
        else { show(id, Book(c.title, listOf(c))); position = 0 }
        if (autoPlay) play(0)
    }

    fun play(from: Int = position, fromChar: Int = 0) {
        if (paragraphs.isEmpty()) return
        position = from.coerceIn(0, paragraphs.lastIndex)
        player.play(paragraphs, position, fromChar) {
            val next = book?.chapters?.getOrNull(chapter)?.nextUrl
            if (next != null) openUrl(next, autoPlay = true)
            else if (chapter + 1 < (book?.chapters?.size ?: 0)) { goTo(chapter + 1); play(0) }
        }
    }

    fun toggle() = when { player.playing.value -> player.pause(); player.isPaused -> player.resume(); else -> play() }

    fun goTo(index: Int) {
        if (index !in (book?.chapters?.indices ?: return)) return
        viewModelScope.launch(Dispatchers.Main.immediate) { player.stop() }
        chapter = index; position = 0
    }

    /** Re-render from the current line so buffered audio picks up cast edits. */
    fun replay() {
        val n = player.now.value ?: return
        if (player.playing.value) play(n.paragraph, n.start)
    }

    fun saveVoice(c: Character) {
        player.analyzer.registry.put(c)
        player.cast.value = player.analyzer.registry.all.map { it.copy() }
        viewModelScope.launch {
            dao.save(Voice(bookId, c.name, c.gender, c.archetype, c.voice.voiceId, c.voice.pitch, c.voice.rate))
        }
        replay()
    }

    fun test(posh: Boolean, emotion: Emotion) = task("Playing sample") {
        val n = player.analyzer.registry.narrator
        val voice = if (posh) n else n.copy(voice = n.voice.copy(voiceId = "bf_alice"))
        player.speakAside("I wouldn't open that door... not tonight.", voice, emotion)
    }

    fun installVoice() = task("Downloading voice") {
        var shown = -1L
        pack.install { done, total ->
            val mb = done / 1_000_000
            if (mb != shown) { shown = mb; viewModelScope.launch { if (!pack.isInstalled) status = "Downloading voice: $mb of ${total / 1_000_000} MB" } }
        }
        voiceInstalled = true
    }

    override fun onCleared() {
        CoroutineScope(Dispatchers.Main).launch { player.stop(); engine.release() }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ReaderScreen(viewModel()) }
    }
}
