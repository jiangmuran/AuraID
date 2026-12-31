package com.auraid.app.data

import android.app.Application
import com.auraid.app.data.TestPacks.Person
import com.auraid.app.data.TestPacks.axis
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OtaSyncClientTest {
    private val alice = Person("1", "Alice", axis(0))
    private val bob = Person("2", "Bob", axis(1))
    private val bobWithoutVector = Person("2", "Bob", null)

    private lateinit var store: FacePackStore
    private var server: StaticServer? = null

    @Before
    fun setUp() {
        store = FacePackStore(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        server?.close()
    }

    /** Publishes a two-person pack at revision 2, optionally with a patch from revision 1. */
    private fun publish(patch: ByteArray? = null): StaticServer {
        val full = TestPacks.pack(2, alice, bob)
        val manifest = JSONObject()
            .put("format", "facepack-manifest/1")
            .put("pack_id", TestPacks.PACK_ID)
            .put("latest_revision", 2)
            .put("entity_count", 2)
            .put("embedding_count", 2)
            .put("full_pack", JSONObject().put("file", "full.facepack").put("size_bytes", full.size))
            .put("patches", JSONArray().apply {
                patch?.let {
                    put(JSONObject().put("from_revision", 1).put("to_revision", 2).put("file", "1_to_2.facepatch").put("size_bytes", it.size))
                }
            })
        val files = mutableMapOf("/manifest.json" to manifest.toString().toByteArray(), "/full.facepack" to full)
        patch?.let { files["/1_to_2.facepatch"] = it }
        return StaticServer(files).also { server = it }
    }

    private fun sync(from: StaticServer) = OtaSyncClient(store).syncFromManifestUrl(from.url("manifest.json"), "") {}

    private fun recognize(face: FloatArray) = store.search(face)?.entity?.displayName

    @Test
    fun packThatLostVectorsIsRepairedEvenAtTheLatestRevision() {
        store.importFacePackBytes(TestPacks.pack(2, alice, bobWithoutVector))

        val result = sync(publish())

        assertTrue(result.updated)
        assertEquals("Bob", recognize(axis(1)))
    }

    @Test
    fun intactPackAtTheLatestRevisionIsNotDownloadedAgain() {
        store.importFacePackBytes(TestPacks.pack(2, alice, bob))
        val source = publish()

        assertFalse(sync(source).updated)
        assertEquals(listOf("/manifest.json"), source.requests)
    }

    @Test
    fun packThatLostVectorsFallsBackToTheFullPackWhenAPatchIsAvailable() {
        store.importFacePackBytes(TestPacks.pack(1, alice, bobWithoutVector))
        val textOnlyPatch = TestPacks.patch(
            from = 1, to = 2, entities = listOf(Person("1", "Alice", null)), embeddingCount = 2
        )

        sync(publish(textOnlyPatch))

        assertEquals("Alice", recognize(axis(0)))
        assertEquals("Bob", recognize(axis(1)))
    }

    /** Serves fixed files on localhost and records the requested paths. */
    private class StaticServer(private val files: Map<String, ByteArray>) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = try { socket.accept() } catch (_: IOException) { break }
                    client.use {
                        val lines = it.getInputStream().bufferedReader().lineSequence().takeWhile { line -> line.isNotEmpty() }.toList()
                        val path = lines.first().split(" ")[1]
                        requests += path
                        val body = files[path]
                        val head = "HTTP/1.1 ${if (body != null) "200 OK" else "404 Not Found"}\r\n" +
                            "Content-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n"
                        it.getOutputStream().apply {
                            write(head.toByteArray())
                            body?.let(::write)
                            flush()
                        }
                    }
                }
            }
        }

        fun url(file: String) = "http://127.0.0.1:${socket.localPort}/$file"

        override fun close() = socket.close()
    }
}
