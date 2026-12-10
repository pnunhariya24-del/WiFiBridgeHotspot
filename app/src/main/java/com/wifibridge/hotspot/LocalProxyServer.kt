package com.wifibridge.hotspot

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multi-threaded HTTP & HTTPS (CONNECT) proxy server.
 * Listens on 0.0.0.0:<port> so Wi-Fi Direct clients (192.168.49.x) can route
 * internet traffic through this device's active Wi-Fi connection.
 */
class LocalProxyServer(
    private val port: Int = 8282,
    private val onConnectionCountChanged: (Int) -> Unit = {}
) {
    companion object {
        private const val TAG = "LocalProxyServer"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val SOCKET_TIMEOUT_MS = 60_000
        private const val BUFFER_SIZE = 16 * 1024
        private const val MAX_HEADER_BYTES = 64 * 1024
    }

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", port))
        }
        serverSocket = socket
        val pool = Executors.newCachedThreadPool()
        executor = pool

        pool.execute {
            Log.i(TAG, "Proxy listening on 0.0.0.0:$port")
            while (running.get()) {
                try {
                    val client = socket.accept()
                    client.soTimeout = SOCKET_TIMEOUT_MS
                    pool.execute { handleClient(client) }
                } catch (e: IOException) {
                    if (running.get()) {
                        Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        activeConnections.set(0)
        onConnectionCountChanged(0)
        Log.i(TAG, "Proxy stopped")
    }

    private fun handleClient(client: Socket) {
        val count = activeConnections.incrementAndGet()
        onConnectionCountChanged(count)
        try {
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaders(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]

            if (method == "CONNECT") {
                handleHttpsConnect(client, clientIn, clientOut, target, version)
            } else {
                handleHttpRequest(client, clientIn, clientOut, method, target, version, lines.drop(1))
            }
        } catch (e: Exception) {
            Log.d(TAG, "Client session ended: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: IOException) {
            }
            val remaining = activeConnections.decrementAndGet().coerceAtLeast(0)
            onConnectionCountChanged(remaining)
        }
    }

    private fun handleHttpsConnect(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        target: String,
        version: String
    ) {
        val (host, targetPort) = parseHostPort(target, defaultPort = 443)
        if (host.isEmpty()) {
            sendError(clientOut, 400, "Bad Request")
            return
        }

        val remote = Socket()
        try {
            remote.connect(InetSocketAddress(host, targetPort), CONNECT_TIMEOUT_MS)
            remote.soTimeout = SOCKET_TIMEOUT_MS

            val okResponse = "$version 200 Connection Established\r\nProxy-Agent: WiFiBridge/1.1\r\n\r\n"
            clientOut.write(okResponse.toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            relayBidirectional(client, clientIn, clientOut, remote)
        } catch (e: IOException) {
            sendError(clientOut, 502, "Bad Gateway")
        } finally {
            try {
                remote.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun handleHttpRequest(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        method: String,
        target: String,
        version: String,
        headerLines: List<String>
    ) {
        var host = ""
        var targetPort = 80
        var path = target

        if (target.startsWith("http://", ignoreCase = true)) {
            val uri = try {
                URI(target)
            } catch (_: Exception) {
                sendError(clientOut, 400, "Bad Request")
                return
            }
            host = uri.host ?: ""
            targetPort = if (uri.port > 0) uri.port else 80
            val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            path = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
        } else {
            val hostHeader = headerLines.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                ?.substringAfter(":")?.trim().orEmpty()
            val parsed = parseHostPort(hostHeader, defaultPort = 80)
            host = parsed.first
            targetPort = parsed.second
        }

        if (host.isEmpty()) {
            sendError(clientOut, 400, "Bad Request")
            return
        }

        val rebuilt = StringBuilder()
        rebuilt.append("$method $path $version\r\n")
        for (line in headerLines) {
            if (line.isEmpty()) continue
            if (line.startsWith("Proxy-Connection:", ignoreCase = true)) {
                rebuilt.append("Connection: close\r\n")
            } else if (!line.startsWith("Proxy-", ignoreCase = true)) {
                rebuilt.append(line).append("\r\n")
            }
        }
        rebuilt.append("\r\n")

        val remote = Socket()
        try {
            remote.connect(InetSocketAddress(host, targetPort), CONNECT_TIMEOUT_MS)
            remote.soTimeout = SOCKET_TIMEOUT_MS

            val remoteOut = remote.getOutputStream()
            remoteOut.write(rebuilt.toString().toByteArray(Charsets.ISO_8859_1))
            remoteOut.flush()

            relayBidirectional(client, clientIn, clientOut, remote)
        } catch (e: IOException) {
            sendError(clientOut, 502, "Bad Gateway")
        } finally {
            try {
                remote.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        remote: Socket
    ) {
        val remoteIn = remote.getInputStream()
        val remoteOut = remote.getOutputStream()

        val upstreamTask = executor?.submit {
            pipe(clientIn, remoteOut)
            try {
                remote.shutdownOutput()
            } catch (_: IOException) {
            }
        }

        pipe(remoteIn, clientOut)
        try {
            client.shutdownOutput()
        } catch (_: IOException) {
        }

        try {
            upstreamTask?.get()
        } catch (_: Exception) {
        }
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (running.get()) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: IOException) {
        }
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(1024)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return out.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return null
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = authority.trim()
        if (trimmed.isEmpty()) return "" to defaultPort
        val colonIndex = trimmed.lastIndexOf(':')
        return if (colonIndex > 0 && !trimmed.endsWith("]")) {
            val host = trimmed.substring(0, colonIndex).trim()
            val parsedPort = trimmed.substring(colonIndex + 1).toIntOrNull() ?: defaultPort
            host to parsedPort
        } else {
            trimmed to defaultPort
        }
    }

    private fun sendError(out: OutputStream, code: Int, reason: String) {
        try {
            val response = "HTTP/1.1 $code $reason\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            out.write(response.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        } catch (_: IOException) {
        }
    }
}
