package ai.updraft.app.llm

/** A chat model that returns one JSON reply for a system + user prompt. Blocking; call off the main thread. */
interface ModelClient {
    val name: String
    /** [imageJpeg]: optional screenshot; [audioWav]: optional spoken goal, sent with the text. */
    fun complete(system: String, user: String, imageJpeg: ByteArray? = null, audioWav: ByteArray? = null): String
}

open class ModelException(
    message: String,
    val retryable: Boolean = false,
    /** Server-suggested wait before retrying (e.g. rate limits). */
    val retryAfterMs: Long? = null,
) : Exception(message)

/** Turns recorded speech (WAV) into text. Returns "" when nothing was said. */
interface Transcriber {
    fun transcribe(wav: ByteArray): String
}
