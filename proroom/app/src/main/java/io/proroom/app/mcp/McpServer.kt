package io.proroom.app.mcp

import io.proroom.app.core.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class RpcError(val code: Int, message: String) : Exception(message)

/**
 * Minimal MCP server speaking JSON-RPC 2.0 over HTTP (Streamable HTTP transport).
 *
 * No external HTTP framework is used on purpose: the APK stays small and the
 * behaviour is easy to audit. Supports POST (requests) and DELETE (session end).
 * GET is answered with 405, which is explicitly allowed by the spec when the
 * server offers no standalone SSE stream.
 */
class McpServer(
    private val port: Int,
    private val token: String,
    private val bindLan: Boolean,
    private val serverName: String,
    private val serverVersion: String,
    private val instructions: String,
    private val dispatcher: (String, JSONObject) -> JSONObject
) {

    companion object {
        private val SUPPORTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        private const val MAX_BODY = 32 * 1024 * 1024
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val active = AtomicInteger(0)

    fun isRunning(): Boolean = running

    fun start() {
        if (running) return
        val addr = if (bindLan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(addr, port), 64)
        serverSocket = ss
        running = true
        acceptThread = Thread({
            AppLog.i("Mcp", "listening on ${addr.hostAddress}:$port")
            while (running) {
                try {
                    val s = ss.accept()
                    if (active.get() > 24) {
                        s.close()
                        continue
                    }
                    pool.execute {
                        active.incrementAndGet()
                        try {
                            handleConnection(s)
                        } catch (t: Throwable) {
                            AppLog.w("Mcp", "connection error: ${t.message}")
                        } finally {
                            active.decrementAndGet()
                            try {
                                s.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (running) AppLog.w("Mcp", "accept failed: ${t.message}")
                }
            }
        }, "mcp-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
    }

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = 300_000
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())

        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            writeJson(output, 400, errorBody(null, -32700, "malformed request line"))
            return
        }
        val method = parts[0].uppercase()
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")

        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            if (headers.size > 100) break
        }

        if (method == "OPTIONS") {
            writeEmpty(output, 204, corsHeaders())
            return
        }

        if (!authorized(headers, query)) {
            writeJson(
                output, 401,
                JSONObject().put("error", "unauthorized").put("hint", "provide Authorization: Bearer <token>").toString(),
                corsHeaders() + mapOf("WWW-Authenticate" to "Bearer realm=\"proroom\"")
            )
            return
        }

        when {
            path == "/health" -> {
                writeJson(
                    output, 200,
                    JSONObject().apply {
                        put("ok", true)
                        put("name", serverName)
                        put("version", serverVersion)
                        put("protocol", "mcp")
                        put("sessions", 0)
                    }.toString(),
                    corsHeaders()
                )
            }

            path == "/" && method == "GET" -> {
                writeJson(
                    output, 200,
                    JSONObject().apply {
                        put("service", "proroom MCP endpoint")
                        put("mcp_url", "/mcp")
                        put("health", "/health")
                        put("usage", "POST JSON-RPC 2.0 to /mcp")
                    }.toString(),
                    corsHeaders() + mapOf("Content-Type" to "application/json; charset=utf-8")
                )
            }

            path != "/mcp" -> writeEmpty(output, 404, corsHeaders())

            method == "GET" -> {
                // No standalone server-initiated stream; allowed by the spec.
                writeJson(
                    output, 405,
                    JSONObject().put("error", "use POST /mcp with JSON-RPC").toString(),
                    corsHeaders() + mapOf("Allow" to "POST, DELETE, OPTIONS")
                )
            }

            method == "DELETE" -> writeEmpty(output, 204, corsHeaders())

            method == "POST" -> {
                val body = try {
                    readBody(input, headers)
                } catch (t: Throwable) {
                    writeJson(output, 413, errorBody(null, -32600, "invalid body: ${t.message}"), corsHeaders())
                    return
                }
                if (body.isEmpty()) {
                    writeJson(output, 400, errorBody(null, -32700, "empty body"), corsHeaders())
                    return
                }
                val text = String(body, Charsets.UTF_8)
                val sessionId = headers["mcp-session-id"] ?: UUID.randomUUID().toString()
                val response = try {
                    handlePayload(text)
                } catch (t: Throwable) {
                    AppLog.e("Mcp", "dispatch crashed", t)
                    errorBody(null, -32603, t.message ?: "internal error")
                }
                val extra = corsHeaders() + mapOf(
                    "Mcp-Session-Id" to sessionId,
                    "Content-Type" to "application/json; charset=utf-8"
                )
                if (response == null) {
                    writeEmpty(output, 202, extra)
                } else {
                    val accept = headers["accept"] ?: ""
                    if (accept.contains("text/event-stream")) {
                        val payload = "event: message\ndata: $response\n\n"
                        writeBytes(output, 200, payload.toByteArray(Charsets.UTF_8), extra + mapOf(
                            "Content-Type" to "text/event-stream; charset=utf-8",
                            "Cache-Control" to "no-cache"
                        ))
                    } else {
                        writeBytes(output, 200, response.toByteArray(Charsets.UTF_8), extra)
                    }
                }
            }

            else -> writeEmpty(output, 405, corsHeaders() + mapOf("Allow" to "POST, GET, DELETE, OPTIONS"))
        }
    }

    /** Returns the response body, or null when the payload was a notification. */
    private fun handlePayload(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) {
            // Batch requests (removed in 2025-06-18 but still used by older clients).
            val arr = JSONArray(trimmed)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val r = handleSingle(item)
                if (r != null) out.put(JSONObject(r))
            }
            return if (out.length() == 0) null else out.toString()
        }
        val obj = JSONObject(trimmed)
        return handleSingle(obj)
    }

    private fun handleSingle(req: JSONObject): String? {
        val method = req.optString("method", "")
        val hasId = req.has("id")
        val id = if (hasId) req.opt("id") else null

        if (!hasId || method.startsWith("notifications/")) return null

        val response = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id ?: JSONObject.NULL)
        }

        return try {
            when (method) {
                "initialize" -> {
                    val params = req.optJSONObject("params") ?: JSONObject()
                    val requested = params.optString("protocolVersion", SUPPORTED_VERSIONS.first())
                    val version = if (SUPPORTED_VERSIONS.contains(requested)) requested else SUPPORTED_VERSIONS.first()
                    response.put("result", JSONObject().apply {
                        put("protocolVersion", version)
                        put("capabilities", JSONObject().apply {
                            put("tools", JSONObject().apply { put("listChanged", false) })
                        })
                        put("serverInfo", JSONObject().apply {
                            put("name", serverName)
                            put("version", serverVersion)
                        })
                        put("instructions", instructions)
                    })
                }

                "ping" -> response.put("result", JSONObject())

                "tools/list" -> response.put("result", JSONObject().put("tools", (dispatcher("__list__", JSONObject())).optJSONArray("tools") ?: JSONArray()))

                "tools/call" -> {
                    val params = req.optJSONObject("params") ?: throw RpcError(-32602, "params required")
                    val name = params.optString("name", "")
                    if (name.isEmpty()) throw RpcError(-32602, "tool name required")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    val result = dispatcher(name, args)
                    response.put("result", result)
                }

                "resources/list" -> response.put("result", JSONObject().put("resources", JSONArray()))
                "prompts/list" -> response.put("result", JSONObject().put("prompts", JSONArray()))
                "logging/setLevel" -> response.put("result", JSONObject())
                else -> throw RpcError(-32601, "method not found: $method")
            }
            response.toString()
        } catch (e: RpcError) {
            errorBody(id, e.code, e.message ?: "error")
        } catch (t: Throwable) {
            AppLog.e("Mcp", "tool '$method' failed", t)
            errorBody(id, -32603, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun errorBody(id: Any?, code: Int, message: String): String = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id ?: JSONObject.NULL)
        put("error", JSONObject().apply {
            put("code", code)
            put("message", message)
        })
    }.toString()

    private fun authorized(headers: Map<String, String>, query: String): Boolean {
        if (token.isEmpty()) return true
        val auth = headers["authorization"] ?: ""
        if (auth.equals("Bearer $token", ignoreCase = true)) return true
        val q = query.split('&').firstOrNull { it.startsWith("token=") }?.substringAfter("token=")
        return q != null && q == token
    }

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "POST, GET, DELETE, OPTIONS",
        "Access-Control-Allow-Headers" to "Content-Type, Authorization, Mcp-Session-Id, Accept, Last-Event-ID",
        "Access-Control-Expose-Headers" to "Mcp-Session-Id",
        "Access-Control-Max-Age" to "86400"
    )

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16384) throw IOException("line too long")
        }
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val te = headers["transfer-encoding"]?.lowercase() ?: ""
        if (te.contains("chunked")) {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: break
                val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: break
                if (size == 0) {
                    // consume trailers
                    while (true) {
                        val l = readLine(input) ?: break
                        if (l.isEmpty()) break
                    }
                    break
                }
                val buf = ByteArray(size)
                readFully(input, buf)
                out.write(buf)
                readLine(input)
                if (out.size() > MAX_BODY) throw IOException("body too large")
            }
            return out.toByteArray()
        }
        val len = headers["content-length"]?.toLongOrNull() ?: 0L
        if (len > MAX_BODY) throw IOException("body too large ($len)")
        if (len <= 0) return ByteArray(0)
        val buf = ByteArray(len.toInt())
        readFully(input, buf)
        return buf
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n <= 0) throw IOException("unexpected end of stream")
            off += n
        }
    }

    private fun writeJson(output: BufferedOutputStream, status: Int, body: String, extra: Map<String, String> = emptyMap()) {
        val headers = HashMap(extra)
        headers.putIfAbsent("Content-Type", "application/json; charset=utf-8")
        writeBytes(output, status, body.toByteArray(Charsets.UTF_8), headers)
    }

    private fun writeEmpty(output: BufferedOutputStream, status: Int, extra: Map<String, String>) {
        writeBytes(output, status, ByteArray(0), extra)
    }

    private fun writeBytes(output: BufferedOutputStream, status: Int, body: ByteArray, extra: Map<String, String>) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Server: proroom\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        else -> "Error"
    }
}
