package ai.updraft.app.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Where the speech models live on the phone (noBackupFilesDir/<name>, real files: Vosk and ONNX
 * Runtime can't read assets).
 *
 *  - Bundled in assets (a developer ran scripts/fetch-*.sh): copied out once per version, as before.
 *  - Not bundled (-Pupdraft.bundleModels=false): downloaded in the background on first run from the
 *    same URLs the fetch scripts use, checked against the SHA-256 below, then moved into place.
 *    Until then voice is off; typed commands work.
 */
object ModelStore {
    private const val TAG = "Updraft"

    class Remote(val url: String, val size: Long, val sha256: String) {
        val fileName: String get() = url.substringAfterLast('/')
    }

    /** [zipRoot]: the model is one zip with everything under this folder (stripped on unpack). */
    class Model(val name: String, val version: String, val files: List<Remote>, val zipRoot: String? = null) {
        val bytes: Long get() = files.sumOf { it.size }
    }

    /** Vosk small English (Apache-2.0), the wake word. Same zip as scripts/fetch-models.sh. */
    val VOSK = Model(
        "vosk-en", "small-en-us-0.15",
        listOf(Remote("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip", 41_205_931, "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498")),
        zipRoot = "vosk-model-small-en-us-0.15/",
    )

    private const val MOONSHINE_BASE = "https://download.moonshine.ai/model/tiny-streaming-en/quantized_26_11_02"

    /** Moonshine Tiny Streaming English (MIT), speech-to-text. Same files as scripts/fetch-moonshine.sh. */
    val MOONSHINE = Model(
        "moonshine-en", "tiny-streaming-en/quantized_26_11_02",
        listOf(
            Remote("$MOONSHINE_BASE/adapter.ort", 1_319_616, "c5f9f7cc98c27a965d8e200816f7e5c07b892712bb30cf07444bbde4ffd38199"),
            Remote("$MOONSHINE_BASE/cross_kv.ort", 1_287_504, "5f68900da4ea20f40fbe67bbec36399f0d47faedbd7198b29abd9dc5f472ef9f"),
            Remote("$MOONSHINE_BASE/decoder_kv.ort", 32_748_720, "6564f2c9a19de44195a53e336e07d05108f14babab57105d623bb68b79572d75"),
            Remote("$MOONSHINE_BASE/encoder.ort", 7_675_392, "617e403b2aae48f2474e0b148bf835deb9510bc8692efeabfe27203959a3256e"),
            Remote("$MOONSHINE_BASE/frontend.model.ort", 23_392, "5662679f0e5758646d8eade3bc4b5d9ebda875feb6e696c0cc5f1a08fea2219e"),
            Remote("$MOONSHINE_BASE/frontend.weights.ort", 2_093_416, "55c91d7efab9f7506d7d753131cba72145ff016be3447319fe414a31e13f25b4"),
            Remote("$MOONSHINE_BASE/streaming_config.json", 509, "74fe5ddebd63b17caf59e8a3b18c17547ff7bce1642050edbb1c3962674f8950"),
            Remote("$MOONSHINE_BASE/tokenizer.bin", 249_974, "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d"),
        ),
    )

    /** Backoff between failed attempts: quick at first (flaky Wi-Fi), then every 5 minutes. */
    private val BACKOFF_MS = longArrayOf(2_000, 5_000, 15_000, 60_000, 300_000)

    // One download at a time: the two models share the phone's bandwidth anyway.
    private val downloader = Executors.newSingleThreadExecutor { r -> Thread(r, "updraft-models").apply { isDaemon = true } }
    private val downloading = HashSet<String>()
    private val waiting = HashMap<String, MutableList<(File) -> Unit>>()

    /** The model's directory if it can be used now; otherwise starts the download and returns null. */
    fun dir(context: Context, model: Model): File? = synchronized(model) {
        val dir = File(context.noBackupFilesDir, model.name)
        if (isReady(dir, model)) return dir
        if (bundled(context, model)) {
            dir.deleteRecursively()
            copyAssetDir(context, model.name, dir)
            File(dir, STAMP).writeText(model.version)
            Log.i(TAG, "model ${model.name}: unpacked from the APK")
            return dir
        }
        download(context.applicationContext, model)
        return null
    }

    /** Calls [then] (on the download thread) once the model is in place. */
    fun whenReady(context: Context, model: Model, then: (File) -> Unit) {
        dir(context, model)?.let { then(it); return }
        synchronized(this) { waiting.getOrPut(model.name) { ArrayList() } += then }
        // It may have finished between the check and registering.
        File(context.noBackupFilesDir, model.name).takeIf { isReady(it, model) }?.let { notifyReady(model, it) }
    }

    /** Blocks until the model is in place, or returns null once [keepWaiting] says stop. */
    fun await(context: Context, model: Model, keepWaiting: () -> Boolean): File? {
        dir(context, model)?.let { return it }
        val dir = File(context.noBackupFilesDir, model.name)
        while (keepWaiting()) {
            if (isReady(dir, model)) return dir
            Thread.sleep(500)
        }
        return null
    }

    private fun isReady(dir: File, model: Model) = File(dir, STAMP).let { it.exists() && it.readText() == model.version }

    private fun bundled(context: Context, model: Model) = context.assets.list(model.name).orEmpty().isNotEmpty()

    private fun copyAssetDir(context: Context, path: String, out: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            out.parentFile?.mkdirs()
            context.assets.open(path).use { input -> out.outputStream().use { input.copyTo(it, 1 shl 16) } }
            return
        }
        out.mkdirs()
        for (child in children) copyAssetDir(context, "$path/$child", File(out, child))
    }

    private fun download(context: Context, model: Model) {
        synchronized(this) { if (!downloading.add(model.name)) return }
        Log.i(TAG, "model ${model.name}: not in the APK, downloading ${model.bytes / 1_000_000} MB in the background")
        downloader.execute {
            var attempt = 0
            while (true) {
                try {
                    val dir = fetch(context.noBackupFilesDir, model)
                    synchronized(this) { downloading.remove(model.name) }
                    notifyReady(model, dir)
                    return@execute
                } catch (e: Exception) {
                    val wait = BACKOFF_MS[minOf(attempt, BACKOFF_MS.lastIndex)]
                    attempt++
                    Log.w(TAG, "model ${model.name}: download failed (attempt $attempt: ${e.message}); retrying in ${wait / 1000}s")
                    Thread.sleep(wait)
                }
            }
        }
    }

    private fun notifyReady(model: Model, dir: File) {
        val calls = synchronized(this) { waiting.remove(model.name).orEmpty() }
        // A listener that's gone (e.g. its service was closed) must not break the others.
        calls.forEach { runCatching { it(dir) }.onFailure { e -> Log.w(TAG, "model ${model.name}: listener failed: ${e.message}") } }
    }

    /** Downloads every file (resuming .part files), verifies them, and moves the model into place. */
    internal fun fetch(root: File, model: Model): File {
        val started = SystemClock.elapsedRealtime()
        // Finished, verified files stay in the staging folder, so a retry only fetches what's missing.
        val staging = File(root, "${model.name}.download").apply { mkdirs() }
        for (remote in model.files) {
            val file = File(staging, remote.fileName)
            if (file.length() == remote.size) {
                if (sha256(file) == remote.sha256) continue
                file.delete()
            }
            val part = File(staging, remote.fileName + ".part")
            get(remote, part)
            val sha = sha256(part)
            if (sha != remote.sha256) {
                part.delete()
                throw IOException("${remote.fileName}: checksum mismatch")
            }
            check(part.renameTo(file)) { "can't rename ${part.name}" }
        }
        val ready = if (model.zipRoot == null) staging else {
            File(root, "${model.name}.unzip").also { out ->
                out.deleteRecursively()
                unzip(File(staging, model.files.single().fileName), model.zipRoot, out)
            }
        }
        File(ready, STAMP).writeText(model.version)
        val dir = File(root, model.name)
        dir.deleteRecursively()
        check(ready.renameTo(dir)) { "can't move ${model.name} into place" }
        staging.deleteRecursively()
        Log.i(TAG, "model ${model.name}: downloaded and verified in ${(SystemClock.elapsedRealtime() - started) / 1000}s")
        return dir
    }

    /** One file over HTTP, appending to [part] if a previous attempt got part of it. */
    private fun get(remote: Remote, part: File) {
        var have = part.length().takeIf { it < remote.size } ?: 0L
        val conn = URL(remote.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        try {
            when (conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {}
                HttpURLConnection.HTTP_OK -> have = 0 // the server ignored the range: start over
                else -> throw IOException("${remote.fileName}: HTTP ${conn.responseCode}")
            }
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(have)
                out.seek(have)
                conn.inputStream.use { input ->
                    val buf = ByteArray(1 shl 16)
                    var nextLog = have + LOG_EVERY
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        have += n
                        if (have > remote.size) {
                            throw IOException("${remote.fileName}: response exceeded ${remote.size} bytes")
                        }
                        if (have >= nextLog) {
                            Log.i(TAG, "model: ${remote.fileName} ${have * 100 / remote.size}%")
                            nextLog += LOG_EVERY
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (have != remote.size) throw IOException("${remote.fileName}: got $have of ${remote.size} bytes")
    }

    /** Unzips the entries under [prefix] into [out], without the prefix (the layout the fetch script makes). */
    internal fun unzip(zip: File, prefix: String, out: File) {
        val base = out.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                val name = entry.name.removePrefix(prefix)
                if (name == entry.name || name.isEmpty()) continue
                val file = File(out, name)
                // Never write outside the target folder ("../" in an entry name).
                if (!file.canonicalPath.startsWith(base)) throw IOException("bad zip entry ${entry.name}")
                if (entry.isDirectory) file.mkdirs()
                else { file.parentFile?.mkdirs(); file.outputStream().use { z.copyTo(it, 1 shl 16) } }
            }
        }
    }

    internal fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private const val STAMP = ".version"
    private const val LOG_EVERY = 10_000_000L
}
