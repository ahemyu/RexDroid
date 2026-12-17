package dev.rexdroid

object TerminalPalette {
    val base = intArrayOf(
        0x1C2128, 0xF07178, 0xA6D189, 0xE5C07B, 0x82AAFF, 0xC792EA, 0x7FDBCA, 0xD6DEEB,
        0x5C6773, 0xFF8B92, 0xB9E39B, 0xFFD68A, 0x9DC1FF, 0xDDB3F8, 0x99F6E4, 0xFFFFFF
    )

    fun color256(n: Int): Int {
        if (n in 0..15) return base[n]
        if (n in 16..231) {
            val i = n - 16
            fun c(v: Int) = if (v == 0) 0 else 55 + v * 40
            return (c(i / 36) shl 16) or (c((i / 6) % 6) shl 8) or c(i % 6)
        }
        if (n in 232..255) {
            val v = 8 + (n - 232) * 10
            return (v shl 16) or (v shl 8) or v
        }
        return -1
    }
}

class Cell {
    var text: String = " "
    var fg: Int = -1
    var bg: Int = -1
    var attr: Int = 0

    fun reset(background: Int = -1) {
        text = " "; fg = -1; bg = background; attr = 0
    }

    fun copyFrom(o: Cell) {
        text = o.text; fg = o.fg; bg = o.bg; attr = o.attr
    }
}

/**
 * A small VT100/xterm screen. Enough for shells, prompts, TUIs and colors.
 * It is fed with the `format: "vt"` snapshot from Rex on every refresh.
 */
class VtScreen(cols: Int = 80, rows: Int = 24) {
    var cols = cols
        private set
    var rows = rows
        private set

    var grid: Array<Array<Cell>> = Array(rows) { blankRow(cols) }
        private set
    val history = ArrayList<Array<Cell>>()
    var cursorRow = 0
    var cursorCol = 0
    var cursorVisible = true
    var scrollTop = 0
    var scrollBottom = rows - 1
    var wrapNext = false
    var altScreen = false
        private set
    var mouseReporting = false
        private set
    var sgrMouse = false
        private set

    private var mouseModes = 0

    private var curFg = -1
    private var curBg = -1
    private var curAttr = 0
    private var savedRow = 0
    private var savedCol = 0
    private var savedFg = -1
    private var savedBg = -1
    private var savedAttr = 0
    private var autowrap = true

    private var state = S_GROUND
    private val csi = StringBuilder()
    private val maxHistory = 1500

    private fun blankRow(width: Int, bg: Int = -1) = Array(width) { Cell().apply { reset(bg) } }

    fun reset() {
        grid = Array(rows) { blankRow(cols) }
        history.clear()
        cursorRow = 0; cursorCol = 0; cursorVisible = true
        scrollTop = 0; scrollBottom = rows - 1
        wrapNext = false; altScreen = false; mouseModes = 0; mouseReporting = false; sgrMouse = false
        curFg = -1; curBg = -1; curAttr = 0
        savedRow = 0; savedCol = 0; savedFg = -1; savedBg = -1; savedAttr = 0
        autowrap = true
        state = S_GROUND; csi.setLength(0)
    }

    fun resize(newCols: Int, newRows: Int) {
        if (newCols == cols && newRows == rows) return
        val ng = Array(newRows) { blankRow(newCols) }
        for (r in 0 until minOf(rows, newRows)) {
            for (c in 0 until minOf(cols, newCols)) ng[r][c].copyFrom(grid[r][c])
        }
        cols = newCols; rows = newRows; grid = ng
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        scrollTop = 0; scrollBottom = rows - 1; wrapNext = false
    }

