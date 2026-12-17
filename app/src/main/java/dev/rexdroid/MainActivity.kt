package dev.rexdroid

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

class MainActivity : Activity(), RexClient.Listener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var terminal: TerminalView
    private lateinit var statusView: TextView
    private lateinit var sessionTabs: LinearLayout
    private lateinit var windowTabs: LinearLayout
    private lateinit var windowBar: HorizontalScrollView
    private lateinit var input: EditText

    private var client: RexClient? = null
    private var host = ""
    private var state = RexClient.State.OFFLINE
    private var sessions: List<RexSession> = emptyList()
    private var selectedSessionId: String? = null
    private var attachedSessionId: String? = null
    private var view: RexView? = null
    private var blockId: String? = null

    private var lastContent = ""
    private var polling = false
    private var pollSeq = 0
    private var pollErrors = 0
    private var fastUntil = 0L
    private var pollNotBefore = 0L
    private var lastPollAt = 0L
    private var gridCols = 80
    private var gridRows = 24
    private var gridDirty = false
    private var gridResizeAt = 0L
    private var sessionsDirty = false
    private var sessionsRefreshAt = 0L
    private var viewDirty = false
    private var viewRefreshAt = 0L
    private var resumed = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            tick()
            main.postDelayed(this, 60)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("rex", MODE_PRIVATE)
        buildUi()
        host = prefs.getString("host", "") ?: ""
        selectedSessionId = prefs.getString("session", null)
        if (host.isBlank()) {
            showHostDialog()
        } else {
            startClient()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        main.removeCallbacks(pollRunnable)
        main.post(pollRunnable)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        main.removeCallbacks(pollRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        resumed = false
        main.removeCallbacks(pollRunnable)
        client?.close()
        client = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
        }

        // Top bar: title, status, host button.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(color(R.color.bg_bar))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        topBar.addView(TextView(this).apply {
            text = "RexDroid"
            textSize = 16f
            setTextColor(color(R.color.fg))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, dp(10), 0)
        })
        statusView = TextView(this).apply {
            text = "idle"
            textSize = 12f
            setTextColor(color(R.color.fg_dim))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topBar.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(smallButton("Host") { showHostDialog() })
        root.addView(topBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Session tabs.
        sessionTabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(scrollRow(sessionTabs), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Window tabs.
        windowTabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        windowBar = scrollRow(windowTabs)
        root.addView(windowBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Terminal.
        terminal = TerminalView(this)
        terminal.onInput = { seq -> send(seq) }
        terminal.onGridSize = { c, r ->
            if (c != gridCols || r != gridRows) {
                gridCols = c
                gridRows = r
                gridDirty = true
                gridResizeAt = SystemClock.uptimeMillis() + 120
            }
        }
        root.addView(terminal, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Special keys.
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 0)
        }
        val keys = listOf(
            "Esc" to "\u001b",
            "Tab" to "\t",
            "^C" to "\u0003",
            "^D" to "\u0004",
            "^L" to "\u000c",
            "^Z" to "\u001a",
            "←" to "\u001b[D",
            "↑" to "\u001b[A",
            "↓" to "\u001b[B",
            "→" to "\u001b[C",
        )
        for ((label, seq) in keys) keyRow.addView(smallButton(label) { send(seq) }, rowParams())
        val keyBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(keyRow)
        }
        root.addView(keyBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Input row.
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        input = EditText(this).apply {
            hint = "type command"
            textSize = 14f
            setTextColor(color(R.color.fg))
            setHintTextColor(color(R.color.fg_dim))
            setBackgroundResource(R.drawable.input_bg)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    sendInput()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        inputRow.addView(smallButton("Send") { sendInput() })
        root.addView(inputRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)

        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(0, bars.top, 0, bars.bottom)
                insets
            }
        }
        renderTabs()
    }

    private fun color(id: Int): Int = getColor(id)

    private fun scrollRow(row: LinearLayout) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        setPadding(dp(8), dp(4), dp(8), dp(4))
        addView(row)
    }

    private fun rowParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginEnd = dp(6)
    }

    private fun smallButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(color(R.color.fg))
        gravity = Gravity.CENTER
        setPadding(dp(11), dp(7), dp(11), dp(7))
        setBackgroundResource(R.drawable.btn_bg)
        isFocusable = false
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = rowParams()
    }

    private fun tabView(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(color(if (selected) R.color.accent else R.color.fg))
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setBackgroundResource(if (selected) R.drawable.tab_on_bg else R.drawable.btn_bg)
        isFocusable = false
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = rowParams()
    }

    private fun renderTabs() {
        sessionTabs.removeAllViews()
        for (s in sessions) {
            sessionTabs.addView(tabView(s.label.ifEmpty { s.id.takeLast(6) }, s.id == selectedSessionId) { selectSession(s.id) })
        }
        sessionTabs.addView(tabView("+", false) { createSession() })

        windowTabs.removeAllViews()
        val v = view
        val current = v != null && v.sessionId == selectedSessionId
        windowBar.visibility = if (selectedSessionId != null) View.VISIBLE else View.GONE
        if (current && v != null) {
            val active = v.activeWindowId
            for (w in v.windows) {
                windowTabs.addView(tabView(w.label.ifEmpty { "window" }, w.id == active) { focusWindow(w.id) })
            }
            windowTabs.addView(tabView("+", false) { newWindow() })
        }
    }

    private fun setStatus(text: String, colorId: Int) {
        statusView.text = text
        statusView.setTextColor(color(colorId))
    }

    // ---- Connection ----

    private fun showHostDialog() {
        val edit = EditText(this).apply {
            setText(host)
            hint = "https://rex.<tailnet>.ts.net"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setSelection(text.length)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(6), dp(20), 0)
            addView(edit)
        }
        AlertDialog.Builder(this)
            .setTitle("Rex server")
            .setMessage("Server address: http://<lan-ip>:7297 on Wi-Fi, or the https:// tailnet address from anywhere")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val normalized = normalizeHost(edit.text.toString())
                if (normalized.isNotEmpty()) {
                    host = normalized
                    prefs.edit().putString("host", host).remove("token").apply()
                    startClient()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun normalizeHost(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        s = when {
            s.startsWith("ws://", true) -> "http://" + s.substring(5)
            s.startsWith("wss://", true) -> "https://" + s.substring(6)
            s.startsWith("http://", true) || s.startsWith("https://", true) -> s
            else -> "http://$s"
        }
        val schemeEnd = s.indexOf("://") + 3
        val end = s.indexOfAny(charArrayOf('/', '?', '#'), schemeEnd).let { if (it < 0) s.length else it }
        return s.substring(0, end).lowercase()
    }

    private fun startClient() {
        client?.close()
        client = null
        attachedSessionId = null
        blockId = null
        polling = false
        pollSeq++
        state = RexClient.State.CONNECTING
        setStatus("connecting", R.color.fg_dim)
        val c = RexClient(host, { block -> main.post(Runnable { block() }) }, this)
        c.reconnectToken = prefs.getString("token", null)
        c.onReconnectToken = { token -> prefs.edit().putString("token", token).apply() }
        client = c
        c.connect()
    }

    override fun onState(state: RexClient.State, detail: String?) {
        this.state = state
        when (state) {
            RexClient.State.READY -> {
                setStatus("connected", R.color.accent)
                client?.bootstrap { r ->
                    r.onSuccess { onSessionsLoaded(it) }
                    r.onFailure {
                        setStatus("error: ${it.message}", R.color.danger)
                        sessionsDirty = true
                        sessionsRefreshAt = SystemClock.uptimeMillis() + 1500
                    }
                }
            }
            RexClient.State.CONNECTING -> setStatus(if (detail == null) "connecting" else "connecting: $detail", R.color.fg_dim)
            RexClient.State.OFFLINE -> {
                attachedSessionId = null
                polling = false
                pollSeq++
                setStatus(if (detail != null) "offline: $detail" else "offline", R.color.danger)
            }
        }
    }

    override fun onSessionEvent(sessionId: String?, type: String, payload: JSONObject) {
        when (type) {
            "session_created", "session_destroyed", "session_moved" -> {
                if (!sessionsDirty) {
                    sessionsDirty = true
                    sessionsRefreshAt = SystemClock.uptimeMillis() + 120
                }
            }
            "session_view_changed", "window_created", "window_closed", "window_label_changed",
            "active_window_changed", "block_created", "block_closed", "block_owner_changed",
            "session_label_changed" -> {
                if (sessionId == selectedSessionId && !viewDirty) {
                    viewDirty = true
                    viewRefreshAt = SystemClock.uptimeMillis() + 100
                }
            }
        }
    }

    // ---- Selection and views ----

    private fun onSessionsLoaded(list: List<RexSession>) {
        sessions = list
        val sel = selectedSessionId
        if (sel != null && list.any { it.id == sel }) {
            renderTabs()
            if (state == RexClient.State.READY && attachedSessionId != sel) attach(sel)
        } else if (list.isNotEmpty()) {
            selectSession(list.first().id)
        } else {
            selectedSessionId = null
            attachedSessionId = null
            view = null
            blockId = null
            polling = false
            pollSeq++
            lastContent = ""
            terminal.clearGrid(gridCols, gridRows)
            renderTabs()
        }
    }

    private fun selectSession(id: String) {
        if (selectedSessionId == id && attachedSessionId == id) return
        selectedSessionId = id
        attachedSessionId = null
        view = null
        blockId = null
        lastContent = ""
        pollErrors = 0
        polling = false
        pollSeq++
        terminal.clearGrid(gridCols, gridRows)
        prefs.edit().putString("session", id).apply()
        renderTabs()
        if (state == RexClient.State.READY) attach(id)
    }

    private fun attach(id: String) {
        val c = client ?: return
        c.attach(id) { r ->
            if (selectedSessionId != id) return@attach
            r.onSuccess { v ->
                attachedSessionId = id
                fastUntil = SystemClock.uptimeMillis() + 800
                pollNotBefore = SystemClock.uptimeMillis() + 30
                applyView(v)
            }
            r.onFailure { setStatus("attach failed: ${it.message}", R.color.danger) }
        }
    }

    private fun applyView(v: RexView) {
        if (v.sessionId != selectedSessionId) return
        val old = view
        if (old != null && old.sessionId == v.sessionId && v.revision < old.revision) return
        view = v
        val newBlock = v.activeWindow()?.terminalBlock()?.id
        renderTabs()
        if (newBlock != blockId) {
            blockId = newBlock
            lastContent = ""
            pollErrors = 0
            polling = false
            pollSeq++
            terminal.clearGrid(gridCols, gridRows)
            if (newBlock != null) {
                val now = SystemClock.uptimeMillis()
                fastUntil = now + 1000
                pollNotBefore = now + 30
                client?.ownBlock(v.sessionId, newBlock)
                client?.resize(v.sessionId, newBlock, gridCols, gridRows)
            }
        }
    }

    private fun createSession() {
        setStatus("creating session", R.color.fg_dim)
        client?.createSession { r ->
            r.onSuccess { id ->
                setStatus("connected", R.color.accent)
                selectSession(id)
            }
            r.onFailure { setStatus("create failed: ${it.message}", R.color.danger) }
        }
    }

    private fun newWindow() {
        val sid = selectedSessionId ?: return
        client?.newWindow(sid) { r ->
            r.onSuccess { refreshViewNow() }
            r.onFailure { setStatus("new window failed: ${it.message}", R.color.danger) }
        }
    }

    private fun focusWindow(windowId: String) {
        val sid = selectedSessionId ?: return
        val c = client ?: return
        c.focusWindow(sid, windowId) { r ->
            r.onSuccess { refreshViewNow() }
            r.onFailure { setStatus("focus failed: ${it.message}", R.color.danger) }
        }
    }

    private fun refreshViewNow() {
        val sid = selectedSessionId ?: return
        val c = client ?: return
        viewDirty = false
        c.view(sid) { r ->
            if (sid != selectedSessionId) return@view
            r.onSuccess { applyView(it) }
        }
    }

    // ---- Input and polling ----

    private fun sendInput() {
        val text = input.text.toString()
        input.text.clear()
        send(text + "\r")
    }

    private fun send(data: String) {
        val sid = selectedSessionId ?: return
        val bid = blockId ?: return
        val c = client ?: return
        if (state != RexClient.State.READY || attachedSessionId != sid) {
            setStatus("not attached", R.color.danger)
            return
        }
        val now = SystemClock.uptimeMillis()
        fastUntil = now + 1500
        pollNotBefore = now + 50
        c.write(sid, bid, data) { r ->
            r.onFailure { setStatus("send failed: ${it.message}", R.color.danger) }
        }
    }

    private fun poll(sid: String, bid: String) {
        val c = client ?: return
        polling = true
        lastPollAt = SystemClock.uptimeMillis()
        val token = ++pollSeq
        c.formatVt(sid, bid) { r ->
            if (token == pollSeq) polling = false
            if (blockId != bid || selectedSessionId != sid) return@formatVt
            r.onSuccess { content ->
                pollErrors = 0
                if (content != lastContent) {
                    lastContent = content
                    fastUntil = maxOf(fastUntil, SystemClock.uptimeMillis() + 500)
                    terminal.showSnapshot(content, gridCols, gridRows)
                }
            }
            r.onFailure {
                pollErrors++
                if (pollErrors == 3) setStatus("read failed: ${it.message}", R.color.danger)
            }
        }
    }

    private fun tick() {
        val now = SystemClock.uptimeMillis()
        val c = client ?: return

        if (sessionsDirty && now >= sessionsRefreshAt && state == RexClient.State.READY) {
            sessionsDirty = false
            c.listSessions { r -> r.onSuccess { onSessionsLoaded(it) } }
        }

        val sid = selectedSessionId
        if (viewDirty && now >= viewRefreshAt && state == RexClient.State.READY && attachedSessionId == sid && sid != null) {
            refreshViewNow()
        }

        val bid = blockId
        if (state == RexClient.State.READY && attachedSessionId == sid && sid != null && bid != null) {
            if (gridDirty && now >= gridResizeAt) {
                gridDirty = false
                c.resize(sid, bid, gridCols, gridRows)
                fastUntil = now + 600
                pollNotBefore = now + 40
            }
            if (!polling && now >= pollNotBefore) {
                val interval = if (now < fastUntil) 100L else 500L
                if (now - lastPollAt >= interval) poll(sid, bid)
            }
        }
    }
}
