package ai.updraft.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun `vosk zip unpacks to the same layout as the fetch script`() {
        val zip = File(tmp.root, "m.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for (name in listOf("vosk-model-small-en-us-0.15/", "vosk-model-small-en-us-0.15/am/", "vosk-model-small-en-us-0.15/am/final.mdl", "vosk-model-small-en-us-0.15/README")) {
                z.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) z.write(name.toByteArray())
                z.closeEntry()
            }
        }
        val out = File(tmp.root, "vosk-en")
        ModelStore.unzip(zip, ModelStore.VOSK.zipRoot!!, out)
        assertTrue(File(out, "am/final.mdl").isFile)
        assertTrue(File(out, "README").isFile)
        assertFalse(File(out, "vosk-model-small-en-us-0.15").exists())
    }

    /** A local server for [body], honouring Range like the real hosts do. Counts requests. */
    private fun serve(body: ByteArray, requests: MutableList<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                requests += range ?: "full"
                val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                ex.sendResponseHeaders(if (range != null) 206 else 200, (body.size - from).toLong())
                ex.responseBody.use { it.write(body, from, body.size - from) }
            }
            start()
        }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun `downloads, resumes a part file, verifies and moves into place`() {
        val body = ByteArray(300_000) { (it * 31).toByte() }
        val requests = ArrayList<String>()
        val server = serve(body, requests)
        try {
            val url = "http://127.0.0.1:${server.address.port}/encoder.ort"
            val model = ModelStore.Model("test-model", "v1", listOf(ModelStore.Remote(url, body.size.toLong(), sha(body))))
            // An earlier attempt got the first 1000 bytes.
            File(tmp.root, "test-model.download").mkdirs()
            File(tmp.root, "test-model.download/encoder.ort.part").writeBytes(body.copyOf(1000))
            val dir = ModelStore.fetch(tmp.root, model)
            assertEquals(File(tmp.root, "test-model"), dir)
            assertTrue(File(dir, "encoder.ort").readBytes().contentEquals(body))
            assertEquals("v1", File(dir, ".version").readText())
            assertEquals(listOf("bytes=1000-"), requests)
            assertFalse(File(tmp.root, "test-model.download").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test fun `a corrupt download is thrown away`() {
        val body = "not the model".toByteArray()
        val server = serve(body, ArrayList())
        try {
            val url = "http://127.0.0.1:${server.address.port}/m.bin"
            val model = ModelStore.Model("bad", "v1", listOf(ModelStore.Remote(url, body.size.toLong(), "0".repeat(64))))
            val e = runCatching { ModelStore.fetch(tmp.root, model) }.exceptionOrNull()
            assertTrue(e?.message.orEmpty().contains("checksum"))
            assertFalse(File(tmp.root, "bad.download/m.bin.part").exists())
            assertFalse(File(tmp.root, "bad").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test fun `sha256 matches a known value`() {
        val f = File(tmp.root, "x").apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ModelStore.sha256(f))
    }

    @Test fun `moonshine list matches the fetch script`() {
        val names = ModelStore.MOONSHINE.files.map { it.fileName }
        assertEquals(
            "adapter.ort cross_kv.ort decoder_kv.ort encoder.ort frontend.model.ort frontend.weights.ort streaming_config.json tokenizer.bin".split(" "),
            names,
        )
        assertTrue(ModelStore.MOONSHINE.files.all { it.sha256.length == 64 && it.size > 0 })
    }

    @Test fun `oversized response is aborted before completing`() {
        val body = ByteArray(100_000) { 7 }
        val server = serve(body, ArrayList())
        try {
            val url = "http://127.0.0.1:${server.address.port}/big.bin"
            val model = ModelStore.Model("oversized", "v1", listOf(ModelStore.Remote(url, 1000L, sha(body))))
            val e = runCatching { ModelStore.fetch(tmp.root, model) }.exceptionOrNull()
            assertTrue(e?.message.orEmpty().contains("exceeded"))
            assertFalse(File(tmp.root, "oversized").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test fun `corrupt staged file with matching size is re-verified`() {
        val body = "good model data".toByteArray()
        val server = serve(body, ArrayList())
        try {
            val url = "http://127.0.0.1:${server.address.port}/m.bin"
            val model = ModelStore.Model("staged", "v1", listOf(ModelStore.Remote(url, body.size.toLong(), sha(body))))
            val staging = File(tmp.root, "staged.download").apply { mkdirs() }
            File(staging, "m.bin").writeBytes("XXXX model data".toByteArray())
            val dir = ModelStore.fetch(tmp.root, model)
            assertTrue(File(dir, "m.bin").readBytes().contentEquals(body))
        } finally {
            server.stop(0)
        }
    }
}
