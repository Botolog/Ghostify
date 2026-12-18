package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MStreamClientTest {

    private data class JsonCall(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
    )

    private data class UploadCall(
        val url: String,
        val headers: Map<String, String>,
        val file: File,
        val fieldName: String,
    )

    private data class DownloadCall(
        val url: String,
        val headers: Map<String, String>,
        val destination: File,
    )

    private class FakeTransport : MStreamHttpTransport {
        val jsonCalls = ArrayList<JsonCall>()
        val uploadCalls = ArrayList<UploadCall>()
        val downloadCalls = ArrayList<DownloadCall>()
        private val queuedJson = ArrayDeque<MStreamHttpResponse>()
        private val queuedUpload = ArrayDeque<MStreamHttpResponse>()
        private val queuedDownload = ArrayDeque<MStreamHttpResponse>()
        var uploadError: Throwable? = null

        fun enqueueJson(response: MStreamHttpResponse) = queuedJson.addLast(response)
        fun enqueueUpload(response: MStreamHttpResponse) = queuedUpload.addLast(response)
        fun enqueueDownload(response: MStreamHttpResponse) = queuedDownload.addLast(response)

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): MStreamHttpResponse {
            jsonCalls += JsonCall(method, url, headers, body?.toString(Charsets.UTF_8))
            return queuedJson.removeFirstOrNull() ?: ok("{}")
        }

        override fun upload(
            url: String,
            headers: Map<String, String>,
            file: File,
            fieldName: String,
        ): MStreamHttpResponse {
            uploadCalls += UploadCall(url, headers, file, fieldName)
            uploadError?.let { throw it }
            return queuedUpload.removeFirstOrNull() ?: ok("{}")
        }

        override fun download(
            url: String,
            headers: Map<String, String>,
            destination: File,
        ): MStreamHttpResponse {
            downloadCalls += DownloadCall(url, headers, destination)
            val response = queuedDownload.removeFirstOrNull() ?: ok("")
            if (response.statusCode in 200..299) {
                destination.writeBytes(response.body)
            }
            return response
        }

        companion object {
            fun ok(body: String) = MStreamHttpResponse(200, body.toByteArray())
            fun error(code: Int, body: String = "{\"error\":\"nope\"}") =
                MStreamHttpResponse(code, body.toByteArray())
        }
    }

    private fun client(
        transport: FakeTransport,
        baseUrl: String = "https://music.example.com",
    ) = MStreamClient(
        baseUrl = baseUrl,
        username = "alice",
        credential = "s3cret",
        transport = transport,
    )

    @Test
    fun loginAuthenticatesOnceAndSendsJsonCredentials() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(
            FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music","Podcasts"]}"""),
        )
        transport.enqueueJson(
            FakeTransport.ok("""[{"name":"Road"},{"name":"Chill"}]"""),
        )
        val client = client(transport)

        val names = client.listPlaylists()

        assertEquals(listOf("Road", "Chill"), names)
        assertEquals(2, transport.jsonCalls.size)
        val login = transport.jsonCalls[0]
        assertEquals("POST", login.method)
        assertEquals("https://music.example.com/api/v1/auth/login", login.url)
        val body = SimpleJson.parse(login.body!!) as Map<*, *>
        assertEquals("alice", body["username"])
        assertEquals("s3cret", body["password"])
        val getall = transport.jsonCalls[1]
        assertEquals("GET", getall.method)
        assertEquals("https://music.example.com/api/v1/playlist/getall", getall.url)
        assertEquals("jwt-1", getall.headers["x-access-token"])
    }

    @Test
    fun authenticateReturnsVirtualLibrariesAndReusesSession() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(
            FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music","Archive/"]}"""),
        )
        val client = client(transport)

        val first = client.authenticate()
        val second = client.authenticate()

        assertEquals(listOf("Music", "Archive/"), first.vpaths)
        assertEquals(first, second)
        assertEquals(1, transport.jsonCalls.size)
    }

    @Test
    fun loginFailureMapsToUnauthorized() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.error(401, """{"error":"bad login"}"""))
        val client = client(transport)

        val error = expectMStreamError { client.authenticate() }
        assertEquals(MStreamErrorKind.UNAUTHORIZED, error.kind)
        assertTrue(error.message!!.contains("username and password"))
    }

    @Test
    fun loginWithoutTokenIsMalformedResponse() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"vpaths":[]}"""))
        val client = client(transport)

        val error = expectMStreamError { client.authenticate() }
        assertEquals(MStreamErrorKind.MALFORMED_RESPONSE, error.kind)
    }

    @Test
    fun loadPlaylistParsesIndexedMetadataAndFallsBackForUnindexedEntries() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(
            FakeTransport.ok(
                """[
                    {"id":"track-1","filepath":"Music/Artist - Song One.mp3",
                     "metadata":{"title":"Song One","artist":"Artist","album":"Album",
                                 "duration":180,"bitrate":"320kbps"}},
                    {"filepath":"Music/Folder/Plain Track.mp3","metadata":{}}
                ]""",
            ),
        )
        val client = client(transport)

        val entries = client.loadPlaylist("Road Trip")

        assertEquals(2, entries.size)
        val indexed = entries[0]
        assertEquals("track-1", indexed.id)
        assertEquals("Music/Artist - Song One.mp3", indexed.filepath)
        assertEquals("Song One", indexed.title)
        assertEquals("Artist", indexed.artists)
        assertEquals("Album", indexed.album)
        assertEquals(180000, indexed.durationMs)
        assertEquals(320, indexed.bitrate)
        val unindexed = entries[1]
        assertEquals("Plain Track", unindexed.title)
        assertEquals("Unknown Artist", unindexed.artists)
        val loadCall = transport.jsonCalls[1]
        assertEquals("https://music.example.com/api/v1/playlist/load", loadCall.url)
        assertEquals("Road Trip", (SimpleJson.parse(loadCall.body!!) as Map<*, *>)["playlistname"])
    }

    @Test
    fun savePlaylistSendsTitleAndTrackPaths() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("{}"))
        val client = client(transport)

        client.savePlaylist("Road", listOf("Music/Ghostify/a.mp3", "Music/Ghostify/b.mp3"))

        val call = transport.jsonCalls[1]
        assertEquals("POST", call.method)
        assertEquals("https://music.example.com/api/v1/playlist/save", call.url)
        assertEquals("jwt-1", call.headers["x-access-token"])
        val body = SimpleJson.parse(call.body!!) as Map<*, *>
        assertEquals("Road", body["title"])
        assertEquals(listOf("Music/Ghostify/a.mp3", "Music/Ghostify/b.mp3"), body["songs"])
    }

    @Test
    fun renamePlaylistSendsOldAndNewNames() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("{}"))
        val client = client(transport)

        client.renamePlaylist("Old", "New")

        val call = transport.jsonCalls[1]
        assertEquals("https://music.example.com/api/v1/playlist/rename", call.url)
        val body = SimpleJson.parse(call.body!!) as Map<*, *>
        assertEquals("Old", body["oldName"])
        assertEquals("New", body["newName"])
    }

    @Test
    fun playlistCallRetriesOnceAfterUnauthorized() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.error(401))
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-2","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("""[{"name":"Road"}]"""))
        val client = client(transport)

        val result = client.listPlaylists()

        assertEquals(listOf("Road"), result)
        assertEquals(4, transport.jsonCalls.size)
        assertEquals("jwt-1", transport.jsonCalls[1].headers["x-access-token"])
        assertEquals("jwt-2", transport.jsonCalls[3].headers["x-access-token"])
    }

    @Test
    fun uploadSendsMultipartFileWithEncodedLocationHeader() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueUpload(FakeTransport.ok("{}"))
        val file = Files.createTempFile("ghostify-upload", ".mp3").toFile()
        file.writeBytes(byteArrayOf(1, 2, 3))
        val client = client(transport)

        client.uploadAudio(file, "/My Music/Ghostify")

        assertEquals(1, transport.uploadCalls.size)
        val call = transport.uploadCalls.single()
        assertEquals("https://music.example.com/api/v1/file-explorer/upload", call.url)
        assertEquals("file", call.fieldName)
        assertEquals(file, call.file)
        assertEquals("/My%20Music/Ghostify", call.headers["data-location"])
        assertEquals("jwt-1", call.headers["x-access-token"])
        file.delete()
    }

    @Test
    fun uploadRetriesOnceAfterUnauthorized() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueUpload(FakeTransport.error(401))
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-2","vpaths":["Music"]}"""))
        transport.enqueueUpload(FakeTransport.ok("{}"))
        val file = Files.createTempFile("ghostify-upload", ".mp3").toFile()
        file.writeBytes(byteArrayOf(9))
        val client = client(transport)

        client.uploadAudio(file, "/Music/Ghostify")

        assertEquals(2, transport.uploadCalls.size)
        assertEquals("jwt-1", transport.uploadCalls[0].headers["x-access-token"])
        assertEquals("jwt-2", transport.uploadCalls[1].headers["x-access-token"])
        file.delete()
    }

    @Test
    fun uploadFailureMapsToUploadFailedAndNetworkErrorsAreTyped() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueUpload(FakeTransport.error(500, """{"error":"disk full"}"""))
        val file = Files.createTempFile("ghostify-upload", ".mp3").toFile()
        file.writeBytes(byteArrayOf(1))
        val client = client(transport)

        val failure = expectMStreamError { client.uploadAudio(file, "/Music/Ghostify") }
        assertEquals(MStreamErrorKind.UPLOAD_FAILED, failure.kind)
        assertTrue(failure.message!!.contains("disk full"))

        val networkTransport = FakeTransport()
        networkTransport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        networkTransport.uploadError = java.io.IOException("offline")
        val networkClient = client(networkTransport)
        val networkError = expectMStreamError { networkClient.uploadAudio(file, "/Music/Ghostify") }
        assertEquals(MStreamErrorKind.NETWORK, networkError.kind)
        file.delete()
    }

    @Test
    fun probeAudioUsesHeadAndParsesExistingSizeAndMissingFile() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(
            MStreamHttpResponse(
                statusCode = 200,
                headers = mapOf("content-length" to "1234"),
            ),
        )
        val client = client(transport)

        val found = client.probeAudio("Music/Ghostify/Road/a.mp3")

        assertEquals(MStreamRemoteFile(exists = true, size = 1234), found)
        val probeCall = transport.jsonCalls[1]
        assertEquals("HEAD", probeCall.method)
        assertEquals(
            "https://music.example.com/media/Music/Ghostify/Road/a.mp3",
            probeCall.url,
        )
        assertEquals("jwt-1", probeCall.headers["x-access-token"])

        val missingTransport = FakeTransport()
        missingTransport.enqueueJson(FakeTransport.ok("""{"token":"jwt-2","vpaths":["Music"]}"""))
        missingTransport.enqueueJson(FakeTransport.error(404))
        val missingClient = client(missingTransport)
        assertEquals(
            MStreamRemoteFile(exists = false),
            missingClient.probeAudio("Music/Ghostify/Road/gone.mp3"),
        )
    }

    @Test
    fun probeAudioReturnsNullWhenHeadIsUnsupportedAndRetriesUnauthorized() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.error(405))
        val client = client(transport)
        assertNull(client.probeAudio("Music/Ghostify/Road/a.mp3"))

        val retryTransport = FakeTransport()
        retryTransport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        retryTransport.enqueueJson(FakeTransport.error(401))
        retryTransport.enqueueJson(FakeTransport.ok("""{"token":"jwt-2","vpaths":["Music"]}"""))
        retryTransport.enqueueJson(
            MStreamHttpResponse(statusCode = 200, headers = mapOf("content-length" to "7")),
        )
        val retryClient = client(retryTransport)
        assertEquals(
            MStreamRemoteFile(exists = true, size = 7),
            retryClient.probeAudio("Music/Ghostify/Road/a.mp3"),
        )
        assertEquals(4, retryTransport.jsonCalls.size)
        assertEquals("HEAD", retryTransport.jsonCalls[3].method)
    }

    @Test
    fun downloadStreamsEncodedVirtualPathAndRetriesUnauthorized() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueDownload(FakeTransport.error(401))
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-2","vpaths":["Music"]}"""))
        transport.enqueueDownload(FakeTransport.ok("audio-bytes"))
        val destination = Files.createTempFile("ghostify-download", ".mp3").toFile()
        val client = client(transport)

        client.downloadAudio("Music/Ghostify/Artist - Song.mp3", destination)

        assertEquals("audio-bytes", destination.readText())
        assertEquals(2, transport.downloadCalls.size)
        assertEquals(
            "https://music.example.com/media/Music/Ghostify/Artist%20-%20Song.mp3",
            transport.downloadCalls.last().url,
        )
        assertEquals("jwt-2", transport.downloadCalls.last().headers["x-access-token"])
        destination.delete()
    }

    @Test
    fun downloadServerErrorDeletesPartialFileAndMapsKind() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueDownload(FakeTransport.error(404, """{"error":"missing file"}"""))
        val destination = Files.createTempFile("ghostify-download", ".mp3").toFile()
        val client = client(transport)

        val error = expectMStreamError { client.downloadAudio("Music/missing.mp3", destination) }

        assertEquals(MStreamErrorKind.DOWNLOAD_FAILED, error.kind)
        assertTrue(error.message!!.contains("missing file"))
        assertFalse(destination.exists())
    }

    @Test
    fun uploadsAllowedReadsNoUploadFlagFromPing() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("""{"noUpload":true,"vpaths":["Music"]}"""))
        val client = client(transport)

        val allowed = client.uploadsAllowed()

        assertFalse(allowed)
        val ping = transport.jsonCalls[1]
        assertEquals("GET", ping.method)
        assertEquals("https://music.example.com/api/v1/ping", ping.url)
        assertEquals("jwt-1", ping.headers["x-access-token"])
    }

    @Test
    fun uploadsAllowedDefaultsTrueWhenServerDoesNotReportTheFlag() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("""{"noUpload":false,"vpaths":["Music"]}"""))
        val client = client(transport)

        assertTrue(client.uploadsAllowed())
    }

    @Test
    fun uploadPermissionDeniedMapsToActionableMessage() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueUpload(FakeTransport.error(403, """{"error":"Uploading Disabled"}"""))
        val file = Files.createTempFile("ghostify-upload", ".mp3").toFile()
        file.writeBytes(byteArrayOf(1))
        val client = client(transport)

        val failure = expectMStreamError { client.uploadAudio(file, "/Music/Ghostify") }

        assertEquals(MStreamErrorKind.UPLOAD_FAILED, failure.kind)
        assertTrue(failure.message!!.contains("Uploading Disabled"))
        assertTrue(failure.message!!.contains("Allow Upload"))
        file.delete()
    }

    @Test
    fun emptyDownloadIsRejected() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueDownload(FakeTransport.ok(""))
        val destination = File.createTempFile("ghostify-download", ".mp3")
        val client = client(transport)

        val error = expectMStreamError { client.downloadAudio("Music/empty.mp3", destination) }

        assertEquals(MStreamErrorKind.DOWNLOAD_FAILED, error.kind)
        assertFalse(destination.exists())
    }

    @Test
    fun clientRejectsCleartextBaseUrl() {
        val transport = FakeTransport()
        val error = assertThrows(MStreamException::class.java) {
            MStreamClient("http://music.example.com", "alice", "s3cret", transport)
        }
        assertEquals(MStreamErrorKind.INSECURE_URL, error.kind)
    }

    @Test
    fun reverseProxyPathPrefixIsPreservedInApiUrls() = runTest {
        val transport = FakeTransport()
        transport.enqueueJson(FakeTransport.ok("""{"token":"jwt-1","vpaths":["Music"]}"""))
        transport.enqueueJson(FakeTransport.ok("[]"))
        val client = client(transport, baseUrl = "https://example.com/mstream/")

        client.listPlaylists()

        assertEquals("https://example.com/mstream/api/v1/auth/login", transport.jsonCalls[0].url)
        assertEquals(
            "https://example.com/mstream/api/v1/playlist/getall",
            transport.jsonCalls[1].url,
        )
    }

    private suspend fun expectMStreamError(block: suspend () -> Unit): MStreamException {
        try {
            block()
        } catch (e: MStreamException) {
            return e
        }
        throw AssertionError("Expected an MStreamException")
    }

    private fun runTest(block: suspend () -> Unit) {
        kotlinx.coroutines.test.runTest { block() }
    }
}
