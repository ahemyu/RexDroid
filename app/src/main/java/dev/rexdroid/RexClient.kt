package dev.rexdroid

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class RexSession(val id: String, val label: String)

data class RexBlock(val id: String, val label: String, val creator: String, val flavor: String)

data class RexWindow(
    val id: String,
    val label: String,
    val focusedBlockId: String?,
    val blocks: List<RexBlock>,
) {
    fun terminalBlock(): RexBlock? =
        blocks.firstOrNull { it.id == focusedBlockId && it.creator == TERMINAL } ?: blocks.firstOrNull { it.creator == TERMINAL }

    companion object {
        const val TERMINAL = "com.superlogical.terminal"
    }
}

data class RexView(
    val revision: Long,
    val sessionId: String,
    val label: String,
    val activeWindowId: String?,
    val windows: List<RexWindow>,
) {
    fun activeWindow(): RexWindow? = windows.firstOrNull { it.id == activeWindowId } ?: windows.firstOrNull()
}

/**
 * Rex control connection: one WebSocket speaking rex.control.v1.
 * All callbacks and listener calls are delivered through [post], never on OkHttp threads.
 */
class RexClient(
    baseUrl: String,
    private val post: (() -> Unit) -> Unit,
    private val listener: Listener,
) {
    enum class State { CONNECTING, READY, OFFLINE }

    interface Listener {
        fun onState(state: State, detail: String?)
        fun onSessionEvent(sessionId: String?, type: String, payload: JSONObject)
    }

    var reconnectToken: String? = null
    var onReconnectToken: ((String) -> Unit)? = null

    private val lock = Any()
    private val http = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "rex-reconnect").apply { isDaemon = true }
    }
    private val wsUrl = baseUrl.trim().trimEnd('/').let {
        if (it.startsWith("https://", ignoreCase = true)) "wss://" + it.substring(8)
        else if (it.startsWith("http://", ignoreCase = true)) "ws://" + it.substring(7)
        else it
    } + "/api/control"

    private var ws: WebSocket? = null
    private var ready = false
    private var closed = false
    private var retry = 0
    private var generation = 0
    private var nextId = 0L
    private val pending = HashMap<String, (Result<JSONObject>) -> Unit>()

    val isReady: Boolean get() = synchronized(lock) { ready }

    fun connect() {
        closed = false
        open(retry == 0)
    }

    fun close() {
        val socket: WebSocket?
        val toFail: List<(Result<JSONObject>) -> Unit>
        synchronized(lock) {
            closed = true
            ready = false
            generation++
            socket = ws
            ws = null
            toFail = pending.values.toList()
            pending.clear()
        }
        socket?.close(1000, null)
        toFail.forEach { it(Result.failure(IOException("closed"))) }
    }

    /** Starts a fresh connection (e.g. after the host URL changed). */
    fun restart() {
        val socket: WebSocket?
        val toFail: List<(Result<JSONObject>) -> Unit>
        synchronized(lock) {
            closed = false
            ready = false
            retry = 0
            generation++
            socket = ws
            ws = null
            reconnectToken = null
            toFail = pending.values.toList()
            pending.clear()
        }
        socket?.close(1000, null)
        toFail.forEach { it(Result.failure(IOException("reconnecting"))) }
        open(announce = true)
    }

    private fun open(announce: Boolean) {
        if (closed) return
        if (announce) listener.onState(State.CONNECTING, null)
        val request = Request.Builder()
            .url(wsUrl)
            .header("Sec-WebSocket-Protocol", PROTOCOL)
            .build()
        val gen: Int
        synchronized(lock) {
            gen = ++generation
            ws = http.newWebSocket(request, SocketListener(gen))
        }
    }

    private inner class SocketListener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val hello = JSONObject()
                .put("type", "hello")
                .put("api_revision", API_REVISION)
                .put("client", JSONObject().put("kind", "app").put("platform", "android").put("name", "RexDroid").put("version", "0.1.1"))
            reconnectToken?.let { hello.put("reconnect_token", it) }
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
            if (synchronized(lock) { gen != generation }) return
            when (msg.optString("type")) {
                "welcome" -> onWelcome(msg)
                "response" -> onResponse(msg)
                "event" -> onEvent(msg)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            disconnected(gen, if (reason.isNotBlank()) reason else "closed ($code)")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            disconnected(gen, t.message ?: response?.message ?: "connection failed")
        }
    }

    private fun onWelcome(msg: JSONObject) {
        if (msg.optString("protocol") != PROTOCOL) {
            synchronized(lock) { ws }?.close(1002, "bad protocol")
            return
        }
        val token = msg.optJSONObject("client")?.optString("reconnect_token")?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (token != null) reconnectToken = token
            ready = true
            retry = 0
        }
        val t = token
        post {
            if (t != null) onReconnectToken?.invoke(t)
            listener.onState(State.READY, null)
        }
    }

    private fun onResponse(msg: JSONObject) {
        val id = msg.optString("id")
        val cb = synchronized(lock) { pending.remove(id) } ?: return
        val error = msg.optJSONObject("error")
        if (error != null) {
            val code = error.optString("code", "error")
            val text = error.optString("message", code)
            post { cb(Result.failure(IOException("$code: $text"))) }
        } else {
            val payload = msg.optJSONObject("payload") ?: JSONObject()
            post { cb(Result.success(payload)) }
        }
    }

    private fun onEvent(msg: JSONObject) {
        val outer = msg.optJSONObject("payload") ?: return
        if (outer.optString("type") == "session_event") {
            val inner = outer.optJSONObject("payload") ?: return
            val sessionId = inner.optString("session_id").takeIf { it.isNotEmpty() }
            val event = inner.optJSONObject("event") ?: return
            val type = event.optString("type")
            val payload = event.optJSONObject("payload") ?: JSONObject()
            post { listener.onSessionEvent(sessionId, type, payload) }
        } else {
            val type = outer.optString("type")
            val payload = outer.optJSONObject("payload") ?: JSONObject()
            post { listener.onSessionEvent(null, type, payload) }
        }
    }

    private fun disconnected(gen: Int, reason: String?) {
        val notify: Boolean
        val toFail: List<(Result<JSONObject>) -> Unit>
        synchronized(lock) {
            if (gen != generation) return
            notify = (ready || ws != null) && !closed
            ready = false
            ws = null
            toFail = pending.values.toList()
            pending.clear()
        }
        if (toFail.isNotEmpty()) {
            post { toFail.forEach { it(Result.failure(IOException("connection lost"))) } }
        }
        if (!notify) return
        post { listener.onState(State.OFFLINE, reason) }
        val delay = minOf(10_000L, 500L shl minOf(retry++, 5))
        scheduler.schedule({ post { if (!closed) open(announce = true) } }, delay, TimeUnit.MILLISECONDS)
    }

    private fun call(method: String, payload: JSONObject?, cb: (Result<JSONObject>) -> Unit) {
        val id: String
        val socket: WebSocket
        synchronized(lock) {
            val s = ws
            if (!ready || s == null) {
                post { cb(Result.failure(IOException("not connected"))) }
                return
            }
            id = (++nextId).toString()
            pending[id] = cb
            socket = s
        }
        val msg = JSONObject().put("type", "request").put("id", id).put("method", method)
        if (payload != null) msg.put("payload", payload)
        if (!socket.send(msg.toString())) {
            synchronized(lock) { pending.remove(id) }
            post { cb(Result.failure(IOException("send failed"))) }
        }
    }

    private fun sessionPayload(sessionId: String, blockId: String? = null) =
        JSONObject().put("session_id", sessionId).also { if (blockId != null) it.put("block_id", blockId) }

    fun bootstrap(cb: (Result<List<RexSession>>) -> Unit) {
        val payload = JSONObject().put("event_scope", "session").put("attach_session_ids", JSONArray())
        call("session.bootstrap", payload) { r ->
            cb(r.map { parseSessions(it.optJSONObject("attach_all") ?: JSONObject()) })
        }
    }

    fun listSessions(cb: (Result<List<RexSession>>) -> Unit) =
        call("session.list", null) { r -> cb(r.map { parseSessions(it) }) }

    fun createSession(cb: (Result<String>) -> Unit) {
        val layout = JSONObject().put("block", JSONObject().put("flavor", FLAVOR_SHELL))
        val payload = JSONObject().put("initial_windows", JSONArray().put(JSONObject().put("layout", layout)))
        call("session.create", payload) { r -> cb(r.map { it.getString("session_id") }) }
    }

    fun destroySession(sessionId: String, cb: (Result<Unit>) -> Unit = {}) =
        call("session.destroy", sessionPayload(sessionId)) { r -> cb(r.map { }) }

    fun attach(sessionId: String, cb: (Result<RexView>) -> Unit) =
        call("session.attach", sessionPayload(sessionId)) { r ->
            cb(r.map { parseView(it.getJSONObject("view")) })
        }

    fun view(sessionId: String, cb: (Result<RexView>) -> Unit) =
        call("session.view", sessionPayload(sessionId)) { r -> cb(r.map { parseView(it) }) }

    fun focusWindow(sessionId: String, windowId: String, cb: (Result<Unit>) -> Unit = {}) =
        call("session.focus_window", sessionPayload(sessionId).put("window_id", windowId)) { r -> cb(r.map { }) }

    fun newWindow(sessionId: String, cb: (Result<String>) -> Unit) {
        val layout = JSONObject().put("block", JSONObject().put("flavor", FLAVOR_SHELL))
        val payload = sessionPayload(sessionId).put("layout", layout)
        call("session.new_window", payload) { r -> cb(r.map { it.optString("window_id") }) }
    }

    fun ownBlock(sessionId: String, blockId: String, cb: (Result<Unit>) -> Unit = {}) {
        val payload = sessionPayload(sessionId, blockId).put("block_ids", JSONArray().put(blockId)).put("mode", "take")
        call("session.own_block", payload) { r -> cb(r.map { }) }
    }

    fun resize(sessionId: String, blockId: String, columns: Int, rows: Int, cb: (Result<Unit>) -> Unit = {}) {
        val payload = sessionPayload(sessionId, blockId).put("args", JSONObject().put("columns", columns).put("rows", rows))
        call("com.superlogical.terminal.resize", payload) { r -> cb(r.map { }) }
    }

    fun write(sessionId: String, blockId: String, data: String, cb: (Result<Unit>) -> Unit = {}) {
        val payload = sessionPayload(sessionId, blockId).put("args", JSONObject().put("data", data))
        call("com.superlogical.terminal.write", payload) { r -> cb(r.map { }) }
    }

    /** Reads the whole screen and scrollback as VT escape sequences, following blob pages when large. */
    fun formatVt(sessionId: String, blockId: String, maxBytes: Int = MAX_BLOB_CHUNK, cb: (Result<String>) -> Unit) {
        val args = JSONObject().put("format", "vt").put("extra_cursor", true).put("extra_modes", true).put("max_bytes", maxBytes)
        val payload = sessionPayload(sessionId, blockId).put("args", args)
        call("com.superlogical.terminal.format", payload) { r ->
            r.fold({ o ->
                val sb = StringBuilder(o.optString("content"))
                if (o.has("id") && !o.isNull("id")) {
                    readMore(sessionId, blockId, o.getLong("id"), sb.toString().toByteArray(Charsets.UTF_8).size, maxBytes, sb, cb)
                } else {
                    cb(Result.success(sb.toString()))
                }
            }, { cb(Result.failure(it)) })
        }
    }

    private fun readMore(
        sessionId: String,
        blockId: String,
        id: Long,
        offset: Int,
        maxBytes: Int,
        sb: StringBuilder,
        cb: (Result<String>) -> Unit,
    ) {
        val args = JSONObject().put("id", id).put("offset", offset).put("max_bytes", maxBytes)
        val payload = sessionPayload(sessionId, blockId).put("args", args)
        call("com.superlogical.terminal.blob_read", payload) { r ->
            r.fold({ o ->
                val data = o.optString("data")
                sb.append(data)
                if (o.optBoolean("eof", true)) cb(Result.success(sb.toString()))
                else readMore(sessionId, blockId, id, offset + data.toByteArray(Charsets.UTF_8).size, maxBytes, sb, cb)
            }, { cb(Result.failure(it)) })
        }
    }

    companion object {
        const val PROTOCOL = "rex.control.v1"
        const val API_REVISION = 31
        const val FLAVOR_SHELL = "com.superlogical.terminal.shell"
        private const val MAX_BLOB_CHUNK = 900_000

        private fun parseSessions(o: JSONObject): List<RexSession> {
            val arr = o.optJSONArray("sessions") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                RexSession(s.optString("session_id"), s.optString("label"))
            }.filter { it.id.isNotEmpty() }
        }

        private fun parseView(o: JSONObject): RexView {
            val windows = ArrayList<RexWindow>()
            val wa = o.optJSONArray("windows")
            if (wa != null) for (i in 0 until wa.length()) {
                val w = wa.optJSONObject(i) ?: continue
                val blocks = ArrayList<RexBlock>()
                val seen = HashSet<String>()
                val la = w.optJSONArray("layers")
                if (la != null) for (li in 0 until la.length()) {
                    val blocksArr = la.optJSONObject(li)?.optJSONArray("blocks") ?: continue
                    for (bi in 0 until blocksArr.length()) {
                        val b = blocksArr.optJSONObject(bi) ?: continue
                        val id = b.optString("block_id")
                        if (id.isEmpty() || !seen.add(id)) continue
                        blocks.add(
                            RexBlock(
                                id = id,
                                label = b.optString("label"),
                                creator = b.optString("creator_name"),
                                flavor = b.optString("flavor"),
                            )
                        )
                    }
                }
                windows.add(
                    RexWindow(
                        id = w.optString("window_id"),
                        label = w.optString("label"),
                        focusedBlockId = w.optString("focused_block_id").takeIf { it.isNotEmpty() },
                        blocks = blocks,
                    )
                )
            }
            return RexView(
                revision = o.optLong("revision"),
                sessionId = o.optString("session_id"),
                label = o.optString("label"),
                activeWindowId = o.optString("active_window_id").takeIf { it.isNotEmpty() },
                windows = windows,
            )
        }
    }
}
