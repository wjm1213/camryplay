package com.camry.play

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.concurrent.atomic.AtomicInteger

/**
 * 极轻量本地回环 HTTP 封面服务（仅监听 127.0.0.1 随机端口，无需车机联网，不随调试开关启停）。
 * 原厂桌面 home.odex 会通过 HttpURLConnection GET 爱趣听桥提供的 media_image URL 并直接解码显示。
 */
object ArtworkServer {
    private val seqGen = AtomicInteger(0)

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var artworkBytes: ByteArray? = null

    @Volatile
    var url: String = ""
        private set

    val port: Int get() = server?.localPort ?: 0

    @Synchronized
    fun start(bindPort: Int = 0) {
        if (server != null) return
        try {
            val s = ServerSocket(bindPort, 8, InetAddress.getByName("127.0.0.1"))
            server = s
            Thread({ acceptLoop(s) }, "artwork-http").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            Logs.warn("封面 HTTP 服务启动失败：${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        url = ""
        try {
            s.close()
        } catch (_: IOException) {
        }
    }

    /** 更新封面字节。内容变化时递增 seq 并生成新 URL，返回是否变化。 */
    fun update(bytes: ByteArray?): Boolean {
        val prev = artworkBytes
        if (bytes == null || bytes.isEmpty()) {
            if (prev == null && url.isEmpty()) return false
            artworkBytes = null
            url = ""
            return true
        }
        if (prev != null && Arrays.equals(prev, bytes)) {
            return false
        }
        artworkBytes = bytes.copyOf()
        val p = port
        val seq = seqGen.incrementAndGet()
        url = if (p > 0) "http://127.0.0.1:$p/artwork.jpg?seq=$seq" else ""
        return true
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (_: IOException) {
                break
            }
            try {
                handle(c)
            } catch (_: Throwable) {
            } finally {
                try {
                    c.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 2000
        val reader = BufferedReader(InputStreamReader(c.getInputStream(), StandardCharsets.US_ASCII))
        val line = reader.readLine() ?: return
        // Drain headers briefly
        while (true) {
            val h = reader.readLine() ?: break
            if (h.isEmpty()) break
        }
        val out = c.getOutputStream()
        val parts = line.split(' ')
        val path = if (parts.size >= 2) parts[1] else ""
        val data = artworkBytes
        if (parts.isEmpty() || parts[0] != "GET" || !path.startsWith("/artwork") || data == null || data.isEmpty()) {
            val body = "Not Found".toByteArray(StandardCharsets.US_ASCII)
            val hdr = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            out.write(body)
            out.flush()
            return
        }
        val mime = detectMime(data)
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${data.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        out.write(data)
        out.flush()
    }

    internal fun detectMime(data: ByteArray): String {
        if (data.size >= 4 &&
            data[0] == 0x89.toByte() &&
            data[1] == 0x50.toByte() &&
            data[2] == 0x4E.toByte() &&
            data[3] == 0x47.toByte()
        ) {
            return "image/png"
        }
        return "image/jpeg"
    }
}
