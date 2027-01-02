package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import android.util.Base64

/**
 * Minimal pure-Kotlin interpreter for FlixCloud's ~380-byte `w_payload` WASM module.
 * Executes `_s(seed)` + `_r(frag1, frag2, frag3, out, len)` and extracts the 32-byte
 * playlist XOR key from `_c()` locally in <1ms — zero external API calls.
 */
object FlixWasm {

    private data class Insn(val op: Int, val arg: Int = 0, val arg2: Int = 0, val target: Int = -1)

    class Instance(wasmBytes: ByteArray) {
        private val rBody: List<Insn>
        private val rLocals: Int
        val playlistKey: ByteArray

        init {
            var p = 8 // skip magic + version
            var func1Bytes = ByteArray(0)
            var data64 = ByteArray(0)

            while (p < wasmBytes.size) {
                val secId = wasmBytes[p++].toInt() and 0xFF
                val (sz, np) = readUleb(wasmBytes, p)
                p = np
                val end = p + sz
                when (secId) {
                    10 -> { // code section: func 0 = _s, func 1 = _r, func 2 = _c
                        val (cnt, p2) = readUleb(wasmBytes, p)
                        var cp = p2
                        for (fi in 0 until cnt) {
                            val (fsz, p3) = readUleb(wasmBytes, cp)
                            val fend = p3 + fsz
                            val (lc, p4) = readUleb(wasmBytes, p3)
                            var lp = p4
                            for (i in 0 until lc) {
                                val (_, p5) = readUleb(wasmBytes, lp)
                                lp = p5 + 1 // valtype
                            }
                            if (fi == 1) {
                                func1Bytes = wasmBytes.copyOfRange(lp, fend)
                            }
                            cp = fend
                        }
                    }

                    11 -> { // data section: single 64B blob at offset 2000 for _c()
                        val (cnt, p2) = readUleb(wasmBytes, p)
                        var dp = p2
                        if (cnt > 0) {
                            val (_, p3) = readUleb(wasmBytes, dp) // flags
                            dp = p3
                            if (dp < end && (wasmBytes[dp].toInt() and 0xFF) == 0x41) {
                                dp++
                                val (_, p4) = readSleb(wasmBytes, dp)
                                dp = p4
                            }
                            if (dp < end && (wasmBytes[dp].toInt() and 0xFF) == 0x0B) dp++
                            val (dlen, p5) = readUleb(wasmBytes, dp)
                            dp = p5
                            data64 = wasmBytes.copyOfRange(dp, (dp + dlen).coerceAtMost(end))
                        }
                    }
                }
                p = end
            }

            rBody = parseInsns(func1Bytes)
            rLocals = (rBody.maxOfOrNull { if (it.op == 0x20 || it.op == 0x21) it.arg else 0 } ?: 7) + 1
            playlistKey = if (data64.size >= 64) {
                ByteArray(32) { i -> ((data64[i].toInt() xor data64[32 + i].toInt()) and 0xFF).toByte() }
            } else {
                ByteArray(32)
            }
        }

        fun runR(frag1: ByteArray, frag2: ByteArray, frag3: ByteArray, seed: Int): ByteArray {
            val len = frag1.size
            val mem = ByteArray((1000 + len * 4 + 64).coerceAtLeast(4096))
            val h = 1000
            val lOff = h + len
            val cOff = lOff + len
            val tOff = cOff + len
            System.arraycopy(frag1, 0, mem, h, len)
            System.arraycopy(frag2, 0, mem, lOff, frag2.size.coerceAtMost(len))
            System.arraycopy(frag3, 0, mem, cOff, frag3.size.coerceAtMost(len))

            val locals = IntArray(rLocals.coerceAtLeast(8))
            locals[0] = h
            locals[1] = lOff
            locals[2] = cOff
            locals[3] = tOff
            locals[4] = len

            val stack = IntArray(64)
            var sp = 0
            val frames = ArrayList<Pair<Int, Int>>(8) // (op, targetIp)
            var ip = 0

            while (ip < rBody.size) {
                val insn = rBody[ip]
                when (insn.op) {
                    0x02 -> frames.add(0x02 to insn.target)

                    // block -> break jumps to end+1
                    0x03 -> frames.add(0x03 to ip + 1)

                    // loop -> break jumps to loop start
                    0x0B -> if (frames.isNotEmpty()) frames.removeAt(frames.lastIndex)

                    0x0C -> { // br depth
                        val idx = frames.lastIndex - insn.arg
                        if (idx < 0) return mem.copyOfRange(tOff, tOff + len)
                        val (_, tgt) = frames[idx]
                        while (frames.size > idx + 1) frames.removeAt(frames.lastIndex)
                        if (frames[idx].first == 0x02) frames.removeAt(idx)
                        ip = tgt
                        continue
                    }

                    0x0D -> { // br_if depth
                        val cond = stack[--sp]
                        if (cond != 0) {
                            val idx = frames.lastIndex - insn.arg
                            if (idx < 0) return mem.copyOfRange(tOff, tOff + len)
                            val (_, tgt) = frames[idx]
                            while (frames.size > idx + 1) frames.removeAt(frames.lastIndex)
                            if (frames[idx].first == 0x02) frames.removeAt(idx)
                            ip = tgt
                            continue
                        }
                    }

                    0x20 -> stack[sp++] = locals[insn.arg]

                    // local.get
                    0x21 -> locals[insn.arg] = stack[--sp]

                    // local.set
                    0x23 -> stack[sp++] = seed

                    // global.get 0
                    0x2D -> { // i32.load8_u
                        val addr = stack[--sp] + insn.arg2
                        stack[sp++] = mem[addr].toInt() and 0xFF
                    }

                    0x3A -> { // i32.store8
                        val v = stack[--sp]
                        val addr = stack[--sp] + insn.arg2
                        mem[addr] = v.toByte()
                    }

                    0x41 -> stack[sp++] = insn.arg

                    // i32.const
                    0x4F -> { // i32.ge_u
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = if (a.toUInt() >= b.toUInt()) 1 else 0
                    }

                    0x6A -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a + b
                    }

                    0x6B -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a - b
                    }

                    0x6C -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a * b
                    }

