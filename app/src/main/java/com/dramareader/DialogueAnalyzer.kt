package com.dramareader

enum class Emotion { NEUTRAL, MONOTONE, ANGER, HAPPY, SUSPENSE, WHISPER, SAD, SARCASTIC }
enum class Gender { FEMALE, MALE, UNKNOWN }
enum class Archetype { DEFAULT, CHILD, ELDERLY, VILLAIN, POSH }

data class VoiceProfile(val voiceId: String, val pitch: Float = 0f, val rate: Float = 1f)
data class Character(val name: String, var gender: Gender, var archetype: Archetype, var voice: VoiceProfile)

/** pitch is in semitones; start and end index into the source paragraph for highlighting. */
data class SpeechSegment(
    val text: String, val voiceId: String, val pitch: Float, val rate: Float,
    val pauseBeforeMs: Int, val pauseAfterMs: Int, val dspEffect: String?,
    val speaker: String, val addressee: String?, val emotion: Emotion, val gain: Float,
    val paragraphIndex: Int, val start: Int, val end: Int
)

data class DirectorTag(val speaker: String, val addressee: String?, val emotion: Emotion,
                       val intensity: Float, val delivery: String?)

/** Tier 2: implement with any local or cloud LLM. Return one tag (or null) per input segment. */
interface ContextDirector { suspend fun direct(window: List<SpeechSegment>): List<DirectorTag?> }

class CharacterRegistry {
    private val cast = linkedMapOf<String, Character>()
    private val female = listOf("bf_isabella", "bf_alice", "bf_lily")
    private val male = listOf("bm_george", "bm_lewis", "bm_daniel", "bm_fable")
    private val offsets = floatArrayOf(0f, -2f, 2f, -1f, 1f, -4f, 4f, -3f, 3f)
    val narrator = Character(NARRATOR, Gender.FEMALE, Archetype.POSH, VoiceProfile("bf_emma"))

    fun clear() { cast.clear(); narrator.voice = VoiceProfile("bf_emma") }
    val all: List<Character> get() = listOf(narrator) + cast.values
    fun find(name: String) = if (name == NARRATOR) narrator else cast[name]
    /** Use for restored database rows and user edits. */
    fun put(c: Character) { if (c.name == NARRATOR) narrator.voice = c.voice else cast[c.name] = c }

    fun get(name: String, gender: Gender = Gender.UNKNOWN): Character {
        find(name)?.let {
            if (it.gender == Gender.UNKNOWN && gender != Gender.UNKNOWN) { it.gender = gender; it.voice = voiceFor(gender, it.archetype, cast.size) }
            return it
        }
        val n = name.lowercase()
        val g = when {
            gender != Gender.UNKNOWN -> gender
            Regex("\\b(lady|mrs|miss|ms|woman|girl|mother|aunt|queen)\\b").containsMatchIn(n) -> Gender.FEMALE
            Regex("\\b(lord|sir|mr|man|boy|father|uncle|king)\\b").containsMatchIn(n) -> Gender.MALE
            else -> Gender.UNKNOWN
        }
        val a = when {
            Regex("\\b(boy|girl|child)\\b").containsMatchIn(n) -> Archetype.CHILD
            Regex("\\b(old|grandmother|grandfather)\\b").containsMatchIn(n) -> Archetype.ELDERLY
            Regex("\\b(villain|stranger|count)\\b").containsMatchIn(n) -> Archetype.VILLAIN
            Regex("\\b(lord|lady|sir|duke|duchess)\\b").containsMatchIn(n) -> Archetype.POSH
            else -> Archetype.DEFAULT
        }
        return Character(name, g, a, voiceFor(g, a, cast.size)).also { cast[name] = it }
    }

    private fun voiceFor(g: Gender, a: Archetype, i: Int): VoiceProfile {
        val pool = if (g == Gender.MALE) male else female
        val (pitch, rate) = when (a) {
            Archetype.CHILD -> 4f to 1.05f
            Archetype.ELDERLY -> -2f to 0.9f
            Archetype.VILLAIN -> -3f to 0.92f
            else -> offsets[i % offsets.size] to 1f
        }
        return VoiceProfile(pool[i % pool.size], pitch, rate)
    }
    companion object { const val NARRATOR = "Narrator" }
}

