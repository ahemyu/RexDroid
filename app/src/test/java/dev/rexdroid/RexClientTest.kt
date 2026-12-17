package dev.rexdroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs against a real Rex server on a TCP listener: REX_TEST_URL (default http://127.0.0.1:17297).
 */
class RexClientTest {
    private val base = System.getenv("REX_TEST_URL") ?: "http://127.0.0.1:17297"

    private fun <T> await(block: ((Result<T>) -> Unit) -> Unit): Result<T> {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Result<T>>()
        block { r ->
            ref.set(r)
            latch.countDown()
        }
        assertTrue("timed out waiting for response", latch.await(20, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun screenText(emu: VtScreen): String =
        (0 until emu.rows).joinToString("\n") { r ->
            (0 until emu.cols).joinToString("") { c -> emu.grid[r][c].text }
        }

    private fun waitForVt(client: RexClient, sid: String, bid: String, needle: String): String {
        var vt = ""
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            vt = await<String> { cb -> client.formatVt(sid, bid, cb = cb) }.getOrThrow()
            if (vt.contains(needle)) {
                // Give the program a moment to finish printing everything on the line.
                Thread.sleep(120)
                vt = await<String> { cb -> client.formatVt(sid, bid, cb = cb) }.getOrThrow()
                return vt
            }
            Thread.sleep(120)
        }
        return vt
    }

    @Test
    fun fullFlow() {
        val ready = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val client = RexClient(base, { it() }, object : RexClient.Listener {
            override fun onState(state: RexClient.State, detail: String?) {
                if (state == RexClient.State.READY) ready.countDown()
            }

            override fun onSessionEvent(sessionId: String?, type: String, payload: JSONObject) {
                events.add(type)
            }
        })
        var created: String? = null
        try {
            client.connect()
            assertTrue("client did not become ready", ready.await(10, TimeUnit.SECONDS))

            val before = await<List<RexSession>> { cb -> client.bootstrap(cb) }.getOrThrow()
            println("sessions before: ${before.map { it.label }}")

            created = await<String> { cb -> client.createSession(cb) }.getOrThrow()
            val sid = created
            val sessionList = await<List<RexSession>> { cb -> client.listSessions(cb) }.getOrThrow()
            assertTrue(sessionList.any { it.id == sid })

            val attach = await<RexView> { cb -> client.attach(sid, cb) }.getOrThrow()
            val firstWindow = attach.activeWindow()!!
            val bid = firstWindow.terminalBlock()!!.id
            assertEquals("com.superlogical.terminal.shell", firstWindow.terminalBlock()!!.flavor)

            await<Unit> { cb -> client.ownBlock(sid, bid, cb) }.getOrThrow()
            await<Unit> { cb -> client.resize(sid, bid, 64, 16, cb) }.getOrThrow()
            Thread.sleep(400)

            await<Unit> { cb ->
                client.write(sid, bid, "echo hello-rex-test; printf '\\033[1;31mRED\\033[0m ok\\n'\r", cb)
            }.getOrThrow()

            val vt = waitForVt(client, sid, bid, "RED ok")
            val emu = VtScreen(64, 16)
            emu.feed(vt)
            val text = screenText(emu)
            println(text)
            assertTrue("screen has command output:\n$text", text.contains("hello-rex-test"))
            assertTrue("screen has colored line:\n$text", text.contains("RED ok"))
            assertTrue("vt contains color escapes", vt.contains("m") && vt.contains("\u001b["))

            val lines = (0 until emu.rows).map { r -> (0 until emu.cols).joinToString("") { c -> emu.grid[r][c].text } }
            val row = lines.indexOfFirst { it.contains("RED ok") }
            assertTrue("output line found", row >= 0)
            val col = lines[row].indexOf("RED ok")
            assertNotEquals("RED should carry a color", -1, emu.grid[row][col].fg)
            assertEquals("space after RED is plain", -1, emu.grid[row][col + 3].fg)

            // Same snapshot split into tiny pages via blob_read.
            val paged = await<String> { cb -> client.formatVt(sid, bid, 48, cb) }.getOrThrow()
            val vtAgain = await<String> { cb -> client.formatVt(sid, bid, cb = cb) }.getOrThrow()
            assertEquals(vtAgain, paged)

            // Second window via tab.
            val win2 = await<String> { cb -> client.newWindow(sid, cb) }.getOrThrow()
            assertTrue(win2.startsWith("window:"))
            val v2 = await<RexView> { cb -> client.view(sid, cb) }.getOrThrow()
            assertEquals(2, v2.windows.size)
            assertEquals(win2, v2.activeWindowId)
            val bid2 = v2.activeWindow()!!.terminalBlock()!!.id
            await<Unit> { cb -> client.ownBlock(sid, bid2, cb) }.getOrThrow()
            await<Unit> { cb -> client.resize(sid, bid2, 64, 16, cb) }.getOrThrow()
            Thread.sleep(400)
            await<Unit> { cb -> client.write(sid, bid2, "printf 'SECOND%s\\n' -WINDOW\r", cb) }.getOrThrow()
            val vt2 = waitForVt(client, sid, bid2, "SECOND-WINDOW")
            val emu2 = VtScreen(64, 16)
            emu2.feed(vt2)
            assertTrue("second window shows output:\n" + screenText(emu2), screenText(emu2).contains("SECOND-WINDOW"))
            assertTrue("new window starts fresh", !screenText(emu2).contains("hello-rex-test"))

            // Switch back to the first window.
            await<Unit> { cb -> client.focusWindow(sid, firstWindow.id, cb) }.getOrThrow()
            val v3 = await<RexView> { cb -> client.view(sid, cb) }.getOrThrow()
            assertEquals(firstWindow.id, v3.activeWindowId)
            assertEquals(bid, v3.activeWindow()!!.terminalBlock()!!.id)

            assertTrue("session events arrived", events.isNotEmpty())
            println("events seen: ${events.distinct()}")
        } finally {
            created?.let { sid -> await<Unit> { cb -> client.destroySession(sid, cb) } }
            client.close()
        }
    }
}
