package com.dramareader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// A theatre prompt book: cool paper, blue ink, and a limelight stripe on the spoken line.
private val Ink = Color(0xFF1D2B4F)
private val Paper = Color(0xFFF7F8FA)
private val Limelight = Color(0xFFFFDF6B)

@Composable
fun ReaderScreen(vm: ReaderViewModel) {
    val now by vm.player.now.collectAsState()
    val playing by vm.player.playing.collectAsState()
    val buffered by vm.player.bufferedMs.collectAsState()
    val error by vm.player.error.collectAsState()
    var url by remember { mutableStateOf("") }
    var showCast by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::openEpub) }
    LaunchedEffect(now?.paragraph) { now?.let { list.animateScrollToItem(it.paragraph) } }

    MaterialTheme(colorScheme = lightColorScheme(primary = Ink, background = Paper, surface = Paper, onSurface = Ink)) {
        Scaffold(bottomBar = {
            Column(Modifier.navigationBarsPadding().padding(12.dp)) {
                now?.let { Text("${it.speaker} is speaking") }
                LinearProgressIndicator(progress = { (buffered / 60_000f).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                Text("${(buffered / 1000).coerceAtMost(60)} of 60 seconds ready")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.toggle() }) { Text(if (playing) "Pause" else "Play") }
                    TextButton(onClick = { vm.goTo(vm.chapter - 1) }) { Text("Previous") }
                    TextButton(onClick = { vm.goTo(vm.chapter + 1) }) { Text("Next") }
                    TextButton(onClick = { showCast = true }) { Text("Cast") }
                }
            }
        }) { padding ->
            Column(Modifier.padding(padding).padding(horizontal = 16.dp)) {
                OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Chapter web address") }, singleLine = true)
                Row {
                    TextButton(onClick = { vm.openUrl(url) }, enabled = url.isNotBlank()) { Text("Open page") }
                    TextButton(onClick = { picker.launch(arrayOf("application/epub+zip")) }) { Text("Open EPUB") }
                    if (!vm.voiceInstalled) TextButton(onClick = { vm.installVoice() }) { Text("Get British voice") }
                }
                (error ?: vm.status)?.let { Text(it) }
                val chapter = vm.book?.chapters?.getOrNull(vm.chapter)
                if (chapter == null) Text("Open an EPUB or paste a chapter address to start reading.")
                else Text(chapter.title, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Serif)
                LazyColumn(state = list) {
                    itemsIndexed(vm.paragraphs) { i, p ->
                        val line = buildAnnotatedString {
                            append(p)
                            now?.takeIf { it.paragraph == i && it.end <= p.length }
                                ?.let { addStyle(SpanStyle(background = Limelight), it.start, it.end) }
                        }
                        Text(line, Modifier.fillMaxWidth().clickable { vm.play(i) }.padding(vertical = 8.dp),
                            fontFamily = FontFamily.Serif, fontSize = 18.sp, lineHeight = 28.sp)
                    }
                }
            }
        }
        if (showCast) CharacterCastSheet(vm) { showCast = false }
    }
}
