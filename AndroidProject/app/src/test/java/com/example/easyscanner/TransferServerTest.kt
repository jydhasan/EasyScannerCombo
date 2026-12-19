package com.example.easyscanner

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files

class TransferServerTest {

    private lateinit var tempRoot: File
    private lateinit var server: TransferServer
    private var port: Int = 0

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("easyscanner-test").toFile()
        File(tempRoot, "Scans/2024").mkdirs()
        File(tempRoot, "Scans/2024/report.pdf").writeBytes(ByteArray(5000) { (it % 251).toByte() })
        File(tempRoot, "empty-folder").mkdirs()

        port = ServerSocket(0).use { it.localPort }
        server = TransferServer(tempRoot, "TestPhone", port)
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tempRoot.deleteRecursively()
    }

    private fun open(path: String): HttpURLConnection =
        (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 5000
        }

    private fun getText(path: String): Pair<Int, String> {
        val conn = open(path)
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return code to body
    }

    @Test
    fun infoEndpointReturnsDeviceInfo() {
        val (code, body) = getText("/api/info")
        assertEquals(200, code)
        val json = JSONObject(body)
        assertEquals("EasyScanner", json.getString("app"))
        assertEquals("TestPhone", json.getString("device"))
    }

    @Test
    fun listEndpointListsFoldersFirstAndFilesWithSizes() {
        val (code, body) = getText("/api/list?path=")
        assertEquals(200, code)
        val json = JSONObject(body)
        assertEquals("", json.getString("path"))
        val items = json.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("empty-folder", items.getJSONObject(0).getString("name"))
        assertTrue(items.getJSONObject(0).getBoolean("isDir"))
        assertEquals("Scans", items.getJSONObject(1).getString("name"))

        val (nestedCode, nestedBody) = getText("/api/list?path=" + URLEncoder.encode("Scans/2024", "UTF-8"))
        assertEquals(200, nestedCode)
        val nested = JSONObject(nestedBody)
        assertEquals("Scans/2024", nested.getString("path"))
        assertEquals("Scans", nested.getString("parent"))
        val files = nested.getJSONArray("items")
        assertEquals(1, files.length())
        assertEquals("report.pdf", files.getJSONObject(0).getString("name"))
        assertEquals(5000L, files.getJSONObject(0).getLong("size"))
    }

    @Test
    fun downloadEndpointStreamsExactBytes() {
        val path = URLEncoder.encode("Scans/2024/report.pdf", "UTF-8")
        val conn = open("/api/download?path=$path")
        assertEquals(200, conn.responseCode)
        assertEquals(5000L, conn.contentLengthLong)
        assertEquals("application/pdf", conn.contentType)
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        assertTrue(bytes.contentEquals(ByteArray(5000) { (it % 251).toByte() }))
    }

    @Test
    fun traversalIsRejected() {
        val (code, _) = getText("/api/list?path=" + URLEncoder.encode("../", "UTF-8"))
        assertEquals(400, code)
        val (downloadCode, _) = getText("/api/download?path=" + URLEncoder.encode("../../etc/passwd", "UTF-8"))
        assertEquals(400, downloadCode)
    }

    @Test
    fun missingPathsReturnNotFound() {
        val (listCode, _) = getText("/api/list?path=does-not-exist")
        assertEquals(404, listCode)
        val (downloadCode, _) = getText("/api/download?path=missing.pdf")
        assertEquals(404, downloadCode)
    }
}