    fun feed(s: String) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when (state) {
                S_GROUND -> {
                    if (ch == '\u001b') {
                        state = S_ESC
                    } else if (ch.code < 0x20 || ch.code == 0x7f) {
                        control(ch)
                    } else if (Character.isHighSurrogate(ch) && i + 1 < s.length) {
                        val cp = Character.toCodePoint(ch, s[i + 1]); i++
                        printCp(cp)
                    } else {
                        printCp(ch.code)
                    }
                }
                S_ESC -> {
                    state = S_GROUND
                    when (ch) {
                        '[' -> { csi.setLength(0); state = S_CSI }
                        ']' -> state = S_OSC
                        'P', '^', '_' -> state = S_STR
                        '7' -> saveCursor()
                        '8' -> restoreCursor()
                        'D' -> lineFeed()
                        'M' -> reverseIndex()
                        'E' -> { cursorCol = 0; lineFeed() }
                        'c' -> reset()
                        in "()*+-./#% " -> state = S_SKIP_ONE
                    }
                }
                S_CSI -> {
                    csi.append(ch)
                    if (ch.code in 0x40..0x7E) {
                        val finalCh = ch
                        val body = csi.substring(0, csi.length - 1)
                        state = S_GROUND
                        handleCsi(body, finalCh)
                    }
                }
                S_OSC -> {
                    if (ch == '\u0007') state = S_GROUND
                    else if (ch == '\u001b') state = S_OSC_ESC
                }
                S_OSC_ESC -> state = if (ch == '\\') S_GROUND else S_OSC
                S_STR -> if (ch == '\u001b') state = S_STR_ESC
                S_STR_ESC -> state = if (ch == '\\') S_GROUND else S_STR
                S_SKIP_ONE -> state = S_GROUND
            }
            i++
        }
    }

    private fun control(ch: Char) {
        when (ch) {
            '\r' -> { cursorCol = 0; wrapNext = false }
            '\n' -> lineFeed()
            '\b' -> { if (cursorCol > 0) cursorCol--; wrapNext = false }
            '\t' -> {
                val c = minOf(cursorCol, cols - 1)
                cursorCol = minOf(cols - 1, (c / 8 + 1) * 8)
                wrapNext = false
            }
            '\u000e', '\u000f' -> {}
        }
    }

    private fun printCp(cp: Int) {
        val width = charWidth(cp)
        if (wrapNext) {
            if (autowrap) { cursorCol = 0; lineFeed() } else wrapNext = false
        }
        if (width == 2 && cursorCol == cols - 1) {
            if (autowrap) { eraseCell(cursorRow, cursorCol); cursorCol = 0; lineFeed() } else return
        }
        if (cursorRow !in 0 until rows) return
        cursorCol = cursorCol.coerceIn(0, cols - 1)
        val text = String(Character.toChars(cp))
        val cell = grid[cursorRow][cursorCol]
        cell.text = text; cell.fg = curFg; cell.bg = curBg; cell.attr = curAttr
        if (width == 2 && cursorCol + 1 < cols) {
            val c2 = grid[cursorRow][cursorCol + 1]
            c2.text = ""; c2.fg = curFg; c2.bg = curBg; c2.attr = curAttr or A_CONT
        }
        cursorCol += width
        if (cursorCol >= cols) {
            cursorCol = cols - 1
            wrapNext = true
        }
    }

    private fun charWidth(cp: Int): Int {
        if (cp < 0x1100) return 1
        return if ((cp in 0x1100..0x115F) || (cp in 0x2E80..0xA4CF) || (cp in 0xAC00..0xD7A3) ||
            (cp in 0xF900..0xFAFF) || (cp in 0xFE30..0xFE6F) || (cp in 0xFF00..0xFF60) ||
            (cp in 0xFFE0..0xFFE6) || (cp in 0x1F300..0x1FAFF) || (cp in 0x20000..0x3FFFD)) 2 else 1
    }

    private fun eraseCell(r: Int, c: Int) {
        val cell = grid[r][c]
        cell.reset(curBg)
    }

    private fun lineFeed() {
        wrapNext = false
        if (cursorRow == scrollBottom) {
            scrollUp(1, scrollTop, scrollBottom)
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun reverseIndex() {
        wrapNext = false
        if (cursorRow == scrollTop) scrollDown(1, scrollTop, scrollBottom)
        else if (cursorRow > 0) cursorRow--
    }

    private fun scrollUp(n: Int, top: Int, bottom: Int) {
        if (bottom <= top || n <= 0) return
        val k = minOf(n, bottom - top + 1)
        repeat(k) {
            val removed = grid[top]
            if (top == 0 && !altScreen) {
                history.add(removed)
                if (history.size > maxHistory) history.removeAt(0)
            }
            for (r in top until bottom) grid[r] = grid[r + 1]
            grid[bottom] = blankRow(cols, curBg)
        }
    }

    private fun scrollDown(n: Int, top: Int, bottom: Int) {
        if (bottom <= top || n <= 0) return
        val k = minOf(n, bottom - top + 1)
        repeat(k) {
            for (r in bottom downTo top + 1) grid[r] = grid[r - 1]
            grid[top] = blankRow(cols, curBg)
        }
    }

    private fun saveCursor() {
        savedRow = cursorRow; savedCol = cursorCol
        savedFg = curFg; savedBg = curBg; savedAttr = curAttr
    }

    private fun restoreCursor() {
        cursorRow = savedRow.coerceIn(0, rows - 1)
        cursorCol = savedCol.coerceIn(0, cols - 1)
        curFg = savedFg; curBg = savedBg; curAttr = savedAttr
        wrapNext = false
    }

    private fun parseParams(body: String): List<String> {
        var start = 0
        while (start < body.length && body[start] in "?>=<!") start++
        val s = body.substring(start)
        return if (s.isEmpty()) emptyList() else s.split(';')
    }

    private fun num(tokens: List<String>, idx: Int, def: Int = 0): Int {
        val t = tokens.getOrNull(idx) ?: return def
        val head = t.substringBefore(':')
        return if (head.isEmpty()) def else head.toIntOrNull() ?: def
    }

    private fun handleCsi(rawBody: String, finalCh: Char) {
        val isPrivate = rawBody.startsWith("?")
        val tokens = parseParams(rawBody)
        val n = num(tokens, 0, 1).let { if (it == 0) 1 else it }
        when (finalCh) {
            'A' -> cursorRow = maxOf(if (cursorRow >= scrollTop) scrollTop else 0, cursorRow - n)
            'B' -> cursorRow = minOf(if (cursorRow <= scrollBottom) scrollBottom else rows - 1, cursorRow + n)
            'C' -> { cursorCol = minOf(cols - 1, cursorCol + n); wrapNext = false }
            'D' -> { cursorCol = maxOf(0, cursorCol - n); wrapNext = false }
            'E' -> { cursorRow = minOf(rows - 1, cursorRow + n); cursorCol = 0 }
            'F' -> { cursorRow = maxOf(0, cursorRow - n); cursorCol = 0 }
            'G', '`' -> { cursorCol = (num(tokens, 0, 1).coerceAtLeast(1) - 1).coerceIn(0, cols - 1); wrapNext = false }
            'd' -> cursorRow = (num(tokens, 0, 1).coerceAtLeast(1) - 1).coerceIn(0, rows - 1)
            'H', 'f' -> {
                cursorRow = (num(tokens, 0, 1).coerceAtLeast(1) - 1).coerceIn(0, rows - 1)
                cursorCol = (num(tokens, 1, 1).coerceAtLeast(1) - 1).coerceIn(0, cols - 1)
                wrapNext = false
            }
            'J' -> eraseDisplay(num(tokens, 0, 0))
            'K' -> eraseLine(num(tokens, 0, 0))
            'X' -> { val c = minOf(n, cols - cursorCol); for (i in 0 until c) eraseCell(cursorRow, cursorCol + i) }
            '@' -> insertChars(n)
            'P' -> deleteChars(n)
            'L' -> if (cursorRow in scrollTop..scrollBottom) scrollDown(n, cursorRow, scrollBottom)
            'M' -> if (cursorRow in scrollTop..scrollBottom) scrollUp(n, cursorRow, scrollBottom)
            'S' -> scrollUp(n, scrollTop, scrollBottom)
            'T' -> scrollDown(n, scrollTop, scrollBottom)
            'm' -> sgr(tokens)
            'r' -> {
                val top = (num(tokens, 0, 1).coerceAtLeast(1) - 1).coerceIn(0, rows - 1)
                val bottom = (num(tokens, 1, rows).coerceAtLeast(1) - 1).coerceIn(0, rows - 1)
                if (top < bottom) { scrollTop = top; scrollBottom = bottom }
                cursorRow = 0; cursorCol = 0; wrapNext = false
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'h', 'l' -> setModes(tokens, finalCh == 'h', isPrivate)
            else -> {}
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                for (c in cursorCol until cols) eraseCell(cursorRow, c)
                for (r in cursorRow + 1 until rows) for (c in 0 until cols) eraseCell(r, c)
            }
            1 -> {
                for (r in 0 until cursorRow) for (c in 0 until cols) eraseCell(r, c)
                for (c in 0..cursorCol.coerceAtMost(cols - 1)) eraseCell(cursorRow, c)
            }
            else -> {
                for (r in 0 until rows) for (c in 0 until cols) eraseCell(r, c)
                if (mode == 3) history.clear()
            }
        }
    }

    private fun eraseLine(mode: Int) {
        when (mode) {
            0 -> for (c in cursorCol until cols) eraseCell(cursorRow, c)
            1 -> for (c in 0..cursorCol.coerceAtMost(cols - 1)) eraseCell(cursorRow, c)
            else -> for (c in 0 until cols) eraseCell(cursorRow, c)
        }
    }

    private fun insertChars(n: Int) {
        val row = grid[cursorRow]
        for (c in cols - 1 downTo cursorCol + n) row[c].copyFrom(row[c - n])
        for (c in cursorCol until minOf(cols, cursorCol + n)) row[c].reset(curBg)
    }

    private fun deleteChars(n: Int) {
        val row = grid[cursorRow]
        for (c in cursorCol until cols - n) row[c].copyFrom(row[c + n])
        for (c in maxOf(cursorCol, cols - n) until cols) row[c].reset(curBg)
    }

    private fun setModes(tokens: List<String>, on: Boolean, privateMode: Boolean) {
        if (!privateMode) return
        for (t in tokens) {
            when (t.toIntOrNull()) {
                25 -> cursorVisible = on
                7 -> autowrap = on
                1000, 1002, 1003 -> {
                    val bit = 1 shl (t.toInt() - 1000)
                    mouseModes = if (on) mouseModes or bit else mouseModes and bit.inv()
                    mouseReporting = mouseModes != 0
                }
                1006 -> sgrMouse = on
                47, 1047, 1049 -> {
                    if (altScreen != on) {
                        altScreen = on
                        grid = Array(rows) { blankRow(cols) }
                        cursorRow = 0; cursorCol = 0; wrapNext = false
                        if (!on) { scrollTop = 0; scrollBottom = rows - 1 }
                    }
                }
            }
        }
    }

    /** Escape sequence for one mouse wheel notch at a 1-based cell, or "" if the app did not ask for mouse input. */
    fun wheel(up: Boolean, col: Int, row: Int): String {
        if (!mouseReporting) return ""
        val button = if (up) 64 else 65
        val c = col.coerceIn(1, cols)
        val r = row.coerceIn(1, rows)
        return if (sgrMouse) "\u001b[<$button;$c;${r}M"
        else "\u001b[M" + (button + 32).toChar() + (c.coerceAtMost(223) + 32).toChar() + (r.coerceAtMost(223) + 32).toChar()
    }

    private fun sgr(tokens: List<String>) {
        var i = 0
        while (i < tokens.size) {
            val raw = tokens[i]
            val sub = raw.split(':')
            val code = sub[0].toIntOrNull() ?: 0
            when (code) {
                0 -> { curFg = -1; curBg = -1; curAttr = 0 }
                1 -> curAttr = curAttr or A_BOLD
                2 -> curAttr = curAttr or A_DIM
                3 -> curAttr = curAttr or A_ITALIC
                4 -> curAttr = curAttr or A_UNDERLINE
                7 -> curAttr = curAttr or A_INVERSE
                9 -> curAttr = curAttr or A_STRIKE
                22 -> curAttr = curAttr and (A_BOLD or A_DIM).inv()
                23 -> curAttr = curAttr and A_ITALIC.inv()
                24 -> curAttr = curAttr and A_UNDERLINE.inv()
                27 -> curAttr = curAttr and A_INVERSE.inv()
                29 -> curAttr = curAttr and A_STRIKE.inv()
                in 30..37 -> curFg = TerminalPalette.base[code - 30]
                in 90..97 -> curFg = TerminalPalette.base[code - 90 + 8]
                39 -> curFg = -1
                in 40..47 -> curBg = TerminalPalette.base[code - 40]
                in 100..107 -> curBg = TerminalPalette.base[code - 100 + 8]
                49 -> curBg = -1
                38, 48 -> {
                    val isFg = code == 38
                    if (sub.size >= 2) {
                        when (sub[1].toIntOrNull()) {
                            5 -> setColor(isFg, TerminalPalette.color256(sub.getOrNull(2)?.toIntOrNull() ?: 0))
                            2 -> {
                                val rgb = if (sub.size >= 6) rgbOf(sub[3], sub[4], sub[5])
                                else rgbOf(sub.getOrNull(2), sub.getOrNull(3), sub.getOrNull(4))
                                setColor(isFg, rgb)
                            }
                        }
                    } else {
                        val mode = tokens.getOrNull(i + 1)?.toIntOrNull() ?: 0
                        if (mode == 5) {
                            setColor(isFg, TerminalPalette.color256(tokens.getOrNull(i + 2)?.toIntOrNull() ?: 0)); i += 2
                        } else if (mode == 2) {
                            setColor(isFg, rgbOf(tokens.getOrNull(i + 2), tokens.getOrNull(i + 3), tokens.getOrNull(i + 4))); i += 4
                        }
                    }
                }
            }
            i++
        }
    }

    private fun rgbOf(r: String?, g: String?, b: String?): Int {
        fun p(s: String?) = (s?.substringBefore(':')?.toIntOrNull() ?: 0).coerceIn(0, 255)
        return (p(r) shl 16) or (p(g) shl 8) or p(b)
    }

    private fun setColor(fg: Boolean, rgb: Int) {
        if (fg) curFg = rgb else curBg = rgb
    }

    companion object {
        const val A_BOLD = 1
        const val A_ITALIC = 2
        const val A_UNDERLINE = 4
        const val A_INVERSE = 8
        const val A_DIM = 16
        const val A_STRIKE = 32
        const val A_CONT = 64

        private const val S_GROUND = 0
        private const val S_ESC = 1
        private const val S_CSI = 2
        private const val S_OSC = 3
        private const val S_OSC_ESC = 4
        private const val S_STR = 5
        private const val S_STR_ESC = 6
        private const val S_SKIP_ONE = 7
    }
}