                    0x71 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a and b
                    }

                    0x72 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a or b
                    }

                    0x73 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a xor b
                    }

                    0x74 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a shl b
                    }

                    0x76 -> {
                        val b = stack[--sp]
                        val a = stack[--sp]
                        stack[sp++] = a ushr b
                    }
                }
                ip++
            }
            return mem.copyOfRange(tOff, tOff + len)
        }

        private fun parseInsns(b: ByteArray): List<Insn> {
            val out = ArrayList<Insn>(96)
            val blockStack = ArrayList<Int>()
            var p = 0
            while (p < b.size) {
                val op = b[p++].toInt() and 0xFF
                when (op) {
                    0x02, 0x03, 0x04 -> {
                        p++ // blocktype (0x40)
                        blockStack.add(out.size)
                        out.add(Insn(op))
                    }

                    0x0B -> {
                        val idx = out.size
                        out.add(Insn(op))
                        if (blockStack.isNotEmpty()) {
                            val startIdx = blockStack.removeAt(blockStack.lastIndex)
                            val start = out[startIdx]
                            if (start.op == 0x02) {
                                out[startIdx] = start.copy(target = idx + 1)
                            }
                        }
                    }

                    0x0C, 0x0D, 0x20, 0x21, 0x23, 0x24 -> {
                        val (v, np) = readUleb(b, p)
                        p = np
                        out.add(Insn(op, v))
                    }

                    0x2D, 0x3A -> {
                        val (al, p1) = readUleb(b, p)
                        val (off, p2) = readUleb(b, p1)
                        p = p2
                        out.add(Insn(op, al, off))
                    }

                    0x41 -> {
                        val (v, np) = readSleb(b, p)
                        p = np
                        out.add(Insn(op, v))
                    }

                    else -> out.add(Insn(op))
                }
            }
            return out
        }
    }

    fun decryptPlaylist(base64Body: String, key: ByteArray): String {
        val clean = base64Body.trim()
        if (clean.startsWith("#EXTM3U")) return clean
        val raw = Base64.decode(clean, Base64.DEFAULT)
        val out = ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.size].toInt()).toByte() }
        return String(out, Charsets.UTF_8)
    }

    private fun readUleb(b: ByteArray, start: Int): Pair<Int, Int> {
        var valOut = 0
        var shift = 0
        var p = start
        while (true) {
            val x = b[p++].toInt() and 0xFF
            valOut = valOut or ((x and 0x7F) shl shift)
            if ((x and 0x80) == 0) return valOut to p
            shift += 7
        }
    }

    private fun readSleb(b: ByteArray, start: Int): Pair<Int, Int> {
        var valOut = 0
        var shift = 0
        var p = start
        while (true) {
            val x = b[p++].toInt() and 0xFF
            valOut = valOut or ((x and 0x7F) shl shift)
            shift += 7
            if ((x and 0x80) == 0) {
                if (shift < 32 && (x and 0x40) != 0) {
                    valOut = valOut or (-1 shl shift)
                }
                return valOut to p
            }
        }
    }
}
