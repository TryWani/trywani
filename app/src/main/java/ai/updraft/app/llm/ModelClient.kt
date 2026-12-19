package ai.updraft.app.llm

/** A chat model that returns one JSON reply for a system + user prompt. Blocking; call off the main thread. */
interface ModelClient {
    val name: String
    fun complete(system: String, user: String): String
}

class ModelException(message: String, val retryable: Boolean = false) : Exception(message)

/** Turns recorded speech (WAV) into text. Returns "" when nothing was said. */
interface Transcriber {
    fun transcribe(wav: ByteArray): String
}
