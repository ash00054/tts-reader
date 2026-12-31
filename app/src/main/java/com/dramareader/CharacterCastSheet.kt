package com.dramareader

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private val voiceIds = listOf("bf_emma", "bf_isabella", "bf_alice", "bf_lily",
    "bm_george", "bm_lewis", "bm_daniel", "bm_fable")

@Composable
private fun <T> Chips(options: List<T>, selected: T?, label: (T) -> String, onPick: (T) -> Unit) =
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { FilterChip(it == selected, { onPick(it) }, { Text(label(it)) }) }
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterCastSheet(vm: ReaderViewModel, onClose: () -> Unit) {
    val cast by vm.player.cast.collectAsState()
    val now by vm.player.now.collectAsState()
    ModalBottomSheet(onDismissRequest = onClose) {
        LazyColumn(Modifier.padding(horizontal = 16.dp)) {
            item {
                Text("Try a style", style = MaterialTheme.typography.titleMedium)
                val styles = listOf("Neutral" to Emotion.NEUTRAL, "British posh" to Emotion.NEUTRAL,
                    "Anger" to Emotion.ANGER, "Happy" to Emotion.HAPPY, "Monotone" to Emotion.MONOTONE,
                    "Suspense" to Emotion.SUSPENSE)
                Chips(styles, null, { it.first }) { vm.test(it.first == "British posh", it.second) }
                now?.let { line ->
                    Text("Who says the current line?", style = MaterialTheme.typography.titleMedium)
                    Chips(cast.map { it.name }, line.speaker, { it }) {
                        vm.player.speakerOverrides[line.paragraph to line.start] = it
                        vm.replay()
                    }
                }
                Text("Cast and voices", style = MaterialTheme.typography.titleLarge)
            }
            items(cast, key = { it.name }) { c ->
                var pitch by remember(c.voice.pitch) { mutableFloatStateOf(c.voice.pitch) }
                var emotion by remember { mutableStateOf(vm.player.emotionOverrides[c.name]) }
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(c.name, style = MaterialTheme.typography.titleMedium)
                    Chips(voiceIds, c.voice.voiceId, { it.substringAfter('_') + if (it[1] == 'f') " (f)" else " (m)" }) {
                        vm.saveVoice(c.copy(voice = c.voice.copy(voiceId = it)))
                    }
                    Text("Pitch ${"%+.1f".format(pitch)} semitones")
                    Slider(pitch, { pitch = it }, valueRange = -4f..4f,
                        onValueChangeFinished = { vm.saveVoice(c.copy(voice = c.voice.copy(pitch = pitch))) })
                    Chips(listOf<Emotion?>(null) + Emotion.entries, emotion, { it?.name?.lowercase() ?: "auto" }) {
                        emotion = it
                        if (it == null) vm.player.emotionOverrides.remove(c.name) else vm.player.emotionOverrides[c.name] = it
                        vm.replay()
                    }
                }
            }
        }
    }
}
