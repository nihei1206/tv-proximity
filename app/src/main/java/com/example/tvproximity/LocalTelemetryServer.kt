package com.example.tvproximity

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LocalTelemetryServer(
    private val port: Int = DEFAULT_PORT,
    private val statusProvider: () -> JSONObject,
    private val configUpdater: (Map<String, String>) -> JSONObject
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptExecutor: ExecutorService? = null
    private var clientExecutor: ExecutorService? = null

    private val seqCounter = AtomicLong(0L)
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_ENTRIES)
    private val sseClients = CopyOnWriteArrayList<SseClient>()
    private val latestDebugJpeg = AtomicReference<ByteArray?>(null)
    @Volatile
    private var lastDebugFrameRequestElapsedMs: Long = 0L

    private data class SseClient(
        val socket: Socket,
        val queue: LinkedBlockingQueue<String> = LinkedBlockingQueue(128)
    )

    val sseClientCount: Int
        get() = sseClients.size

    fun isDebugFrameRecentlyRequested(windowMs: Long = 6000L): Boolean {
        val last = lastDebugFrameRequestElapsedMs
        return last > 0L && (SystemClock.elapsedRealtime() - last) <= windowMs
    }

    fun updateDebugFrame(jpegBytes: ByteArray?) {
        latestDebugJpeg.set(jpegBytes)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptExecutor = Executors.newSingleThreadExecutor()
        clientExecutor = Executors.newCachedThreadPool()

        acceptExecutor?.execute {
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = socket
                Log.d(TAG, "Local telemetry HTTP server listening on port $port (LAN only)")

                while (running.get()) {
                    val client = try {
                        socket.accept()
                    } catch (e: Exception) {
                        if (running.get()) {
                            Log.w(TAG, "Telemetry accept error", e)
                        }
                        break
                    }
                    clientExecutor?.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start local telemetry server on port $port", e)
                running.set(false)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        sseClients.forEach { client ->
            runCatching { client.socket.close() }
        }
        sseClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptExecutor?.shutdownNow()
        clientExecutor?.shutdownNow()
        acceptExecutor = null
        clientExecutor = null
        Log.d(TAG, "Local telemetry HTTP server stopped")
    }

    fun publishEvent(
        level: String,
        type: String,
        message: String,
        data: Map<String, Any?>? = null
    ) {
        val nowMs = System.currentTimeMillis()
        val payload = JSONObject().apply {
            put("seq", seqCounter.incrementAndGet())
            put("ts", formatIsoTimestamp(nowMs))
            put("epochMs", nowMs)
            put("level", level)
            put("type", type)
            put("message", message)
            if (data != null && data.isNotEmpty()) {
                val dataObj = JSONObject()
                for ((k, v) in data) {
                    dataObj.put(k, v ?: JSONObject.NULL)
                }
                put("data", dataObj)
            }
        }.toString()

        synchronized(logLock) {
            if (logRing.size >= MAX_LOG_ENTRIES) {
                logRing.removeFirst()
            }
            logRing.addLast(payload)
        }

        val sseFrame = "event: log\ndata: $payload\n\n"
        broadcastSse(sseFrame)
    }

    fun publishStatusSnapshot() {
        if (sseClients.isEmpty()) return
        val snapshot = runCatching { statusProvider().toString() }.getOrNull() ?: return
        broadcastSse("event: status\ndata: $snapshot\n\n")
    }

    fun clearLogs() {
        synchronized(logLock) {
            logRing.clear()
        }
    }

    private fun broadcastSse(frame: String) {
        for (client in sseClients) {
            if (!client.queue.offer(frame)) {
                client.queue.poll()
                client.queue.offer(frame)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var isSse = false
        try {
            if (!isLocalLanAddress(socket.inetAddress)) {
                Log.w(TAG, "Rejected non-LAN client: ${socket.inetAddress?.hostAddress}")
                sendTextResponse(socket, 403, "Forbidden", "LAN access only")
                return
            }

            socket.tcpNoDelay = true
            socket.soTimeout = 5000

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase(Locale.US) ?: "GET"
            val rawTarget = parts.getOrNull(1) ?: "/"
            val path = rawTarget.substringBefore("?")
            val queryString = rawTarget.substringAfter("?", "")

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val bodyText = if (contentLength > 0 && contentLength <= MAX_BODY_BYTES) {
                val buf = CharArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = reader.read(buf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                String(buf, 0, readTotal)
            } else {
                ""
            }

            val queryParams = parseQueryParams(queryString)

            when {
                method == "OPTIONS" -> sendOptionsResponse(socket)
                method == "GET" && path == "/" -> sendHtmlResponse(socket, DASHBOARD_HTML)
                method == "GET" && path == "/status" -> sendJsonResponse(socket, 200, statusProvider().toString())
                method == "GET" && path == "/logs" -> serveLogs(socket, queryParams)
                method == "GET" && path == "/debug/frame.jpg" -> serveDebugFrame(socket)
                method == "GET" && path == "/events" -> {
                    isSse = true
                    serveSse(socket)
                }
                (method == "POST" || method == "GET") && path == "/config" -> {
                    val params = LinkedHashMap<String, String>()
                    params.putAll(queryParams)
                    if (bodyText.isNotBlank()) {
                        parseBodyParams(bodyText, params)
                    }
                    val updated = configUpdater(params)
                    sendJsonResponse(socket, 200, updated.toString())
                    publishStatusSnapshot()
                }
                method == "POST" && path == "/logs/clear" -> {
                    clearLogs()
                    sendJsonResponse(socket, 200, """{"ok":true}""")
                }
                else -> sendTextResponse(socket, 404, "Not Found", "Not Found")
            }
        } catch (e: Exception) {
            if (!isSse) {
                Log.d(TAG, "Telemetry client closed: ${e.message}")
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveLogs(socket: Socket, queryParams: Map<String, String>) {
        val limit = (queryParams["limit"]?.toIntOrNull() ?: MAX_LOG_ENTRIES).coerceIn(1, MAX_LOG_ENTRIES)
        val format = queryParams["format"]?.lowercase(Locale.US) ?: "json"

        val snapshot: List<String> = synchronized(logLock) {
            val size = logRing.size
            val fromIndex = (size - limit).coerceAtLeast(0)
            logRing.toList().subList(fromIndex, size)
        }

        if (format == "ndjson") {
            val body = snapshot.joinToString("\n") + if (snapshot.isNotEmpty()) "\n" else ""
            sendRawResponse(socket, 200, "OK", "application/x-ndjson; charset=utf-8", body.toByteArray(Charsets.UTF_8))
        } else {
            val array = JSONArray()
            for (item in snapshot) {
                array.put(JSONObject(item))
            }
            sendJsonResponse(socket, 200, array.toString())
        }
    }

    private fun serveDebugFrame(socket: Socket) {
        lastDebugFrameRequestElapsedMs = SystemClock.elapsedRealtime()
        val jpeg = latestDebugJpeg.get()
        if (jpeg == null || jpeg.isEmpty()) {
            sendRawResponse(socket, 204, "No Content", "image/jpeg", ByteArray(0))
            return
        }
        sendRawResponse(socket, 200, "OK", "image/jpeg", jpeg)
    }

    private fun serveSse(socket: Socket) {
        socket.soTimeout = 0
        val out = BufferedOutputStream(socket.getOutputStream())
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-store, no-cache\r\n" +
                "Connection: keep-alive\r\n" +
                "Access-Control-Allow-Origin: *\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        out.write(headers)

        // Send current status and recent logs immediately on connect
        val initialStatus = runCatching { statusProvider().toString() }.getOrNull()
        if (initialStatus != null) {
            out.write("event: status\ndata: $initialStatus\n\n".toByteArray(Charsets.UTF_8))
        }
        val recentLogs: List<String> = synchronized(logLock) {
            val size = logRing.size
            val fromIndex = (size - INITIAL_SSE_HISTORY).coerceAtLeast(0)
            logRing.toList().subList(fromIndex, size)
        }
        for (line in recentLogs) {
            out.write("event: log\ndata: $line\n\n".toByteArray(Charsets.UTF_8))
        }
        out.flush()

        val client = SseClient(socket)
        sseClients.add(client)
        try {
            while (running.get() && !socket.isClosed) {
                val frame = client.queue.poll(15, TimeUnit.SECONDS)
                if (frame != null) {
                    out.write(frame.toByteArray(Charsets.UTF_8))
                } else {
                    out.write(": ping\n\n".toByteArray(Charsets.US_ASCII))
                }
                out.flush()
            }
        } catch (_: Exception) {
            // Client disconnected
        } finally {
            sseClients.remove(client)
        }
    }

    private fun sendHtmlResponse(socket: Socket, html: String) {
        sendRawResponse(socket, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
    }

    private fun sendJsonResponse(socket: Socket, statusCode: Int, json: String) {
        val reason = if (statusCode == 200) "OK" else "Error"
        sendRawResponse(socket, statusCode, reason, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
    }

    private fun sendTextResponse(socket: Socket, statusCode: Int, reason: String, text: String) {
        sendRawResponse(socket, statusCode, reason, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))
    }

    private fun sendOptionsResponse(socket: Socket) {
        val out = BufferedOutputStream(socket.getOutputStream())
        val headers = (
            "HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        out.write(headers)
        out.flush()
    }

    private fun sendRawResponse(
        socket: Socket,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val out = BufferedOutputStream(socket.getOutputStream())
        val headers = (
            "HTTP/1.1 $statusCode $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        out.write(headers)
        out.write(body)
        out.flush()
    }

    private fun isLocalLanAddress(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) {
            return true
        }
        val bytes = address.address
        // IPv6 Unique Local Address (fc00::/7)
        if (bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC) {
            return true
        }
        return false
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedValue = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            if (decodedKey.isNotBlank()) {
                result[decodedKey] = decodedValue
            }
        }
        return result
    }

    private fun parseBodyParams(body: String, target: MutableMap<String, String>) {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            runCatching {
                val obj = JSONObject(trimmed)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!obj.isNull(key)) {
                        target[key] = obj.get(key).toString()
                    }
                }
            }
        } else {
            target.putAll(parseQueryParams(trimmed))
        }
    }

    private fun formatIsoTimestamp(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }

    companion object {
        private const val TAG = "TvProximity"
        const val DEFAULT_PORT = 8765
        private const val MAX_LOG_ENTRIES = 500
        private const val INITIAL_SSE_HISTORY = 60
        private const val MAX_BODY_BYTES = 8192

        private val DASHBOARD_HTML = """
            <!doctype html>
            <html lang="ja">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1" />
              <title>TV Proximity</title>
              <style>
                :root {
                  --bg: #0f172a;
                  --card: #1e293b;
                  --card-soft: #162033;
                  --border: #334155;
                  --text: #f1f5f9;
                  --muted: #94a3b8;
                  --ok: #22c55e;
                  --warn: #f59e0b;
                  --err: #ef4444;
                  --accent: #38bdf8;
                }
                * { box-sizing: border-box; }
                body {
                  margin: 0;
                  padding: 16px;
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background: var(--bg);
                  color: var(--text);
                  font-size: 15px;
                  max-width: 760px;
                  margin-left: auto;
                  margin-right: auto;
                }
                header {
                  display: flex;
                  justify-content: space-between;
                  align-items: center;
                  flex-wrap: wrap;
                  gap: 8px;
                  margin-bottom: 14px;
                }
                h1 { margin: 0; font-size: 18px; }
                .top-actions {
                  display: flex;
                  flex-wrap: wrap;
                  justify-content: flex-end;
                  gap: 6px;
                  align-items: center;
                }
                .pill-btn {
                  background: var(--card);
                  color: var(--text);
                  border: 1px solid var(--border);
                  border-radius: 999px;
                  padding: 6px 12px;
                  font-size: 12px;
                  white-space: nowrap;
                  flex-shrink: 0;
                  touch-action: manipulation;
                  cursor: pointer;
                }
                .pill-btn.active {
                  background: #0c4a6e;
                  border-color: var(--accent);
                }
                .hero-card {
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 16px;
                  padding: 18px;
                  margin-bottom: 14px;
                  text-align: center;
                }
                .hero-status {
                  font-size: 22px;
                  font-weight: 700;
                  margin-bottom: 6px;
                }
                .hero-status.ok { color: var(--ok); }
                .hero-status.warn { color: var(--warn); }
                .hero-status.err { color: var(--err); }
                .hero-sub {
                  color: var(--muted);
                  font-size: 13px;
                }
                .alert-banner {
                  display: none;
                  background: rgba(185, 28, 28, 0.22);
                  border: 1px solid var(--err);
                  color: #fecaca;
                  border-radius: 12px;
                  padding: 12px 14px;
                  margin-bottom: 14px;
                  font-size: 13px;
                  line-height: 1.5;
                }
                .alert-banner.visible { display: block; }
                .card {
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 14px;
                  padding: 14px;
                  margin-bottom: 14px;
                }
                .card h2 {
                  margin: 0 0 10px 0;
                  font-size: 13px;
                  color: var(--muted);
                  font-weight: 600;
                }
                .big-actions {
                  display: grid;
                  grid-template-columns: 1fr 1fr;
                  gap: 10px;
                  margin-bottom: 14px;
                }
                .big-btn {
                  background: var(--card);
                  color: var(--text);
                  border: 1px solid var(--border);
                  border-radius: 14px;
                  padding: 14px 12px;
                  font-size: 15px;
                  font-weight: 600;
                  cursor: pointer;
                  text-align: center;
                }
                .big-btn:hover { border-color: var(--accent); }
                .big-btn.active {
                  background: #0c4a6e;
                  border-color: var(--accent);
                }
                .big-btn.primary {
                  background: #14532d;
                  border-color: var(--ok);
                }
                .big-btn .sub {
                  display: block;
                  font-size: 11px;
                  font-weight: 400;
                  color: var(--muted);
                  margin-top: 4px;
                }
                .presets {
                  display: grid;
                  grid-template-columns: repeat(3, 1fr);
                  gap: 8px;
                }
                .preset-btn {
                  background: var(--card-soft);
                  color: var(--text);
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  padding: 10px 8px;
                  font-size: 13px;
                  font-weight: 600;
                  cursor: pointer;
                }
                .preset-btn.active {
                  background: #0c4a6e;
                  border-color: var(--accent);
                }
                .preset-btn .val {
                  display: block;
                  font-size: 11px;
                  font-weight: 400;
                  color: var(--muted);
                  margin-top: 2px;
                }
                .preview-wrap { display: none; }
                .preview-wrap.visible { display: block; }
                #previewCanvas {
                  width: 100%;
                  max-width: 640px;
                  aspect-ratio: 4 / 3;
                  background: #020617;
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  display: block;
                  margin: 0 auto;
                }
                .preview-meta {
                  margin-top: 8px;
                  color: var(--muted);
                  font-size: 12px;
                  text-align: center;
                }
                .toast {
                  display: none;
                  text-align: center;
                  font-size: 13px;
                  color: var(--ok);
                  margin-bottom: 10px;
                }
                .toast.visible { display: block; }

                /* Dev mode (hidden by default) */
                #devPanel { display: none; margin-top: 18px; border-top: 1px dashed var(--border); padding-top: 14px; }
                #devPanel.visible { display: block; }
                .grid {
                  display: grid;
                  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
                  gap: 10px;
                  margin-bottom: 12px;
                }
                .kv { display: flex; justify-content: space-between; margin: 4px 0; gap: 8px; font-size: 13px; }
                .kv .v { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-weight: 600; text-align: right; }
                .dev-controls {
                  display: flex;
                  flex-wrap: wrap;
                  gap: 8px;
                  align-items: center;
                }
                .dev-controls button, .dev-controls input[type="number"] {
                  background: #0b1220;
                  color: var(--text);
                  border: 1px solid var(--border);
                  border-radius: 8px;
                  padding: 6px 10px;
                  font-size: 12px;
                  cursor: pointer;
                }
                .dev-controls button.active { background: #0c4a6e; border-color: var(--accent); }
                #logBox {
                  background: #020617;
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  padding: 10px;
                  height: 42vh;
                  overflow-y: auto;
                  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
                  font-size: 12px;
                  line-height: 1.5;
                }
                .log-line { white-space: pre-wrap; word-break: break-word; border-bottom: 1px solid #0f172a; padding: 2px 0; }
                .lvl-E { color: #f87171; }
                .lvl-W { color: #fbbf24; }
                .lvl-I { color: #38bdf8; }
                .lvl-D { color: #cbd5e1; }
                .ts { color: #64748b; margin-right: 6px; }
                .type { color: #a78bfa; margin-right: 6px; }
                label.inline { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; }
              </style>
            </head>
            <body>
              <header>
                <h1 id="tTitle">テレビ見守り / Bảo vệ mắt TV</h1>
                <div class="top-actions">
                  <button id="btnLangJa" class="pill-btn">日本語</button>
                  <button id="btnLangVi" class="pill-btn">Tiếng Việt</button>
                  <button id="btnToggleDev" type="button" class="pill-btn" aria-expanded="false" aria-controls="devPanel">Dev</button>
                </div>
              </header>

              <div class="hero-card">
                <div id="heroStatus" class="hero-status warn">...</div>
                <div id="heroSub" class="hero-sub">...</div>
              </div>

              <div id="cameraAlert" class="alert-banner"></div>
              <div id="toastMsg" class="toast"></div>

              <div class="big-actions">
                <button id="btnRestartSimple" class="big-btn primary">
                  <span id="tBtnRestart">🔄 再起動して直す</span>
                  <span id="tBtnRestartSub" class="sub">動かないときに押す</span>
                </button>
                <button id="btnDebugPreview" class="big-btn">
                  <span id="tBtnPreview">📷 カメラ確認: OFF</span>
                  <span id="tBtnPreviewSub" class="sub">映り方を見る</span>
                </button>
              </div>

              <div class="card">
                <h2 id="tDistTitle">📏 暗転する距離（今の設定: 0.070）</h2>
                <div class="presets">
                  <button class="preset-btn" data-th="0.05" id="btnPresetFar">
                    <span id="tFar">遠めで暗転</span>
                    <span class="val">0.05</span>
                  </button>
                  <button class="preset-btn" data-th="0.07" id="btnPresetNormal">
                    <span id="tNormal">ふつう</span>
                    <span class="val">0.07</span>
                  </button>
                  <button class="preset-btn" data-th="0.08" id="btnPresetNear">
                    <span id="tNear">近めで暗転</span>
                    <span class="val">0.08</span>
                  </button>
                </div>
              </div>

              <div id="previewWrap" class="card preview-wrap">
                <h2 id="tPreviewTitle">カメラ映像（LAN内のみ）</h2>
                <canvas id="previewCanvas" width="640" height="480"></canvas>
                <div id="previewMeta" class="preview-meta">...</div>
              </div>

              <div id="devPanel">
                <div class="grid">
                  <div class="card">
                    <h2>Permissions & System</h2>
                    <div class="kv"><span>CAMERA</span><span id="vPermCam" class="v">-</span></div>
                    <div class="kv"><span>OVERLAY</span><span id="vPermOverlay" class="v">-</span></div>
                    <div class="kv"><span>USAGE_STATS</span><span id="vPermUsage" class="v">-</span></div>
                    <div class="kv"><span>Uptime / SSE</span><span id="vUptime" class="v">-</span></div>
                  </div>
                  <div class="card">
                    <h2>Conditions</h2>
                    <div class="kv"><span>Screen ON</span><span id="vScreen" class="v">-</span></div>
                    <div class="kv"><span>Foreground</span><span id="vFg" class="v">-</span></div>
                    <div class="kv"><span>Playing</span><span id="vPlaying" class="v">-</span></div>
                    <div class="kv"><span>Reason</span><span id="vReason" class="v">-</span></div>
                  </div>
                  <div class="card">
                    <h2>Camera & Detection</h2>
                    <div class="kv"><span>State</span><span id="vCamBound" class="v">-</span></div>
                    <div class="kv"><span>Camera IDs</span><span id="vCamIds" class="v">-</span></div>
                    <div class="kv"><span>Faces / Targets</span><span id="vFaces" class="v">-</span></div>
                    <div class="kv"><span>Ratio / Threshold</span><span id="vRatio" class="v">-</span></div>
                    <div class="kv"><span>Last Analyzed</span><span id="vLastAnalyzed" class="v">-</span></div>
                    <div class="kv"><span>Error</span><span id="vCamErr" class="v">-</span></div>
                  </div>
                </div>

                <div class="card dev-controls">
                  <label class="inline">
                    threshold:
                    <input id="inThreshold" type="number" step="0.005" min="0.03" max="0.95" value="0.070" style="width:74px" />
                  </label>
                  <button id="btnApplyThreshold">適用</button>
                  <button id="btnYoutubeOnly">YouTube限定: ON</button>
                  <button id="btnRequirePlayback">再生中のみ: ON</button>
                  <button id="btnReconnectCam">カメラ再認識</button>
                  <button id="btnReeval">再評価</button>
                  <button id="btnDownload">NDJSON保存</button>
                  <button id="btnClear">ログ消去</button>
                  <label class="inline">
                    <input id="chkAutoScroll" type="checkbox" checked /> 自動スクロール
                  </label>
                  <span id="connBadge" class="pill-btn">...</span>
                </div>

                <div id="logBox"></div>
              </div>

              <script>
                const $ = (id) => document.getElementById(id);
                const I18N = {
                  ja: {
                    title: "テレビ見守り",
                    btnRestart: "🔄 再起動して直す",
                    btnRestartSub: "動かないときに押す",
                    btnPreviewOff: "📷 カメラ確認: OFF",
                    btnPreviewOn: "📷 カメラ確認: ON",
                    btnPreviewSub: "映り方・距離を見る",
                    distTitle: (th) => `📏 暗転する距離（現在: ${'$'}{th}）`,
                    far: "遠めで暗転",
                    normal: "ふつう",
                    near: "近めで暗転",
                    previewTitle: "カメラ映像（自宅Wi-Fi内のみ）",
                    statusDark: "🔴 近すぎます（画面を暗転中）",
                    statusActive: "🟢 見守り中（YouTube再生中）",
                    statusIdle: "🟡 待機中（YouTube再生で自動ON）",
                    statusErr: "⚠️ カメラが止まっています",
                    subActive: (faces, ratio, th) => `検出した顔: ${'$'}{faces}人 / 距離スコア ${'$'}{ratio}（基準 ${'$'}{th}）`,
                    subIdle: "YouTubeを再生すると自動で見守りが始まります",
                    subErrZero: "カメラが見つかりません。USBを抜き差しするか、テレビを再起動してください。",
                    subErrPolicy: "「再起動して直す」ボタンを押すとすぐ復旧します。",
                    subErrOther: "「再起動して直す」ボタンを押してみてください。",
                    alertZero: "⚠️ カメラが 0 台になっています。USBカメラを抜き差ししても戻らない場合は、テレビ本体を再起動してください。",
                    alertPolicy: "⚠️ カメラ権限が一時停止しています。下の「🔄 再起動して直す」を押すと復旧します。",
                    alertOther: (e) => "⚠️ エラー: " + e + "（「🔄 再起動して直す」を試してください）",
                    toastRestart: "再起動コマンドを送りました（数秒で復旧します）",
                    toastThreshold: (th) => `距離の基準を ${'$'}{th} に変更しました`,
                    previewWait: "カメラ待機中（YouTube再生中に映像が出ます）"
                  },
                  vi: {
                    title: "Bảo vệ mắt xem TV",
                    btnRestart: "🔄 Khởi động lại",
                    btnRestartSub: "Bấm khi không hoạt động",
                    btnPreviewOff: "📷 Xem camera: TẮT",
                    btnPreviewOn: "📷 Xem camera: BẬT",
                    btnPreviewSub: "Kiểm tra góc & khoảng cách",
                    distTitle: (th) => `📏 Khoảng cách làm tối (Hiện tại: ${'$'}{th})`,
                    far: "Xa hơn",
                    normal: "Bình thường",
                    near: "Gần hơn",
                    previewTitle: "Hình ảnh camera (chỉ trong Wi-Fi nhà)",
                    statusDark: "🔴 Quá gần TV (Đang làm tối màn hình)",
                    statusActive: "🟢 Đang theo dõi (Đang phát YouTube)",
                    statusIdle: "🟡 Đang chờ (Tự bật khi xem YouTube)",
                    statusErr: "⚠️ Camera đang gặp lỗi",
                    subActive: (faces, ratio, th) => `Khuôn mặt: ${'$'}{faces} / Mức gần ${'$'}{ratio} (Ngưỡng ${'$'}{th})`,
                    subIdle: "Tự động bật khi mở và phát video YouTube",
                    subErrZero: "Không thấy camera. Hãy rút cắm lại USB hoặc khởi động lại TV.",
                    subErrPolicy: "Hãy bấm nút \"Khởi động lại\" bên dưới để sửa ngay.",
                    subErrOther: "Hãy thử bấm nút \"Khởi động lại\" bên dưới.",
                    alertZero: "⚠️ Không nhận thấy camera USB (0 thiết bị). Nếu rút cắm lại không được, hãy khởi động lại TV.",
                    alertPolicy: "⚠️ Quyền camera đang tạm dừng. Bấm \"🔄 Khởi động lại\" bên dưới để khôi phục ngay.",
                    alertOther: (e) => "⚠️ Lỗi camera: " + e + " (Hãy bấm \"🔄 Khởi động lại\")",
                    toastRestart: "Đã gửi lệnh khởi động lại (vui lòng đợi vài giây)",
                    toastThreshold: (th) => `Đã đổi ngưỡng khoảng cách sang ${'$'}{th}`,
                    previewWait: "Camera đang nghỉ (hình sẽ hiện khi phát YouTube)"
                  }
                };

                function safeGetStorage(key) {
                  try { return window.localStorage ? window.localStorage.getItem(key) : null; } catch (_) { return null; }
                }
                function safeSetStorage(key, val) {
                  try { if (window.localStorage) window.localStorage.setItem(key, val); } catch (_) {}
                }

                let lang = safeGetStorage("tvp_lang") || "ja";
                if (!I18N[lang]) lang = "ja";
                let devOpen = safeGetStorage("tvp_dev") === "1";
                let currentStatus = {};
                let previewEnabled = false;
                let latestBoxes = [];
                let latestDetectText = "waiting...";
                let frameFetchInFlight = false;
                let previewTimer = null;
                let toastTimer = null;

                const logBox = $("logBox");
                const previewWrap = $("previewWrap");
                const previewCanvas = $("previewCanvas");
                const previewCtx = previewCanvas.getContext("2d");
                const previewMeta = $("previewMeta");

                function t() { return I18N[lang]; }

                function showToast(msg) {
                  const el = $("toastMsg");
                  el.textContent = msg;
                  el.className = "toast visible";
                  clearTimeout(toastTimer);
                  toastTimer = setTimeout(() => { el.className = "toast"; }, 3500);
                }

                function applyLanguage() {
                  const d = t();
                  $("tTitle").textContent = d.title;
                  $("tBtnRestart").textContent = d.btnRestart;
                  $("tBtnRestartSub").textContent = d.btnRestartSub;
                  $("tBtnPreview").textContent = previewEnabled ? d.btnPreviewOn : d.btnPreviewOff;
                  $("tBtnPreviewSub").textContent = d.btnPreviewSub;
                  $("tFar").textContent = d.far;
                  $("tNormal").textContent = d.normal;
                  $("tNear").textContent = d.near;
                  $("tPreviewTitle").textContent = d.previewTitle;
                  $("btnLangJa").className = "pill-btn" + (lang === "ja" ? " active" : "");
                  $("btnLangVi").className = "pill-btn" + (lang === "vi" ? " active" : "");
                  const devBtn = $("btnToggleDev");
                  devBtn.className = "pill-btn" + (devOpen ? " active" : "");
                  devBtn.textContent = devOpen ? "Dev: ON" : "Dev";
                  devBtn.setAttribute("aria-expanded", devOpen ? "true" : "false");
                  $("devPanel").className = devOpen ? "visible" : "";
                  renderStatus(currentStatus);
                }

                function updatePreviewToggleUi() {
                  const d = t();
                  $("tBtnPreview").textContent = previewEnabled ? d.btnPreviewOn : d.btnPreviewOff;
                  $("btnDebugPreview").className = "big-btn" + (previewEnabled ? " active" : "");
                  previewWrap.className = "card preview-wrap" + (previewEnabled ? " visible" : "");
                }

                function drawDebugOverlay(img) {
                  const w = previewCanvas.width;
                  const h = previewCanvas.height;
                  previewCtx.fillStyle = "#020617";
                  previewCtx.fillRect(0, 0, w, h);
                  if (img) previewCtx.drawImage(img, 0, 0, w, h);
                  const colors = { IGNORED: "#94a3b8", OK: "#22c55e", PENDING_DARK: "#facc15", DARK: "#ef4444" };
                  for (const box of latestBoxes) {
                    const left = Math.max(0, Math.min(w, box.left * w));
                    const top = Math.max(0, Math.min(h, box.top * h));
                    const right = Math.max(0, Math.min(w, box.right * w));
                    const bottom = Math.max(0, Math.min(h, box.bottom * h));
                    const color = colors[box.state] || "#38bdf8";
                    previewCtx.strokeStyle = color;
                    previewCtx.lineWidth = box.state === "IGNORED" ? 2 : 3.5;
                    previewCtx.strokeRect(left, top, right - left, bottom - top);
                    const label = (box.state === "IGNORED" ? "IGN " : "") + Number(box.ratio).toFixed(3);
                    previewCtx.font = "bold 14px ui-monospace, Menlo, monospace";
                    const tw = previewCtx.measureText(label).width;
                    const ly = Math.max(2, top - 22);
                    previewCtx.fillStyle = "rgba(0,0,0,0.78)";
                    previewCtx.fillRect(left, ly, tw + 10, 20);
                    previewCtx.fillStyle = color;
                    previewCtx.fillText(label, left + 5, ly + 15);
                  }
                  previewCtx.fillStyle = currentStatus.isBlackoutActive ? "rgba(185,28,28,0.88)" : "rgba(2,6,23,0.82)";
                  previewCtx.fillRect(0, h - 30, w, 30);
                  previewCtx.fillStyle = "#f8fafc";
                  previewCtx.font = "bold 14px ui-monospace, Menlo, monospace";
                  previewCtx.fillText(latestDetectText, 10, h - 10);
                }

                async function refreshDebugFrame() {
                  if (!previewEnabled || frameFetchInFlight) return;
                  frameFetchInFlight = true;
                  try {
                    const res = await fetch("/debug/frame.jpg?t=" + Date.now(), { cache: "no-store" });
                    if (res.status === 200) {
                      const blob = await res.blob();
                      const url = URL.createObjectURL(blob);
                      const img = new Image();
                      img.onload = () => {
                        if (img.naturalWidth > 0 && img.naturalHeight > 0) {
                          previewCanvas.width = img.naturalWidth;
                          previewCanvas.height = img.naturalHeight;
                        }
                        drawDebugOverlay(img);
                        previewMeta.textContent = `${'$'}{previewCanvas.width}x${'$'}{previewCanvas.height} | ${'$'}{latestDetectText}`;
                        URL.revokeObjectURL(url);
                      };
                      img.onerror = () => URL.revokeObjectURL(url);
                      img.src = url;
                    } else if (res.status === 204) {
                      drawDebugOverlay(null);
                      previewMeta.textContent = t().previewWait;
                    }
                  } catch (_) {
                  } finally {
                    frameFetchInFlight = false;
                  }
                }

                function setPreviewEnabled(enabled) {
                  previewEnabled = enabled;
                  updatePreviewToggleUi();
                  if (previewTimer) { clearInterval(previewTimer); previewTimer = null; }
                  if (previewEnabled) {
                    refreshDebugFrame();
                    previewTimer = setInterval(refreshDebugFrame, 900);
                  }
                }

                function renderStatus(s) {
                  if (!s || typeof s !== "object") return;
                  currentStatus = s;
                  const d = t();
                  if (Array.isArray(s.lastBoxes)) latestBoxes = s.lastBoxes;

                  const camIds = Array.isArray(s.cameraManagerIds) ? s.cameraManagerIds : [];
                  const errStr = String(s.lastCameraError || "");
                  const thStr = Number(s.threshold ?? 0.07).toFixed(3);
                  const ratioStr = Number(s.lastRatio ?? 0).toFixed(3);

                  // Hero card (simple mode)
                  const heroStatus = $("heroStatus");
                  const heroSub = $("heroSub");
                  if (camIds.length === 0) {
                    heroStatus.textContent = d.statusErr;
                    heroStatus.className = "hero-status err";
                    heroSub.textContent = d.subErrZero;
                  } else if (errStr) {
                    heroStatus.textContent = d.statusErr;
                    heroStatus.className = "hero-status err";
                    heroSub.textContent = (errStr.includes("DISABLED") || errStr.includes("error=3")) ? d.subErrPolicy : d.subErrOther;
                  } else if (s.isBlackoutActive) {
                    heroStatus.textContent = d.statusDark;
                    heroStatus.className = "hero-status err";
                    heroSub.textContent = d.subActive(s.lastFacesCount ?? 0, ratioStr, thStr);
                  } else if (s.shouldMonitor && s.isCameraBound) {
                    heroStatus.textContent = d.statusActive;
                    heroStatus.className = "hero-status ok";
                    heroSub.textContent = d.subActive(s.lastFacesCount ?? 0, ratioStr, thStr);
                  } else {
                    heroStatus.textContent = d.statusIdle;
                    heroStatus.className = "hero-status warn";
                    heroSub.textContent = d.subIdle;
                  }

                  // Alert banner
                  const alertEl = $("cameraAlert");
                  if (camIds.length === 0) {
                    alertEl.textContent = d.alertZero;
                    alertEl.className = "alert-banner visible";
                  } else if (errStr.includes("DISABLED") || errStr.includes("error=3")) {
                    alertEl.textContent = d.alertPolicy;
                    alertEl.className = "alert-banner visible";
                  } else if (errStr) {
                    alertEl.textContent = d.alertOther(errStr);
                    alertEl.className = "alert-banner visible";
                  } else {
                    alertEl.textContent = "";
                    alertEl.className = "alert-banner";
                  }

                  // Distance presets
                  $("tDistTitle").textContent = d.distTitle(thStr);
                  document.querySelectorAll(".preset-btn").forEach((btn) => {
                    const v = Number(btn.getAttribute("data-th"));
                    btn.className = "preset-btn" + (Math.abs(v - Number(thStr)) < 0.001 ? " active" : "");
                  });

                  // Dev panel fields
                  $("vPermCam").textContent = s.cameraPermission ? "OK" : "NG";
                  $("vPermOverlay").textContent = s.overlayPermission ? "OK" : "NG";
                  $("vPermUsage").textContent = s.usageStatsAvailable ? "OK" : "NG";
                  $("vUptime").textContent = `${'$'}{s.uptimeSec ?? "-"}s / ${'$'}{s.sseClients ?? 0}`;
                  $("vScreen").textContent = String(s.screenInteractive);
                  $("vFg").textContent = s.foregroundPackage || "unknown";
                  $("vPlaying").textContent = `${'$'}{s.isMediaPlaying} (m=${'$'}{s.audioIsMusicActive}, c=${'$'}{s.activePlaybackCount})`;
                  $("vReason").textContent = s.idleReason || "ACTIVE";
                  $("vCamBound").textContent = (s.isCameraBound ? "BOUND" : (s.cameraBindInFlight ? "BINDING..." : "UNBOUND")) + (s.cameraState ? ` (${'$'}{s.cameraState})` : "");
                  $("vCamIds").textContent = camIds.length ? camIds.join(",") : "none";
                  $("vFaces").textContent = `${'$'}{s.lastFacesCount ?? 0} / ${'$'}{s.lastTargetsCount ?? 0}`;
                  $("vRatio").textContent = `${'$'}{ratioStr} / ${'$'}{thStr}`;
                  $("vLastAnalyzed").textContent = s.lastAnalyzedAgoMs >= 0 ? `${'$'}{s.lastAnalyzedAgoMs}ms ago` : "never";
                  $("vCamErr").textContent = errStr || "-";

                  if (document.activeElement !== $("inThreshold") && s.threshold != null) {
                    $("inThreshold").value = thStr;
                  }
                  $("btnYoutubeOnly").textContent = "YouTube限定: " + (s.youtubeOnly ? "ON" : "OFF");
                  $("btnYoutubeOnly").className = s.youtubeOnly ? "active" : "";
                  $("btnRequirePlayback").textContent = "再生中のみ: " + (s.requirePlayback ? "ON" : "OFF");
                  $("btnRequirePlayback").className = s.requirePlayback ? "active" : "";
                }

                function appendLog(entry) {
                  if (entry.type === "detect" && entry.data) {
                    if (Array.isArray(entry.data.boxes)) latestBoxes = entry.data.boxes;
                    const d = entry.data;
                    const mode = d.blackout ? "DARK" : (d.pending ? "HOLD" : "OK");
                    latestDetectText = `ratio=${'$'}{Number(d.ratio ?? 0).toFixed(3)} / ${'$'}{Number(d.threshold ?? 0).toFixed(3)} | ${'$'}{d.targets ?? 0}/${'$'}{d.faces ?? 0} | ${'$'}{mode}`;
                    if (previewEnabled) refreshDebugFrame();
                  }
                  const div = document.createElement("div");
                  div.className = "log-line lvl-" + (entry.level || "D");
                  const ts = (entry.ts || "").replace("T", " ").replace("Z", "");
                  const extra = entry.data ? " " + JSON.stringify(entry.data) : "";
                  div.innerHTML = `<span class="ts">${'$'}{ts}</span><span class="type">[${'$'}{entry.type || "log"}]</span>${'$'}{escapeHtml(entry.message || "")}${'$'}{escapeHtml(extra)}`;
                  logBox.appendChild(div);
                  while (logBox.childNodes.length > 500) logBox.removeChild(logBox.firstChild);
                  if ($("chkAutoScroll").checked) logBox.scrollTop = logBox.scrollHeight;
                }

                function escapeHtml(str) {
                  return String(str).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
                }

                async function postConfig(payload) {
                  const res = await fetch("/config", {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify(payload)
                  });
                  if (res.ok) renderStatus(await res.json());
                }

                $("btnLangJa").onclick = () => { lang = "ja"; safeSetStorage("tvp_lang", lang); applyLanguage(); };
                $("btnLangVi").onclick = () => { lang = "vi"; safeSetStorage("tvp_lang", lang); applyLanguage(); };
                $("btnToggleDev").onclick = () => {
                  devOpen = !devOpen;
                  safeSetStorage("tvp_dev", devOpen ? "1" : "0");
                  applyLanguage();
                  if (devOpen && typeof $("devPanel").scrollIntoView === "function") {
                    $("devPanel").scrollIntoView({ behavior: "smooth", block: "start" });
                  }
                };

                $("btnRestartSimple").onclick = async () => {
                  await postConfig({ action: "restart_service" });
                  showToast(t().toastRestart);
                };
                $("btnDebugPreview").onclick = () => setPreviewEnabled(!previewEnabled);

                document.querySelectorAll(".preset-btn").forEach((btn) => {
                  btn.onclick = async () => {
                    const th = parseFloat(btn.getAttribute("data-th"));
                    await postConfig({ threshold: th });
                    showToast(t().toastThreshold(th.toFixed(3)));
                  };
                });

                $("btnApplyThreshold").onclick = () => postConfig({ threshold: parseFloat($("inThreshold").value) });
                $("btnYoutubeOnly").onclick = () => postConfig({ youtubeOnly: !currentStatus.youtubeOnly });
                $("btnRequirePlayback").onclick = () => postConfig({ requirePlayback: !currentStatus.requirePlayback });
                $("btnReconnectCam").onclick = () => postConfig({ action: "reconnect_camera" });
                $("btnReeval").onclick = () => postConfig({ action: "reevaluate" });
                $("btnDownload").onclick = () => { window.location.href = "/logs?format=ndjson"; };
                $("btnClear").onclick = async () => { await fetch("/logs/clear", { method: "POST" }); logBox.innerHTML = ""; };

                function connectSse() {
                  const es = new EventSource("/events");
                  es.onopen = () => { $("connBadge").textContent = "SSE ON"; };
                  es.onerror = () => { $("connBadge").textContent = "SSE RETRY"; };
                  es.addEventListener("status", (ev) => { try { renderStatus(JSON.parse(ev.data)); } catch (_) {} });
                  es.addEventListener("log", (ev) => { try { appendLog(JSON.parse(ev.data)); } catch (_) {} });
                }

                setInterval(async () => {
                  try {
                    const res = await fetch("/status");
                    if (res.ok) renderStatus(await res.json());
                  } catch (_) {}
                }, 3000);

                applyLanguage();
                try { connectSse(); } catch (_) {}
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
