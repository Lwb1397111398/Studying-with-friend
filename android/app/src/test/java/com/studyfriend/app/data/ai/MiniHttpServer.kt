package com.studyfriend.app.data.ai

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** handler 写响应用；HTTP/1.0 + Connection: close，靠 EOF 结束（HttpURLConnection 兼容） */
class MiniResponse(private val raw: OutputStream) {
    fun status(code: Int, reason: String = "OK") {
        raw.write("HTTP/1.0 $code $reason\r\nConnection: close\r\n\r\n".toByteArray())
        raw.flush()
    }

    /** JSON 响应：200 + application/json（GET /models 等非流式端点用） */
    fun json(body: String) {
        raw.write("HTTP/1.0 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\n\r\n".toByteArray())
        raw.write(body.toByteArray(Charsets.UTF_8))
        raw.flush()
    }

    /**
     * 非 2xx 响应 + JSON body（2026-12-11）：429 既可能是限流也可能是额度耗尽，
     * 分类靠响应体区分，测试必须能把 body 递出来。
     */
    fun errorBody(code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        raw.write(
            ("HTTP/1.0 $code Error\r\nConnection: close\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n\r\n").toByteArray(),
        )
        raw.write(bytes)
        raw.flush()
    }

    /** SSE：每块包成 data: 行（引号/反斜杠转义）；[done]=是否补 [DONE]（错测中转不发 [DONE] 的兼容模式） */
    fun sse(chunks: List<String>, done: Boolean = true) {
        raw.write("HTTP/1.0 200 OK\r\nConnection: close\r\nContent-Type: text/event-stream\r\n\r\n".toByteArray())
        chunks.forEach { chunk ->
            val esc = chunk.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
            raw.write("data: {\"choices\":[{\"delta\":{\"content\":\"$esc\"}}]}\n\n".toByteArray())
        }
        if (done) raw.write("data: [DONE]\n\n".toByteArray())
        raw.flush()
    }

    /** 200 头之后一个字节都不发就关连接：模拟「服务端 200 后立刻断流」（网关抖动/中间设备掐连接） */
    fun eofWithoutData() {
        raw.write("HTTP/1.0 200 OK\r\nConnection: close\r\nContent-Type: text/event-stream\r\n\r\n".toByteArray())
        raw.flush()
    }
}

/**
 * 测试专用迷你 HTTP 服务器（127.0.0.1，仅支持单请求短连接）。
 * com.sun.net.httpserver 在 AGP --release 下不可见，故用 ServerSocket 手写。
 */
class MiniHttpServer(
    private val handler: (path: String, headers: Map<String, String>, body: String, resp: MiniResponse) -> Unit,
) {

    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val pool = Executors.newFixedThreadPool(3)
    private val acceptThread = Thread {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                break
            }
            pool.submit { runCatching { handle(socket) } }
        }
    }.apply { isDaemon = true; start() }

    val port: Int get() = server.localPort
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"

    fun stop() {
        running.set(false)
        server.close()
        pool.shutdownNow()
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            val ins = s.getInputStream()
            val requestLine = readLine(ins) ?: return
            val path = requestLine.split(" ").getOrNull(1) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(ins) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = ByteArray(len)
            var n = 0
            while (n < len) {
                val r = ins.read(bodyBytes, n, len - n)
                if (r < 0) break
                n += r
            }
            handler(path, headers, String(bodyBytes, Charsets.UTF_8), MiniResponse(s.getOutputStream()))
        }
    }

    private fun readLine(ins: InputStream): String? {
        val bos = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b < 0) return if (bos.size() == 0) null else bos.toString("UTF-8")
            if (b == '\n'.code) return bos.toString("UTF-8").trimEnd('\r')
            bos.write(b)
        }
    }
}