object ProsodyController {
    fun apply(text: String, c: Character, e: Emotion, intensity: Float, addressee: String?,
              paragraph: Int, start: Int): SpeechSegment {
        var pitch = c.voice.pitch; var rate = 1f; var gain = 1f; var before = 0; var after = 180
        var fx: String? = null
        when (e) {
            Emotion.SUSPENSE -> { rate = 0.82f; pitch -= 1f; before = 450; gain = 1.05f }
            Emotion.ANGER -> { rate = 1.12f; pitch += 0.5f; gain = 1.35f }
            Emotion.HAPPY -> { rate = 1.08f; pitch += 1.5f }
            Emotion.WHISPER -> { rate = 0.9f; gain = 0.55f; fx = "whisper" }
            Emotion.SAD -> { rate = 0.88f; pitch -= 1f; gain = 0.85f; after = 350 }
            Emotion.SARCASTIC -> { rate = 0.92f; pitch -= 0.5f; before = 200 }
            Emotion.MONOTONE -> fx = "monotone" // engines expose no pitch contour; steady cadence only
            Emotion.NEUTRAL -> {}
        }
        val k = intensity.coerceIn(0f, 1f)
        return SpeechSegment(text, c.voice.voiceId, c.voice.pitch + (pitch - c.voice.pitch) * k,
            c.voice.rate * (1f + (rate - 1f) * k), (before * k).toInt(), after, fx, c.name, addressee, e,
            1f + (gain - 1f) * k, paragraph, start, start + text.length)
    }
}

