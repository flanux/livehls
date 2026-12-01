package com.charls.livehls

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Tiny HTTP/1.1 file server for the HLS folder. Only serves
 *   /<token>/live.m3u8   and   /<token>/segNNNNN.ts
 * One request per connection ("Connection: close"), which every HLS player handles.
 * No Android classes, so it can be tested on a plain JVM.
 */
class HttpServer(
    private val dir: File,
    private val token: String,
    private val port: Int,
) {
    private val nameRegex = Regex("live\\.m3u8|seg\\d{1,10}\\.ts")
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    private var server: ServerSocket? = null

    /** Binds the port (throws if it is taken) and starts accepting in the background. */
    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        running = true
        Thread({
            while (running) {
                try {
                    val c = s.accept()
                    pool.execute { handle(c) }
                } catch (e: IOException) {
                    break
                }
            }
        }, "hls-http").start()
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: IOException) {}
        pool.shutdownNow()
    }

    private fun handle(c: Socket) {
        c.use {
            try {
                c.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                while (true) { // skip the headers
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                val out = c.getOutputStream()

                if (method != "GET" && method != "HEAD") {
                    reply(out, 405, "Method Not Allowed", "text/plain", "405\n".toByteArray(), false)
                    return
                }
                val seg = path.split("/") // ["", token, name]
                if (seg.size != 3 || seg[1] != token || !nameRegex.matches(seg[2])) {
                    reply(out, 404, "Not Found", "text/plain", "404\n".toByteArray(), method == "HEAD")
                    return
                }
                val name = seg[2]
                val f = File(dir, name)
                if (name == "live.m3u8") { // the stream may still be warming up: wait for the first playlist
                    val deadline = System.currentTimeMillis() + 20_000
                    while (!f.exists() && running && System.currentTimeMillis() < deadline) Thread.sleep(200)
                }
                val body = try { f.readBytes() } catch (e: IOException) { null }
                if (body == null) {
                    reply(out, 404, "Not Found", "text/plain", "404\n".toByteArray(), method == "HEAD")
                    return
                }
                val type = if (name.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
                reply(out, 200, "OK", type, body, method == "HEAD")
            } catch (e: IOException) {
                // client went away: nothing to do
            }
        }
    }

    private fun reply(out: OutputStream, code: Int, text: String, type: String, body: ByteArray, headOnly: Boolean) {
        val head = "HTTP/1.1 $code $text\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }
}
