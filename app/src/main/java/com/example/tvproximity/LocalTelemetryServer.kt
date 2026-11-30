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
              <title>TV Proximity Live Monitor</title>
              <style>
                :root {
                  --bg: #0f172a;
                  --card: #1e293b;
                  --border: #334155;
                  --text: #e2e8f0;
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
                  font-size: 14px;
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
                .badge {
                  display: inline-block;
                  padding: 3px 10px;
                  border-radius: 999px;
                  font-size: 12px;
                  font-weight: 600;
                  background: var(--card);
                  border: 1px solid var(--border);
                }
                .badge.ok { color: var(--ok); border-color: var(--ok); }
                .badge.warn { color: var(--warn); border-color: var(--warn); }
                .badge.err { color: var(--err); border-color: var(--err); }
                .grid {
                  display: grid;
                  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
                  gap: 10px;
                  margin-bottom: 14px;
                }
                .card {
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  padding: 12px;
                }
                .card h2 {
                  margin: 0 0 8px 0;
                  font-size: 12px;
                  text-transform: uppercase;
                  letter-spacing: 0.05em;
                  color: var(--muted);
                }
                .kv { display: flex; justify-content: space-between; margin: 4px 0; gap: 8px; }
                .kv .v { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-weight: 600; text-align: right; }
                .controls {
                  display: flex;
                  flex-wrap: wrap;
                  gap: 10px;
                  align-items: center;
                  margin-bottom: 14px;
                }
                .preview-wrap {
                  display: none;
                  margin-bottom: 14px;
                }
                .preview-wrap.visible {
                  display: block;
                }
                #previewCanvas {
                  width: 100%;
                  max-width: 640px;
                  aspect-ratio: 4 / 3;
                  background: #020617;
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  display: block;
                }
                .preview-meta {
                  margin-top: 6px;
                  color: var(--muted);
                  font-size: 12px;
                }
                .alert-banner {
                  display: none;
                  background: rgba(185, 28, 28, 0.22);
                  border: 1px solid var(--err);
                  color: #fecaca;
                  border-radius: 10px;
                  padding: 10px 14px;
                  margin-bottom: 14px;
                  font-size: 13px;
                }
                .alert-banner.visible {
                  display: block;
                }
                button, input[type="number"] {
                  background: #0b1220;
                  color: var(--text);
                  border: 1px solid var(--border);
                  border-radius: 8px;
                  padding: 6px 12px;
                  font-size: 13px;
                }
                button { cursor: pointer; }
                button:hover { border-color: var(--accent); }
                button.active { background: #0c4a6e; border-color: var(--accent); }
                label.inline { display: inline-flex; align-items: center; gap: 6px; }
                #logBox {
                  background: #020617;
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  padding: 10px;
                  height: 52vh;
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
              </style>
            </head>
            <body>
              <header>
                <h1>TV Proximity Live Monitor (LAN)</h1>
                <div>
                  <span id="connBadge" class="badge warn">接続中...</span>
                  <span id="monitorBadge" class="badge">-</span>
                  <span id="blackoutBadge" class="badge">-</span>
                </div>
              </header>

              <div id="cameraAlert" class="alert-banner"></div>

              <div class="grid">
                <div class="card">
                  <h2>権限 & システム</h2>
                  <div class="kv"><span>CAMERA</span><span id="vPermCam" class="v">-</span></div>
                  <div class="kv"><span>OVERLAY</span><span id="vPermOverlay" class="v">-</span></div>
                  <div class="kv"><span>USAGE_STATS</span><span id="vPermUsage" class="v">-</span></div>
                  <div class="kv"><span>Uptime</span><span id="vUptime" class="v">-</span></div>
                </div>
                <div class="card">
                  <h2>稼働条件</h2>
                  <div class="kv"><span>Screen ON</span><span id="vScreen" class="v">-</span></div>
                  <div class="kv"><span>Foreground</span><span id="vFg" class="v">-</span></div>
                  <div class="kv"><span>Playing</span><span id="vPlaying" class="v">-</span></div>
                  <div class="kv"><span>Reason</span><span id="vReason" class="v">-</span></div>
                </div>
                <div class="card">
                  <h2>カメラ & 顔検出</h2>
                  <div class="kv"><span>Camera Bound</span><span id="vCamBound" class="v">-</span></div>
                  <div class="kv"><span>Camera IDs</span><span id="vCamIds" class="v">-</span></div>
                  <div class="kv"><span>Faces / Targets</span><span id="vFaces" class="v">-</span></div>
                  <div class="kv"><span>Ratio / Threshold</span><span id="vRatio" class="v">-</span></div>
                </div>
                <div class="card">
                  <h2>エラー / 最終解析</h2>
                  <div class="kv"><span>Last Analyzed</span><span id="vLastAnalyzed" class="v">-</span></div>
                  <div class="kv"><span>Camera Error</span><span id="vCamErr" class="v">-</span></div>
                  <div class="kv"><span>SSE Clients</span><span id="vClients" class="v">-</span></div>
                </div>
              </div>

              <div class="card controls">
                <label class="inline">
                  閾値:
                  <input id="inThreshold" type="number" step="0.01" min="0.03" max="0.95" value="0.06" style="width:80px" />
                </label>
                <button id="btnApplyThreshold">閾値適用</button>
                <button id="btnDebugPreview">デバッグ映像: OFF</button>
                <button id="btnYoutubeOnly">YouTube限定: ON</button>
                <button id="btnRequirePlayback">再生中のみ: ON</button>
                <button id="btnReeval">今すぐ再評価</button>
                <button id="btnDownload">NDJSON保存</button>
                <button id="btnClear">ログ消去</button>
                <label class="inline">
                  <input id="chkAutoScroll" type="checkbox" checked /> 自動スクロール
                </label>
              </div>

              <div id="previewWrap" class="card preview-wrap">
                <h2>デバッグ映像（ダッシュボード専用・LAN内のみ）</h2>
                <canvas id="previewCanvas" width="640" height="480"></canvas>
                <div id="previewMeta" class="preview-meta">待機中...</div>
              </div>

              <div id="logBox"></div>

              <script>
                const $ = (id) => document.getElementById(id);
                const logBox = $("logBox");
                const previewWrap = $("previewWrap");
                const previewCanvas = $("previewCanvas");
                const previewCtx = previewCanvas.getContext("2d");
                const previewMeta = $("previewMeta");
                let currentStatus = {};
                let previewEnabled = false;
                let latestBoxes = [];
                let latestDetectText = "waiting...";
                let frameFetchInFlight = false;
                let previewTimer = null;

                function setBadge(el, text, cls) {
                  el.textContent = text;
                  el.className = "badge " + (cls || "");
                }

                function updatePreviewToggleUi() {
                  $("btnDebugPreview").textContent = "デバッグ映像: " + (previewEnabled ? "ON" : "OFF");
                  $("btnDebugPreview").className = previewEnabled ? "active" : "";
                  previewWrap.className = "card preview-wrap" + (previewEnabled ? " visible" : "");
                }

                function drawDebugOverlay(img) {
                  const w = previewCanvas.width;
                  const h = previewCanvas.height;
                  previewCtx.fillStyle = "#020617";
                  previewCtx.fillRect(0, 0, w, h);
                  if (img) {
                    previewCtx.drawImage(img, 0, 0, w, h);
                  }
                  const colors = {
                    IGNORED: "#94a3b8",
                    OK: "#22c55e",
                    PENDING_DARK: "#facc15",
                    DARK: "#ef4444"
                  };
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
                        previewMeta.textContent = `解像度: ${'$'}{previewCanvas.width}x${'$'}{previewCanvas.height} | ${'$'}{latestDetectText}`;
                        URL.revokeObjectURL(url);
                      };
                      img.onerror = () => URL.revokeObjectURL(url);
                      img.src = url;
                    } else if (res.status === 204) {
                      drawDebugOverlay(null);
                      previewMeta.textContent = "カメラ待機中（映像フレーム未取得）";
                    }
                  } catch (_) {
                  } finally {
                    frameFetchInFlight = false;
                  }
                }

                function setPreviewEnabled(enabled) {
                  previewEnabled = enabled;
                  updatePreviewToggleUi();
                  if (previewTimer) {
                    clearInterval(previewTimer);
                    previewTimer = null;
                  }
                  if (previewEnabled) {
                    refreshDebugFrame();
                    previewTimer = setInterval(refreshDebugFrame, 900);
                  }
                }

                function renderStatus(s) {
                  currentStatus = s || {};
                  if (Array.isArray(s.lastBoxes)) {
                    latestBoxes = s.lastBoxes;
                  }
                  setBadge($("monitorBadge"), s.shouldMonitor ? "MONITOR: ON" : "MONITOR: IDLE", s.shouldMonitor ? "ok" : "warn");
                  setBadge($("blackoutBadge"), s.isBlackoutActive ? "BLACKOUT: ON" : "BLACKOUT: OFF", s.isBlackoutActive ? "err" : "ok");

                  $("vPermCam").textContent = s.cameraPermission ? "OK" : "NG";
                  $("vPermOverlay").textContent = s.overlayPermission ? "OK" : "NG";
                  $("vPermUsage").textContent = s.usageStatsAvailable ? "OK" : "NG/未取得";
                  $("vUptime").textContent = (s.uptimeSec ?? "-") + "s";

                  $("vScreen").textContent = String(s.screenInteractive);
                  $("vFg").textContent = s.foregroundPackage || "unknown";
                  $("vPlaying").textContent = `${'$'}{s.isMediaPlaying} (music=${'$'}{s.audioIsMusicActive}, cfg=${'$'}{s.activePlaybackCount})`;
                  $("vReason").textContent = s.idleReason || "ACTIVE";

                  $("vCamBound").textContent = (s.isCameraBound ? "BOUND" : (s.cameraBindInFlight ? "BINDING..." : "UNBOUND")) + (s.cameraState ? ` (${'$'}{s.cameraState})` : "");
                  const camIds = Array.isArray(s.cameraManagerIds) ? s.cameraManagerIds : [];
                  $("vCamIds").textContent = camIds.length ? camIds.join(",") : "none";
                  const alertEl = $("cameraAlert");
                  if (camIds.length === 0) {
                    alertEl.textContent = "⚠ カメラが 0 台として検出されています（USB 未接続、または Android TV の外部カメラ Lazy HAL フリーズの可能性）。抜き差しで戻らない場合は TV を再起動してください。";
                    alertEl.className = "alert-banner visible";
                  } else {
                    alertEl.textContent = "";
                    alertEl.className = "alert-banner";
                  }
                  $("vFaces").textContent = `${'$'}{s.lastFacesCount ?? 0} / ${'$'}{s.lastTargetsCount ?? 0}`;
                  $("vRatio").textContent = `${'$'}{Number(s.lastRatio ?? 0).toFixed(3)} / ${'$'}{Number(s.threshold ?? 0).toFixed(2)}`;

                  $("vLastAnalyzed").textContent = s.lastAnalyzedAgoMs >= 0 ? `${'$'}{s.lastAnalyzedAgoMs}ms ago` : "never";
                  $("vCamErr").textContent = s.lastCameraError || "-";
                  $("vClients").textContent = String(s.sseClients ?? 0);

                  if (document.activeElement !== $("inThreshold") && s.threshold != null) {
                    $("inThreshold").value = Number(s.threshold).toFixed(2);
                  }
                  $("btnYoutubeOnly").textContent = "YouTube限定: " + (s.youtubeOnly ? "ON" : "OFF");
                  $("btnYoutubeOnly").className = s.youtubeOnly ? "active" : "";
                  $("btnRequirePlayback").textContent = "再生中のみ: " + (s.requirePlayback ? "ON" : "OFF");
                  $("btnRequirePlayback").className = s.requirePlayback ? "active" : "";
                }

                function appendLog(entry) {
                  if (entry.type === "detect" && entry.data) {
                    if (Array.isArray(entry.data.boxes)) {
                      latestBoxes = entry.data.boxes;
                    }
                    const d = entry.data;
                    const mode = d.blackout ? "DARK" : (d.pending ? "HOLD" : "OK");
                    latestDetectText = `ratio=${'$'}{Number(d.ratio ?? 0).toFixed(3)} / ${'$'}{Number(d.threshold ?? 0).toFixed(2)} | ${'$'}{d.targets ?? 0}/${'$'}{d.faces ?? 0} | ${'$'}{mode}`;
                    if (previewEnabled) {
                      refreshDebugFrame();
                    }
                  }
                  const div = document.createElement("div");
                  div.className = "log-line lvl-" + (entry.level || "D");
                  const t = (entry.ts || "").replace("T", " ").replace("Z", "");
                  const extra = entry.data ? " " + JSON.stringify(entry.data) : "";
                  div.innerHTML = `<span class="ts">${'$'}{t}</span><span class="type">[${'$'}{entry.type || "log"}]</span>${'$'}{escapeHtml(entry.message || "")}${'$'}{escapeHtml(extra)}`;
                  logBox.appendChild(div);
                  while (logBox.childNodes.length > 500) {
                    logBox.removeChild(logBox.firstChild);
                  }
                  if ($("chkAutoScroll").checked) {
                    logBox.scrollTop = logBox.scrollHeight;
                  }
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
                  if (res.ok) {
                    renderStatus(await res.json());
                  }
                }

                $("btnApplyThreshold").onclick = () => postConfig({ threshold: parseFloat($("inThreshold").value) });
                $("btnDebugPreview").onclick = () => setPreviewEnabled(!previewEnabled);
                $("btnYoutubeOnly").onclick = () => postConfig({ youtubeOnly: !currentStatus.youtubeOnly });
                $("btnRequirePlayback").onclick = () => postConfig({ requirePlayback: !currentStatus.requirePlayback });
                $("btnReeval").onclick = () => postConfig({ action: "reevaluate" });
                $("btnDownload").onclick = () => { window.location.href = "/logs?format=ndjson"; };
                $("btnClear").onclick = async () => {
                  await fetch("/logs/clear", { method: "POST" });
                  logBox.innerHTML = "";
                };

                function connectSse() {
                  const es = new EventSource("/events");
                  es.onopen = () => setBadge($("connBadge"), "SSE 接続中", "ok");
                  es.onerror = () => setBadge($("connBadge"), "再接続待ち...", "err");
                  es.addEventListener("status", (ev) => {
                    try { renderStatus(JSON.parse(ev.data)); } catch (_) {}
                  });
                  es.addEventListener("log", (ev) => {
                    try { appendLog(JSON.parse(ev.data)); } catch (_) {}
                  });
                }

                setInterval(async () => {
                  try {
                    const res = await fetch("/status");
                    if (res.ok) renderStatus(await res.json());
                  } catch (_) {}
                }, 3000);

                connectSse();
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