class DialogueAnalyzer(val registry: CharacterRegistry = CharacterRegistry(),
                       private val director: ContextDirector? = null) {
    private val verbs = "(said|says|asked|replied|answered|whispered|murmured|muttered|snapped|shouted|" +
        "yelled|cried|hissed|growled|roared|sighed|sobbed|laughed|chuckled|continued|added|began|" +
        "exclaimed|demanded|drawled|sneered|breathed|called|insisted|agreed)"
    private val name = "(?:(?:Mr|Mrs|Ms|Miss|Dr|Lord|Lady|Sir|Inspector|Captain|Aunt|Uncle)\\.? )?\\p{Lu}\\p{Ll}+(?: \\p{Lu}\\p{Ll}+)?"
    private val who = "([Hh]e|[Ss]he|[Tt]he (?:old )?(?:man|woman|girl|boy|stranger|inspector|doctor|child)|$name)"
    private val subjectVerb = Regex("\\b$who (?:\\p{Ll}+ly )?$verbs\\b")
    private val verbSubject = Regex("\\b$verbs $who\\b")
    // Single quotes need punctuation before the closer, so apostrophes do not end a quote.
    private val quote = Regex("“[^”]*(?:”|$)|\"[^\"]*(?:\"|$)|(?<![\\p{L}\\p{N}])[‘'](?=\\S).*?[,.!?…—-][’'](?![\\p{L}\\p{N}])")
    private val recent = mutableListOf<String>() // most recent speaker first
    private var quietParagraphs = 0

    private data class Part(val start: Int, val text: String, val quoted: Boolean)
    private data class Tag(val speaker: String, val verb: String)

    fun reset() { recent.clear(); quietParagraphs = 0 }

    /** Call in reading order: turn-taking state carries between paragraphs. */
    fun analyze(paragraph: String, index: Int): List<SpeechSegment> {
        val parts = mutableListOf<Part>()
        var at = 0
        for (m in quote.findAll(paragraph)) {
            if (m.range.first > at) parts += Part(at, paragraph.substring(at, m.range.first), false)
            parts += Part(m.range.first, m.value, true)
            at = m.range.last + 1
        }
        if (at < paragraph.length) parts += Part(at, paragraph.substring(at), false)

        val narration = parts.filterNot { it.quoted }.joinToString(" | ") { it.text }
        var speaker: Character? = null
        var tag: Tag? = null
        var addressee: String? = null
        if (parts.any { it.quoted }) {
            quietParagraphs = 0
            tag = findTag(narration)
            speaker = registry.get(tag?.speaker ?: nextTurn())
            inferGender(speaker, narration)
            val spoken = parts.filter { it.quoted }.joinToString(" ") { it.text }
            addressee = registry.all.firstOrNull {
                it.name != speaker.name && it.name != CharacterRegistry.NARRATOR &&
                    Regex(",\\s*${Regex.escape(it.name)}\\s*[,.!?]").containsMatchIn(spoken)
            }?.name ?: recent.firstOrNull { it != speaker.name }
            recent.remove(speaker.name); recent.add(0, speaker.name)
        } else if (++quietParagraphs >= 3) recent.clear()

        return parts.flatMap { part ->
            val c = if (part.quoted) speaker!! else registry.narrator
            sentences(part).map { (start, s) ->
                val e = emotion(s, if (part.quoted) "${tag?.verb.orEmpty()} $narration" else s, part.quoted)
                ProsodyController.apply(s, c, e, if (part.quoted) 1f else 0.6f,
                    if (part.quoted) addressee else null, index, start)
            }
        }
    }

    suspend fun enhance(window: List<SpeechSegment>): List<SpeechSegment> {
        val tags = director?.runCatching { direct(window) }?.getOrNull() ?: return window
        return window.mapIndexed { i, s ->
            val t = tags.getOrNull(i) ?: return@mapIndexed s
            val emotion = if (t.delivery.equals("whisper", true)) Emotion.WHISPER else t.emotion
            ProsodyController.apply(s.text, registry.get(t.speaker), emotion, t.intensity,
                t.addressee, s.paragraphIndex, s.start)
        }
    }

    private fun findTag(narration: String): Tag? {
        val sv = subjectVerb.find(narration)
        val (raw, verb) = if (sv != null) sv.groupValues[1] to sv.groupValues[2]
            else verbSubject.find(narration)?.let { it.groupValues[2] to it.groupValues[1] } ?: return null
        val speaker = when (raw.lowercase()) {
            "he" -> byGender(Gender.MALE, "Unnamed man")
            "she" -> byGender(Gender.FEMALE, "Unnamed woman")
            else -> raw.replaceFirstChar { it.uppercase() }
        }
        return Tag(speaker, verb)
    }

    private fun byGender(g: Gender, fallback: String): String =
        recent.firstOrNull { registry.find(it)?.gender == g }
            ?: registry.all.lastOrNull { it.gender == g && it.name != CharacterRegistry.NARRATOR }?.name
            ?: fallback.also { registry.get(it, g) }

    /** A -> B -> A: an untagged quote goes to the speaker before the last one. */
    private fun nextTurn() = recent.getOrNull(1) ?: if (recent.isEmpty()) "Unknown voice" else "Second voice"

    private fun inferGender(c: Character, narration: String) {
        val he = Regex("\\b([Hh]e|[Hh]is|[Hh]im)\\b").containsMatchIn(narration)
        val she = Regex("\\b([Ss]he|[Hh]er)\\b").containsMatchIn(narration)
        if (c.gender == Gender.UNKNOWN && he != she) registry.get(c.name, if (he) Gender.MALE else Gender.FEMALE)
    }

    private fun sentences(part: Part): List<Pair<Int, String>> =
        Regex("(?:(?:Mr|Mrs|Ms|Dr)\\.|[^.!?…])+[.!?…]*[”’\"']*|[.!?…]+[”’\"']*").findAll(part.text).mapNotNull {
            val s = it.value.trim()
            if (s.none(Char::isLetterOrDigit)) null else (part.start + it.range.first + it.value.indexOf(s)) to s
        }.toList()

    private fun emotion(text: String, context: String, quoted: Boolean): Emotion {
        val c = context.lowercase()
        fun has(words: String) = Regex("\\b($words)\\b").containsMatchIn(c)
        return when {
            has("whispered|murmured|breathed|under (his|her) breath") -> Emotion.WHISPER
            has("snapped|shouted|yelled|roared|growled|furious|angrily") -> Emotion.ANGER
            has("sobbed|sighed|sadly|wept|tearfully") -> Emotion.SAD
            has("drawled|sneered|dryly|sarcastically|mockingly") -> Emotion.SARCASTIC
            has("laughed|chuckled|happily|cheerfully|grinned|beamed") -> Emotion.HAPPY
            has("suddenly|silence|darkness|shadow|creaked|footsteps|hissed") -> Emotion.SUSPENSE
            text.contains("...") || text.contains('…') -> Emotion.SUSPENSE
            quoted && Regex("\\b\\p{Lu}{3,}\\b").containsMatchIn(text) -> Emotion.ANGER
            quoted && text.contains('!') -> if (text.contains('?')) Emotion.ANGER else Emotion.HAPPY
            else -> Emotion.NEUTRAL // a plain '?' keeps the engine's own question intonation
        }
    }
}
