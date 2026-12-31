package com.dramareader

/** Future voice chat: implement these two with real ASR and an LLM. */
interface SpeechRecognizerPort { suspend fun listen(): String }
interface CompanionBrain { suspend fun reply(question: String, character: String, storySoFar: String): String }

interface ConversationSession {
    suspend fun askTyped(question: String, character: String, storySoFar: String): String
    suspend fun askAloud(character: String, storySoFar: String): String
}

class InteractiveCompanionHook(
    private val player: RollingBufferManager,
    private val recognizer: SpeechRecognizerPort? = null,
    private val brain: CompanionBrain? = null
) : ConversationSession {
    override suspend fun askTyped(question: String, character: String, storySoFar: String): String {
        player.pause()
        val answer = brain?.reply(question, character, storySoFar) ?: "Voice chat is not set up yet."
        val registry = player.analyzer.registry
        player.speakAside(answer, registry.find(character) ?: registry.narrator, Emotion.NEUTRAL)
        player.resume()
        return answer
    }
    override suspend fun askAloud(character: String, storySoFar: String): String {
        player.pause()
        val question = checkNotNull(recognizer) { "No speech recogniser connected" }.listen()
        return askTyped(question, character, storySoFar)
    }
}
