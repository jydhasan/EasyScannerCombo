package com.example.easyscanner

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny LAN file server for the EasyScanner desktop app.
 *
 * Exposes the scans folder over HTTP (GET only) and advertises the server on the local
 * network with a UDP broadcast so the desktop app can discover it automatically.
 *
 * Endpoints:
 *   GET /api/info
 *   GET /api/list?path=<relative path>
 *   GET /api/download?path=<relative path to file>
 */
class TransferServer(
    rootDir: File,
    private val deviceName: String,
    val port: Int = DEFAULT_PORT
) {
    companion object {
        const val DEFAULT_PORT = 8756
        const val DISCOVERY_PORT = 8755
        private const val DISCOVERY_TAG = "EASYSCANNER"
        private const val DISCOVERY_INTERVAL_MS = 2000L
        private const val BUFFER_SIZE = 64 * 1024
    }

    private val root: File = rootDir.canonicalFile.apply { mkdirs() }
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private var executor: ExecutorService? = null

    val localIp: String?
        get() = findLocalIpv4()

    @Synchronized
    fun start() {
        if (running.get()) return
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            serverSocket = socket
            executor = Executors.newCachedThreadPool()
            running.set(true)

            Thread({ acceptLoop(socket) }, "EasyScanner-http").apply {
                isDaemon = true
                start()
            }

            discoverySocket = try {
                DatagramSocket().apply { broadcast = true }
            } catch (_: Exception) {
                null
            }
            Thread({ discoveryLoop() }, "EasyScanner-discovery").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            cleanup()
            throw e
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) {
            cleanup()
            return
        }
        cleanup()
    }

    private fun cleanup() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            discoverySocket?.close()
        } catch (_: Exception) {
        }
        discoverySocket = null
        executor?.shutdownNow()
        executor = null
    }

    // ---------------------------------------------------------------- HTTP server

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            val pool = executor
            if (pool == null) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
                break
            }
            try {
                pool.execute { handleClient(client) }
            } catch (_: Exception) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15000
            socket.tcpNoDelay = true

            val reader = BufferedReader(InputStreamReader(socket.getInputStream()), 4096)
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendText(socket, 400, "Bad Request", "Bad request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            if (method != "GET") {
                sendText(socket, 405, "Method Not Allowed", "Only GET is supported")
                return
            }

            val target = parts[1]
            val queryIndex = target.indexOf('?')
            val rawPath = if (queryIndex >= 0) target.substring(0, queryIndex) else target
            val query = if (queryIndex >= 0) target.substring(queryIndex + 1) else ""
            val params = parseQuery(query)

            when (rawPath.ifEmpty { "/" }) {
                "/" -> sendText(
                    socket,
                    200,
                    "OK",
                    "EasyScanner transfer server is running.\nOpen the EasyScanner desktop app to browse files.",
                    "text/plain; charset=utf-8"
                )
                "/api/info" -> handleInfo(socket)
                "/api/list" -> handleList(socket, params["path"].orEmpty())
                "/api/download" -> handleDownload(socket, params["path"].orEmpty())
                else -> sendText(socket, 404, "Not Found", "Not found")
            }
        } catch (_: Exception) {
            // Client disconnected or send failed; nothing else to do.
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleInfo(socket: Socket) {
        val json = JSONObject().apply {
            put("app", "EasyScanner")
            put("device", deviceName)
            put("port", port)
            put("version", 1)
        }
        sendText(socket, 200, "OK", json.toString(), "application/json; charset=utf-8")
    }

    private fun handleList(socket: Socket, rawPath: String) {
        val dir = resolve(rawPath)
        if (dir == null) {
            sendText(socket, 400, "Bad Request", "Invalid path")
            return
        }
        if (!dir.exists()) {
            sendText(socket, 404, "Not Found", "Folder not found")
            return
        }
        if (!dir.isDirectory) {
            sendText(socket, 400, "Bad Request", "Not a folder")
            return
        }

        val children = dir.listFiles()
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .orEmpty()

        val items = JSONArray()
        children.forEach { file ->
            items.put(
                JSONObject().apply {
                    put("name", file.name)
                    put("path", relativePath(file))
                    put("isDir", file.isDirectory)
                    put("size", if (file.isDirectory) 0L else file.length())
                    put("modified", file.lastModified())
                }
            )
        }

        val response = JSONObject().apply {
            put("path", relativePath(dir))
            put("parent", if (dir.path == root.path) JSONObject.NULL else relativePath(dir.parentFile ?: root))
            put("items", items)
        }
        sendText(socket, 200, "OK", response.toString(), "application/json; charset=utf-8")
    }

    private fun handleDownload(socket: Socket, rawPath: String) {
        val file = resolve(rawPath)
        if (file == null) {
            sendText(socket, 400, "Bad Request", "Invalid path")
            return
        }
        if (!file.exists()) {
            sendText(socket, 404, "Not Found", "File not found")
            return
        }
        if (!file.isFile) {
            sendText(socket, 400, "Bad Request", "Not a file")
            return
        }

        val length = file.length()
        val safeName = file.name.replace("\"", "_")
        val encodedName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val contentType = if (file.extension.equals("pdf", ignoreCase = true)) {
            "application/pdf"
        } else {
            "application/octet-stream"
        }

        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $length\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"; filename*=UTF-8''$encodedName\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }

        val output = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
        output.write(header.toByteArray(Charsets.US_ASCII))
        FileInputStream(file).use { input ->
            input.copyTo(output, BUFFER_SIZE)
        }
        output.flush()
    }

    // ---------------------------------------------------------------- Helpers

    private fun resolve(relativePath: String): File? {
        val cleaned = relativePath.replace('\\', '/').trim().trim('/')
        val candidate = if (cleaned.isEmpty()) root else File(root, cleaned)
        val canonical = try {
            candidate.canonicalFile
        } catch (_: Exception) {
            return null
        }
        return if (canonical.path == root.path ||
            canonical.path.startsWith(root.path + File.separator)
        ) {
            canonical
        } else {
            null
        }
    }

    private fun relativePath(file: File): String {
        val rel = try {
            file.canonicalFile.relativeTo(root).path
        } catch (_: Exception) {
            ""
        }
        return rel.replace(File.separatorChar, '/')
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val result = HashMap<String, String>()
        query.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val separator = pair.indexOf('=')
            val key = if (separator >= 0) pair.substring(0, separator) else pair
            val value = if (separator >= 0) pair.substring(separator + 1) else ""
            try {
                result[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun sendText(
        socket: Socket,
        code: Int,
        reason: String,
        body: String,
        contentType: String = "text/plain; charset=utf-8"
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        val output = BufferedOutputStream(socket.getOutputStream())
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    // ---------------------------------------------------------------- Discovery broadcast

    private fun discoveryLoop() {
        val socket = discoverySocket ?: return
        val payload = "$DISCOVERY_TAG|$port|$deviceName".toByteArray(Charsets.UTF_8)
        while (running.get()) {
            try {
                val targets = broadcastAddresses()
                if (targets.isEmpty()) {
                    try {
                        targets.add(InetAddress.getByName("255.255.255.255"))
                    } catch (_: Exception) {
                    }
                }
                targets.forEach { address ->
                    try {
                        socket.send(DatagramPacket(payload, payload.size, address, DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
            try {
                Thread.sleep(DISCOVERY_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun broadcastAddresses(): MutableList<InetAddress> {
        val result = ArrayList<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (interfaceAddress in nif.interfaceAddresses) {
                    val address = interfaceAddress.address
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        interfaceAddress.broadcast?.let { broadcast ->
                            if (!result.contains(broadcast)) result.add(broadcast)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun findLocalIpv4(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val ip = address.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            return fallback
        } catch (_: Exception) {
            return null
        }
    }
}
