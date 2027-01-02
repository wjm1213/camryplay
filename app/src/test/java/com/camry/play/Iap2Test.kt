package com.camry.play

import com.camry.play.carplay.Iap2Link
import com.camry.play.carplay.Iap2Reader
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Iap2Writer
import com.camry.play.carplay.Mfi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

/** iAP2：对着另外算好的字节样例测，手机那一头在测试里另写了一份最简单的。 */
class Iap2Test {
    private fun hex(s: String): ByteArray {
        val t = s.filter { !it.isWhitespace() }
        return ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun ByteArray.hex() = joinToString(" ") { "%02X".format(it) }

    private val marker = hex("FF 55 02 00 EE 10")
    private val syn = hex("FF 5A 00 1D 80 63 00 00 A7 01 04 FF FF 0F A0 01 F4 04 03 0A 00 02 0B 02 01 0C 01 02 29")
    private val synAck = hex("FF 5A 00 1D C0 90 63 00 D7 01 04 FF FF 0F A0 01 F4 04 03 0A 00 02 0B 02 01 0C 01 02 29")

    /** 测试里的手机：按包格式自己拼包，和被测的代码无关。 */
    private fun pkt(ctrl: Int, seq: Int, ack: Int, session: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = if (payload.isEmpty()) 9 else 10 + payload.size
        val b = ByteArray(len)
        b[0] = 0xFF.toByte(); b[1] = 0x5A; b[2] = (len shr 8).toByte(); b[3] = len.toByte()
        b[4] = ctrl.toByte(); b[5] = seq.toByte(); b[6] = ack.toByte(); b[7] = session.toByte()
        b[8] = (-b.take(8).sum()).toByte()
        if (payload.isNotEmpty()) {
            payload.copyInto(b, 9)
            b[len - 1] = (-payload.sum()).toByte()
        }
        return b
    }

    private fun msg(id: Int, params: String = ""): ByteArray {
        val p = hex(params)
        val n = 6 + p.size
        return byteArrayOf(0x40, 0x40, (n shr 8).toByte(), n.toByte(), (id shr 8).toByte(), id.toByte()) + p
    }

    private class Wire : Iap2Link.Host {
        val out = ArrayList<ByteArray>()
        val data = ArrayList<Pair<Int, ByteArray>>()
        var up = 0
        var dead: String? = null
        override fun write(buf: ByteArray, len: Int) { out.add(buf.copyOf(len)) }
        override fun onLinkUp() { up++ }
        override fun onData(session: Int, buf: ByteArray, off: Int, len: Int) { data.add(session to buf.copyOfRange(off, off + len)) }
        override fun onLinkDead(reason: String) { dead = reason }
        fun take(): List<ByteArray> = ArrayList(out).also { out.clear() }
    }

    private fun upLink(w: Wire, synAckBytes: ByteArray = synAck): Iap2Link {
        val l = Iap2Link(w, false)
        l.start(0)
        l.onBytes(marker, 0, 6, 10)
        l.onBytes(synAckBytes, 0, synAckBytes.size, 20)
        w.take()
        return l
    }

    @Test
    fun bluetoothSyncFollowsTheDocumentedBytes() {
        val w = Wire()
        val l = Iap2Link(w, false)
        l.start(0)
        assertEquals(marker.hex(), w.take().single().hex())
        assertEquals(1000L, l.nextDeadline())
        l.tick(1000)                                         // 手机还没回：一秒后再发标记
        assertEquals(marker.hex(), w.take().single().hex())
        l.onBytes(marker, 0, 3, 1100)                        // 标记分两次到
        assertTrue(w.out.isEmpty())
        l.onBytes(marker, 3, 3, 1101)
        assertEquals(syn.hex(), w.take().single().hex())
        l.tick(1601)                                         // 半秒没回：重发同步包
        assertEquals(syn.hex(), w.take().single().hex())
        l.onBytes(synAck, 0, synAck.size, 1700)
        assertEquals("FF 5A 00 09 40 63 90 00 6B", w.take().single().hex())
        assertEquals(1, w.up)
        assertTrue(l.up)
        // 手机没看到确认会重发同一个同步包：每次都再确认，但不重新算一次「通了」
        l.onBytes(synAck, 0, synAck.size, 2700)
        assertEquals("FF 5A 00 09 40 63 90 00 6B", w.take().single().hex())
        assertEquals(1, w.up)
        assertEquals(Long.MAX_VALUE, l.nextDeadline())

        // 手机发开始识别；数据到了以后再来的同步包就不理了
        val start = hex("FF 5A 00 10 40 91 63 0A 59 40 40 00 06 1D 00 5D")
        l.onBytes(start, 0, start.size, 3000)
        assertEquals(10, w.data.single().first)
        assertEquals("40 40 00 06 1D 00", w.data.single().second.hex())
        l.onBytes(synAck, 0, synAck.size, 3001)
        assertTrue(w.out.isEmpty())
        // 500 毫秒内没有数据要回，就单独发一个确认
        assertEquals(3500L, l.nextDeadline())
        l.tick(3500)
        assertEquals("FF 5A 00 09 40 63 91 00 6A", w.take().single().hex())
        assertNull(w.dead)
    }

    @Test
    fun tunnelSyncIsZeroAckAndNeedsNoMarker() {
        val w = Wire()
        val l = Iap2Link(w, true)
        l.start(0)
        val out = w.take()
        assertEquals(marker.hex(), out[0].hex())
        assertEquals("FF 5A 00 1D 80 63 00 00 A7 01 04 FF FF 00 00 00 00 00 00 0A 00 02 0B 02 01 0C 01 02 D4", out[1].hex())
        // 手机的标记当杂音跳过；它回的参数也是全 0
        val phoneSyn = pkt(0xC0, 7, 99, 0, hex("01 04 FF FF 00 00 00 00 00 00 0A 00 02"))
        l.onBytes(marker + phoneSyn, 0, 6 + phoneSyn.size, 5)
        assertEquals(1, w.up)
        w.take()
        // 发 6 包：不等确认，不占窗口，也不留着重发
        for (i in 0 until 6) l.send(10, byteArrayOf(i.toByte()), 0, 1, 10)
        assertEquals(6, w.take().size)
        assertEquals(Long.MAX_VALUE, l.nextDeadline())
        // 收数据不回确认
        val d = pkt(0x40, 8, 105, 10, msg(0x1D00))
        l.onBytes(d, 0, d.size, 20)
        assertEquals(1, w.data.size)
        assertTrue(w.out.isEmpty())
        assertEquals(Long.MAX_VALUE, l.nextDeadline())
    }

    @Test
    fun framesSurviveAnySplitNoiseAndBadChecksums() {
        val w = Wire()
        val l = upLink(w)
        val a = pkt(0x40, 145, 99, 10, msg(0x1D00))
        val b = pkt(0x40, 146, 99, 10, msg(0xAA00))
        val broken = pkt(0x40, 147, 99, 10, msg(0x5702)).also { it[12] = (it[12] + 1).toByte() }   // 数据校验不对
        val c = pkt(0x40, 147, 99, 10, msg(0x5702))
        val badHeader = pkt(0x40, 148, 99, 10, msg(0x4300)).also { it[8] = (it[8] + 1).toByte() }
        val stream = hex("00 FF FF 12") + a + hex("FF 5A") + b + broken + c + badHeader
        for (x in stream) l.onBytes(byteArrayOf(x), 0, 1, 100)            // 一个字节一个字节喂
        assertEquals(listOf("1D 00", "AA 00", "57 02"), w.data.map { it.second.hex().takeLast(5) })
        assertNull(w.dead)
        // 重复的包不再交上去，但要马上告诉手机收到哪了
        w.take()
        l.onBytes(a, 0, a.size, 200)
        assertEquals(3, w.data.size)
        assertEquals("FF 5A 00 09 40 63 93 00 68", w.take().single().hex())
        // 跳号的也一样
        val skip = pkt(0x40, 150, 99, 10, msg(0x4300))
        l.onBytes(skip, 0, skip.size, 201)
        assertEquals(3, w.data.size)
        assertEquals(1, w.take().size)
    }

    @Test
    fun windowRetransmitAndGiveUp() {
        val w = Wire()
        val l = upLink(w)
        for (i in 0 until 6) l.send(10, byteArrayOf(i.toByte()), 0, 1, 1000)
        val first = w.take()
        assertEquals(4, first.size)                                   // 窗口是 4，剩下两包等着
        assertEquals("FF 5A 00 0B 40 64 90 0A", first[0].hex().take(23))
        assertEquals(0x67, first[3][5].toInt())
        // 手机确认到 101：放出后面两包
        val ack = pkt(0x40, 144, 101, 0)
        l.onBytes(ack, 0, ack.size, 1100)
        assertEquals(listOf(0x68, 0x69), w.take().map { it[5].toInt() })
        // 没确认的（102、103）4 秒后原样重发
        assertEquals(5000L, l.nextDeadline())
        l.tick(5000)
        assertEquals(listOf(0x66, 0x67), w.take().map { it[5].toInt() })
        l.tick(5100)
        assertEquals(listOf(0x68, 0x69), w.take().map { it[5].toInt() })
        // 手机点名要 104
        val eak = pkt(0x20, 144, 101, 0, byteArrayOf(0x68))
        l.onBytes(eak, 0, eak.size, 5200)
        assertEquals(listOf(0x68), w.take().map { it[5].toInt() })
        // 一直不确认：重发够 4 次以后认定链路断了
        var t = 5200L
        while (w.dead == null && t < 60_000) {
            t = l.nextDeadline()
            l.tick(t)
        }
        assertEquals("手机不确认收到的数据", w.dead)
        assertFalse(l.up)
    }

    @Test
    fun longMessagesAreSplitToThePhonesPacketSize() {
        val w = Wire()
        // 手机说一包最长 40 字节：每包能带 30 字节数据
        val small = pkt(0xC0, 144, 99, 0, hex("01 04 00 28 0F A0 01 F4 04 03 0A 00 02"))
        val l = upLink(w, small)
        val body = ByteArray(75) { it.toByte() }
        l.send(10, body, 0, body.size, 100)
        val out = w.take()
        assertEquals(listOf(40, 40, 25), out.map { it.size })
        val joined = ByteArrayOutputStream()
        for (p in out) joined.write(p, 9, p.size - 10)
        assertArrayEquals(body, joined.toByteArray())
        // 参数不能用的同步包：链路直接判死
        val w2 = Wire()
        upLink(w2, pkt(0xC0, 144, 99, 0, hex("01 04 00 0A 0F A0 01 F4 04 03 0A 00 02")))
        assertEquals("手机给的链路参数不能用", w2.dead)
    }

    @Test
    fun gibberishNeverThrows() {
        val rnd = Random(7)
        for (round in 0 until 300) {
            val w = Wire()
            val l = if (round % 2 == 0) upLink(w) else Iap2Link(w, round % 3 == 0).also { it.start(0) }
            for (i in 0 until 20) {
                val b = ByteArray(rnd.nextInt(200))
                rnd.nextBytes(b)
                if (rnd.nextBoolean() && b.size > 12) { b[0] = 0xFF.toByte(); b[1] = 0x5A; b[2] = 0; b[3] = (9 + rnd.nextInt(30)).toByte(); b[8] = (-b.take(8).sum()).toByte() }
                l.onBytes(b, 0, b.size, i.toLong())
                l.tick(i.toLong())
            }
        }
    }

    // ---------------------------------------------------------------- 消息

    @Test
    fun writerMatchesReferenceVectors() {
        val w = Iap2Writer(8)
        // 热点信息
        assertEquals(
            hex("40 40 00 28 57 03 00 0A 00 01 43 61 6D 72 79 00 00 0E 00 02 73 65 63 72 65 74 31 32 33 00 00 05 00 03 03 00 05 00 04 24").hex(),
            w.begin(0x5703).str(1, "Camry").str(2, "secret123").u8(3, 3).u8(4, 36).finish().hex(),
        )
        // 订阅导航
        assertEquals("40 40 00 14 52 00 00 06 00 00 00 2A 00 04 00 01 00 04 00 02", w.begin(0x5200).u16(0, 42).flag(1).flag(2).finish().hex())
        // 读回去
        val bytes = w.begin(0x4301).group(1).str(0, "热点").u8(2, 149).end().u32(2, 49152).u16s(6, intArrayOf(0xAA01, 0x5703), 2).finish()
        val r = Iap2Reader().reset(bytes, 6, bytes.size)
        val g = Iap2Reader()
        assertTrue(r.next()); assertEquals(1, r.id)
        r.enter(g)
        assertTrue(g.next()); assertEquals("热点", g.str())
        assertTrue(g.next()); assertEquals(149, g.u8())
        assertFalse(g.next())
        assertTrue(r.next()); assertEquals(49152L, r.u32())
        assertTrue(r.next()); assertEquals(2, r.count16); assertEquals(0x5703, r.u16At(1))
        assertFalse(r.next())
        // 长度写坏的参数：当作读完，不越界
        val bad = hex("00 09 00 01 41")
        assertFalse(Iap2Reader().reset(bad, 0, bad.size).next())
        val short = hex("00 04 00 03")
        val rs = Iap2Reader().reset(short, 0, short.size)
        assertTrue(rs.next()); assertEquals(0, rs.u8()); assertEquals("", rs.str())
    }

    // ---------------------------------------------------------------- 整个流程

    private class Phone(tunnel: Boolean = false, val test: Iap2Test, certificate: ByteArray? = ByteArray(700) { it.toByte() }, usb: Int = -1) : Iap2Session.Io, Iap2Session.Auth {
        val cfg = Iap2Session.Config(
            "Toyota", "819B", "Toyota", "0001", "1.0", "1.0", test.hex("AA BB CC DD EE FF"),
            "CamryPlay", "secret123", 149, "192.168.50.1", 7000, "AA:BB:CC:DD:EE:FF", "aabbcc", tunnel, usb, "fe80::1",
        )
        val cert = certificate
        val s = Iap2Session(cfg, this, this)
        val raw = ArrayList<ByteArray>()
        val stages = ArrayList<Int>()
        val logs = ArrayList<String>()
        var closed: String? = null
        var tracks = 0
        var routes = 0
        var challenge: ByteArray? = null
        var seq = 144
        var now = 100L

        var ours = 99   // 车机最近发出的包号：手机每次说话都顺带确认到这里

        override fun write(buf: ByteArray, len: Int) {
            raw.add(buf.copyOf(len))
            if (len >= 9 && buf[1] == 0x5A.toByte()) ours = buf[5].toInt() and 0xff
        }
        override fun onStage(stage: Int) { stages.add(stage) }
        override fun onTrack(s: Iap2Session) { tracks++ }
        override fun onRoute(s: Iap2Session) { routes++ }
        val calls = ArrayList<Int>()
        override fun onCall(s: Iap2Session) { calls.add(s.call) }
        val artworks = ArrayList<Pair<Int, ByteArray>>()
        override fun onArtwork(id: Int, data: ByteArray) { artworks.add(id to data) }
        override fun onClosed(reason: String) { closed = reason }
        override fun log(msg: String) { logs.add(msg) }
        override val protocol = 3
        override fun certificate() = cert
        override fun sign(challenge: ByteArray): ByteArray? { this.challenge = challenge; return ByteArray(64) { 0x5A } }

        fun sync() {
            s.start(0)
            s.onBytes(test.marker, 0, 6, 10)
            s.onBytes(test.synAck, 0, test.synAck.size, 20)
            raw.clear()
        }

        /** 手机发一条消息；返回车机因此发出的控制消息（把链路包拆开、拼好）。 */
        fun say(id: Int, params: String = ""): List<ByteArray> {
            val p = test.pkt(0x40, ++seq, ours, 10, test.msg(id, params))
            s.onBytes(p, 0, p.size, ++now)
            return heard()
        }

        fun heard(): List<ByteArray> {
            val all = ByteArrayOutputStream()
            for (p in raw) if (p.size > 9 && p[7].toInt() == 10) all.write(p, 9, p.size - 10)
            raw.clear()
            val b = all.toByteArray()
            val out = ArrayList<ByteArray>()
            var i = 0
            while (i < b.size) {
                val n = (b[i + 2].toInt() and 0xff shl 8) or (b[i + 3].toInt() and 0xff)
                out.add(b.copyOfRange(i, i + n))
                i += n
            }
            return out
        }
    }

    @Test
    fun bootstrapFromIdentificationToStartSession() {
        val p = Phone(test = this)
        p.sync()
        assertEquals(listOf(Iap2Session.LINK), p.stages)

        // 识别信息：336 字节，逐字节对
        val expected = hex(
            """40 40 01 50 1D 01
            00 0B 00 00 54 6F 79 6F 74 61 00  00 09 00 01 38 31 39 42 00  00 0B 00 02 54 6F 79 6F 74 61 00
            00 09 00 03 30 30 30 31 00  00 08 00 04 31 2E 30 00  00 08 00 05 31 2E 30 00
            00 20 00 06 AA 01 AA 03 50 00 50 02 52 00 52 03 AE 00 AE 02 41 57 41 59 41 54 41 56 43 01 57 03
            00 26 00 07 AA 00 AA 02 AA 04 AA 05 EA 00 EA 01 50 01 52 01 52 02 52 04 AE 01 41 58 41 55 43 00 4E 0D 4E 0E 57 02
            00 05 00 08 00  00 06 00 09 00 14
            00 21 00 0A 00 05 00 00 01 00 13 00 01 63 6F 6D 2E 63 61 6D 72 79 2E 70 6C 61 79 00 00 05 00 02 00
            00 07 00 0C 65 6E 00  00 07 00 0D 65 6E 00
            00 2E 00 11 00 06 00 00 00 00 00 09 00 01 62 6C 75 65 00 00 04 00 02 00 0A 00 03 AA BB CC DD EE FF 00 09 00 04 62 6C 75 65 00 00 04 00 05
            00 2A 00 18 00 06 00 00 00 01 00 0E 00 01 43 61 6D 72 79 50 6C 61 79 00 00 04 00 02 00 06 00 03 00 01 00 04 00 04 00 04 00 05
            00 3A 00 1E 00 06 00 00 00 2A 00 12 00 01 52 6F 75 74 65 47 75 69 64 61 6E 63 65 00 00 06 00 02 00 40
                        00 06 00 04 00 40 00 06 00 06 00 08 00 06 00 07 00 40 00 06 00 08 00 08""",
        )
        assertEquals(336, expected.size)
        val start = pkt(0x40, 145, 99, 10, msg(0x1D00))
        p.seq = 145
        p.s.onBytes(start, 0, start.size, 200)
        // 整包也和样例一致：包头 seq 100、ack 145，数据校验 5B
        val whole = p.raw.single()
        assertEquals("FF 5A 01 5A 40 64 91 0A 0D", whole.copyOf(9).hex())
        assertEquals(0x5B, whole.last().toInt() and 0xff)
        assertEquals(expected.hex(), p.heard().single().hex())

        assertTrue(p.say(0x1D02).isEmpty())

        // 鉴权：证书原样发出去，质询原样交给芯片，签名原样发回去
        val cert = p.say(0xAA00).single()
        assertEquals("40 40 02 C6 AA 01 02 C0 00 00", cert.copyOf(10).hex())
        assertArrayEquals(p.cert, cert.copyOfRange(10, cert.size))
        val challenge = ByteArray(32) { (it + 1).toByte() }
        val answer = p.say(0xAA02, "00 24 00 00" + challenge.joinToString("") { "%02X".format(it) }).single()
        assertArrayEquals(challenge, p.challenge)
        assertEquals("40 40 00 4A AA 03 00 44 00 00 5A", answer.copyOf(11).hex())

        // 鉴权通过。蓝牙这条通道上什么都不订阅
        assertTrue(p.say(0xAA05).isEmpty())
        assertEquals(listOf(Iap2Session.LINK, Iap2Session.AUTHENTICATED), p.stages)

        // 手机要热点信息
        val wifi = "40 40 00 2C 57 03 00 0E 00 01 43 61 6D 72 79 50 6C 61 79 00 00 0E 00 02 73 65 63 72 65 74 31 32 33 00 00 05 00 03 02 00 05 00 04 95"
        assertEquals(wifi, p.say(0x5702).single().hex())

        // 手机说可以无线 CarPlay：告诉它投屏入口
        val begin = p.say(0x4300, "00 14 00 01 00 05 00 00 01 00 0B 00 01 69 50 68 6F 6E 65 00").single()
        assertEquals(
            hex(
                """40 40 00 76 43 01
                00 3B 00 01 00 0E 00 00 43 61 6D 72 79 50 6C 61 79 00 00 0E 00 01 73 65 63 72 65 74 31 32 33 00 00 05 00 02 95
                            00 11 00 03 31 39 32 2E 31 36 38 2E 35 30 2E 31 00 00 05 00 04 02
                00 08 00 02 00 00 1B 58
                00 16 00 03 41 41 3A 42 42 3A 43 43 3A 44 44 3A 45 45 3A 46 46 00
                00 0B 00 04 61 61 62 62 63 63 00
                00 0C 00 05 39 35 30 2E 37 2E 31 00""",
            ).hex(),
            begin.hex(),
        )
        assertEquals(listOf(Iap2Session.LINK, Iap2Session.AUTHENTICATED, Iap2Session.STARTED), p.stages)

        // 手机报传输标识：热点信息要再发一次
        assertTrue(p.say(0x4E0D, "00 05 00 00 01").isEmpty())
        assertEquals("手机报告无线 CarPlay 可用", p.logs.last())
        assertEquals(wifi, p.say(0x4E0E, "00 16 00 00 31 31 3A 32 32 3A 33 33 3A 34 34 3A 35 35 3A 36 36 00").single().hex())

        // 手机反复要也不会没完没了地发
        var more = 0
        for (i in 0 until 20) more += p.say(0x5702).size + p.say(0x4300).size
        assertEquals(6 + 2, more)
        assertEquals(3, p.stages.size)
        assertNull(p.closed)
    }

    /** 曲目和导航只在投屏隧道里订阅。 */
    @Test
    fun subscribesOnlyInTheTunnel() {
        val p = Phone(tunnel = true, test = this)
        p.s.start(0)
        val syn = pkt(0xC0, 144, 99, 0, hex("01 04 FF FF 00 00 00 00 00 00 0A 00 02"))
        p.s.onBytes(syn, 0, syn.size, 20)
        p.raw.clear()
        assertEquals(
            listOf(
                "40 40 00 2A 50 00 00 18 00 00 00 04 00 01 00 04 00 04 00 04 00 06 00 04 00 0C 00 04 00 1A 00 0C 00 01 00 04 00 00 00 04 00 01",
                "40 40 00 14 52 00 00 06 00 00 00 2A 00 04 00 01 00 04 00 02",
                "40 40 00 1E 41 54 00 04 00 00 00 04 00 01 00 04 00 02 00 04 00 03 00 04 00 04 00 04 00 0B",
            ),
            p.say(0xAA05).map { it.hex() },
        )
    }

    /** 热点还没起来：握手、鉴权照做，热点信息和投屏入口压着；起来了各补一条，次序不变。 */
    @Test
    fun keepsTheHotspotToItselfUntilItIsUp() {
        val p = Phone(test = this)
        p.s.hotspot(false, 0)
        p.sync()
        assertEquals(1, p.say(0x1D00).size)
        assertTrue(p.say(0xAA05).isEmpty())
        assertTrue(p.say(0x5702).isEmpty())
        assertTrue(p.say(0x5702).isEmpty())
        assertTrue(p.say(0x4300).isEmpty())
        assertTrue(p.say(0x4E0E).isEmpty())
        assertEquals(listOf(Iap2Session.LINK, Iap2Session.AUTHENTICATED), p.stages)
        for (b in p.raw) assertFalse(String(b, Charsets.ISO_8859_1).contains("secret123"))

        p.s.hotspot(true, 5000)
        assertEquals(listOf("57 03", "43 01"), p.heard().map { it.copyOfRange(4, 6).hex() })
        assertEquals(Iap2Session.STARTED, p.stages.last())
        p.s.hotspot(true, 5001)
        assertTrue("补过了", p.heard().isEmpty())
        assertEquals(1, p.say(0x5702).size)
        assertNull(p.closed)
    }

    /** 有线的网卡还没好：入口压着，好了补一条，曲目这些还是跟在入口后面订。 */
    @Test
    fun wiredKeepsTheEntranceUntilTheNetworkIsUp() {
        val p = Phone(test = this, usb = 1)
        p.s.hotspot(false, 0)
        p.sync()
        p.say(0x1D00)
        p.say(0xAA05)
        assertTrue(p.say(0x4300).isEmpty())
        assertEquals(listOf(Iap2Session.LINK, Iap2Session.AUTHENTICATED), p.stages)

        p.s.hotspot(true, 5000)
        // 一次最多 4 条在路上，订电量那条等手机确认了才走
        assertEquals(listOf("43 01", "50 00", "52 00", "41 54"), p.heard().map { it.copyOfRange(4, 6).hex() })
        assertEquals(Iap2Session.STARTED, p.stages.last())
        p.s.hotspot(true, 5001)
        assertTrue("补过了", p.heard().isEmpty())
    }

    /** 手机拿了投屏入口没来连：原样再发一次。没发过的不发，关了也不发。 */
    @Test
    fun callsThePhoneAgain() {
        val p = Phone(test = this)
        p.sync()
        p.say(0x1D00)
        p.s.startAgain(1000)
        assertTrue("还没给过入口", p.heard().isEmpty())
        val first = p.say(0x4300).single().hex()
        for (i in 1..3) {
            p.s.startAgain(1000L + i)
            assertEquals(first, p.heard().single().hex())
        }
        assertEquals("进度只报一次", 1, p.stages.count { it == Iap2Session.STARTED })
        p.s.close()
        p.s.startAgain(2000)
        assertTrue(p.heard().isEmpty())
    }

    /** 手机没来要过的，热点起来了也不主动发。 */
    @Test
    fun sendsNothingThePhoneDidNotAskFor() {
        val p = Phone(test = this)
        p.s.hotspot(false, 0)
        p.sync()
        p.say(0x1D00)
        p.s.hotspot(true, 5000)
        assertTrue(p.heard().isEmpty())
        assertEquals(1, p.say(0x4300).size)
    }

    @Test
    fun wiredReportsTheUsbTransportAndItsAddress() {
        val p = Phone(test = this, usb = 1)
        p.sync()
        val id = p.say(0x1D00).single().hex()
        // 报供电的 AE03 顶掉热点的 5703；手机那几条和热点有关的不要
        assertTrue(id.contains("00 20 00 06 AA 01 AA 03 50 00 50 02 52 00 52 03 AE 00 AE 02 41 57 41 59 41 54 41 56 43 01 AE 03"))
        assertTrue(id.contains("AE 01 41 58 41 55 43 00 00 05 00 08 02"))
        // USB 部件：编号 0，能跑 iAP2，网络接口是 1 号，能跑 CarPlay；没有蓝牙和热点那两个
        assertTrue(id.contains("00 2C 00 10 00 06 00 00 00 00 00 15 00 01 55 53 42 48 6F 73 74 54 72 61 6E 73 70 6F 72 74 00 00 04 00 02 00 05 00 03 01 00 04 00 04"))
        assertFalse(id.contains("62 6C 75 65") || id.contains("43 61 6D 72 79 50 6C 61 79"))
        // 过了鉴权先报供电
        assertEquals("40 40 00 11 AE 03 00 06 00 00 01 F4 00 05 00 01 01", p.say(0xAA05).single().hex())
        // 投屏入口里是 IPv6 地址，没有热点名和密码；手机不开隧道，曲目、导航、电话、电量跟在后面订，只订一次
        val all = p.say(0x4300).map { it.hex() }
        assertEquals(listOf("43 01", "50 00", "52 00", "41 54"), all.map { it.substring(12, 17) })
        // 一次最多 4 条在路上，订电量那条等手机确认了才走
        assertEquals(listOf("40 40 00 12 AE 00 00 04 00 04 00 04 00 05 00 04 00 06", "43 01"), p.say(0x4300).map { it.hex() }.mapIndexed { i, m -> if (i == 0) m else m.substring(12, 17) })
        // 电量变了才记；缺一项就用上次的
        p.say(0xAE01, "00 05 00 05 01 00 06 00 06 00 4E")
        assertEquals("手机电量 78%，正在充电", p.logs.last())
        val n = p.logs.size
        p.say(0xAE01, "00 06 00 06 00 4E")
        assertEquals(n, p.logs.size)
        p.say(0xAE01, "00 05 00 05 00")
        assertEquals("手机电量 78%，没在充电", p.logs.last())
        val start = all[0]
        assertTrue(start.startsWith("40 40") && start.contains("43 01 00 10 00 00 00 0C 00 00 66 65 38 30 3A 3A 31 00 00 08 00 02 00 00 1B 58"))
        assertFalse(start.contains("73 65 63 72 65 74"))
        assertNull(p.closed)
    }

    @Test
    fun identificationRejectionIsRetriedOnceWithoutTheUnknownMessages() {
        val p = Phone(test = this)
        p.sync()
        p.say(0x1D00)
        // 手机不认 4301 和 4300（老系统）：去掉重报，不等它再问
        val again = p.say(0x1D03, "00 06 00 06 43 01 00 06 00 07 43 00").single()
        val text = again.hex()
        assertTrue(text.contains("00 1E 00 06 AA 01 AA 03 50 00 50 02 52 00 52 03 AE 00 AE 02 41 57 41 59 41 54 41 56 57 03"))
        assertTrue(text.contains("00 24 00 07 AA 00 AA 02 AA 04 AA 05 EA 00 EA 01 50 01 52 01 52 02 52 04 AE 01 41 58 41 55 4E 0D 4E 0E 57 02"))
        assertTrue(p.logs.last().contains("6:4301") && p.logs.last().contains("7:4300"))
        assertNull(p.closed)
        // 再被拒绝就不试了
        p.say(0x1D03, "00 06 00 06 57 03")
        assertEquals("手机拒绝了识别信息", p.closed)

        // 别的参数被拒绝、或者鉴权消息被点名：没法继续
        val q = Phone(test = this)
        q.sync(); q.say(0x1D00)
        q.say(0x1D03, "00 04 00 1E")
        assertEquals("手机拒绝了识别信息", q.closed)
        assertTrue(q.logs.last().contains("30"))
        val z = Phone(test = this)
        z.sync(); z.say(0x1D00)
        z.say(0x1D03, "00 06 00 06 AA 01")
        assertEquals("手机拒绝了识别信息", z.closed)
    }

    @Test
    fun authenticationFailuresCloseTheSession() {
        val a = Phone(test = this, certificate = null)
        a.sync()
        assertTrue(a.say(0xAA00).isEmpty())
        assertEquals("读不出鉴权芯片的证书", a.closed)
        // 关掉以后再来什么都不理
        assertTrue(a.say(0x5702).isEmpty())

        val b = Phone(test = this)
        b.sync()
        b.say(0xAA02, "00 04 00 00")
        assertEquals("手机发来的鉴权质询不对", b.closed)

        val c = Phone(test = this)
        c.sync()
        c.say(0xAA04)
        assertEquals("手机不认鉴权芯片的签名", c.closed)
    }

    @Test
    fun nowPlayingIsIncremental() {
        val p = Phone(test = this)
        p.sync()
        // 歌名「晴天」、时长 269000 毫秒、专辑「叶惠美」、歌手「周杰伦」；播放中，进度 1500 毫秒
        p.say(
            0x5001,
            "00 33 00 00  00 0B 00 01 E6 99 B4 E5 A4 A9 00  00 08 00 04 00 04 1A C8  00 0E 00 06 E5 8F B6 E6 83 A0 E7 BE 8E 00" +
                "  00 0E 00 0C E5 91 A8 E6 9D B0 E4 BC A6 00" +
                "  00 11 00 01  00 05 00 00 01  00 08 00 01 00 00 05 DC",
        )
        assertEquals("晴天", p.s.title); assertEquals("叶惠美", p.s.album); assertEquals("周杰伦", p.s.artist)
        assertEquals(269000L, p.s.durationMs); assertEquals(1500L, p.s.elapsedMs); assertEquals(1, p.s.playback)
        // 只带进度：别的不变
        p.say(0x5001, "00 0C 00 01 00 08 00 01 00 00 09 C4")
        assertEquals("晴天", p.s.title); assertEquals(2500L, p.s.elapsedMs); assertEquals(1, p.s.playback)
        // 暂停，歌手清空
        p.say(0x5001, "00 09 00 00 00 05 00 0C 00  00 09 00 01 00 05 00 00 02")
        assertEquals("", p.s.artist); assertEquals("晴天", p.s.title); assertEquals(2, p.s.playback)
        assertEquals(3, p.tracks)
        // 两条消息挤在一包里、一条消息拆在两包里
        val two = msg(0x5001, "00 0C 00 01 00 08 00 01 00 00 00 01") + msg(0x5001, "00 0C 00 01 00 08 00 01 00 00 00 02")
        val p1 = pkt(0x40, ++p.seq, 99, 10, two.copyOf(25))
        val p2 = pkt(0x40, ++p.seq, 99, 10, two.copyOfRange(25, two.size))
        p.s.onBytes(p1, 0, p1.size, 900)
        assertEquals(4, p.tracks)
        p.s.onBytes(p2, 0, p2.size, 901)
        assertEquals(5, p.tracks)
        assertEquals(2L, p.s.elapsedMs)
    }

    @Test
    fun callStateFollowsEveryCall() {
        val p = Phone(test = this)
        p.sync()
        fun call(id: String, status: Int) = p.say(0x4155, "00 05 00 02 0$status  00 06 00 04 $id 00")
        // A 响铃、接通中、通话中；状态没变不重复通知
        call("41", 2); call("41", 2); call("41", 3); call("41", 4)
        assertEquals(listOf(Iap2Session.RINGING, Iap2Session.IN_CALL), p.calls)
        // 通话中又来一个 B：算在响；B 挂了回到通话中；A 正在断开就算没有了，之后的已断开不再通知
        p.calls.clear()
        call("42", 2); call("42", 0); call("41", 6); call("41", 0)
        assertEquals(listOf(Iap2Session.RINGING, Iap2Session.IN_CALL, Iap2Session.NO_CALL), p.calls)
        // 不带状态的不动；没见过的电话说断开也不动
        p.say(0x4155, "00 06 00 04 43 00"); call("43", 0)
        assertEquals(3, p.calls.size)
        // 往外拨
        call("44", 1)
        assertEquals(Iap2Session.IN_CALL, p.s.call)
        // 说断开却不说是哪个：全清掉
        p.say(0x4155, "00 05 00 02 00")
        assertEquals(Iap2Session.NO_CALL, p.s.call)
    }

    @Test
    fun routeGuidanceTracksTheCurrentManeuver() {
        val p = Phone(test = this)
        p.sync()
        // 两个动作：0 号右转上「中山路」，1 号环岛第 3 个出口上「人民路」
        p.say(0x5202, "00 06 00 01 00 00  00 05 00 03 02  00 0E 00 04 E4 B8 AD E5 B1 B1 E8 B7 AF 00")
        p.say(0x5202, "00 06 00 01 00 01  00 05 00 03 1E  00 0E 00 04 E4 BA BA E6 B0 91 E8 B7 AF 00")
        assertEquals(0, p.routes)                         // 还没开始导航，不用通知
        // 导航中，当前是 0 号，还有 350 米
        p.say(0x5201, "00 05 00 01 01  00 08 00 0A 00 00 01 5E  00 06 00 0D 00 00  00 09 00 13 4D 61 70 73 00")
        assertTrue(p.s.routeActive)
        assertEquals(2, p.s.maneuver); assertEquals(350, p.s.distance); assertEquals("中山路", p.s.road)
        // 只更新距离
        p.say(0x5201, "00 08 00 0A 00 00 00 78")
        assertEquals(2, p.s.maneuver); assertEquals(120, p.s.distance)
        // 重算路线时当前动作是空的：保持上一个
        p.say(0x5201, "00 05 00 01 05  00 04 00 0D")
        assertTrue(p.s.routeActive); assertEquals(2, p.s.maneuver)
        // 到 1 号：环岛，第 3 个出口
        p.say(0x5201, "00 06 00 0D 00 01  00 08 00 0A 00 00 02 58")
        assertEquals(30, p.s.maneuver); assertEquals("人民路", p.s.road); assertEquals(600, p.s.distance)
        // 当前动作的内容后到：到了就通知
        val before = p.routes
        p.say(0x5201, "00 06 00 0D 00 02")
        assertEquals(-1, p.s.distance)                    // 换了动作，距离没一起来：不沿用上一个的
        p.say(0x5202, "00 06 00 01 00 02  00 05 00 03 0C  00 05 00 04 00")
        assertEquals(12, p.s.maneuver); assertEquals("", p.s.road)
        assertEquals(before + 2, p.routes)
        // 到达：导航结束，状态清掉
        p.say(0x5201, "00 05 00 01 02")
        assertFalse(p.s.routeActive); assertEquals(-1, p.s.maneuver); assertEquals(-1, p.s.distance)
        // 导航软件名字是空的也算结束
        p.say(0x5201, "00 05 00 01 01  00 06 00 0D 00 00")
        assertTrue(p.s.routeActive)
        p.say(0x5201, "00 05 00 13 00")
        assertFalse(p.s.routeActive)
        // 动作多过能记的个数：旧的被顶掉，不越界
        for (i in 10 until 40) p.say(0x5202, "00 06 00 01 00 %02X  00 05 00 03 01".format(i))
        p.say(0x5201, "00 05 00 01 01  00 06 00 0D 00 27")
        assertEquals(1, p.s.maneuver)
        assertNull(p.closed)
    }

    @Test
    fun sessionSurvivesGibberishMessages() {
        val rnd = Random(11)
        val ids = intArrayOf(0x1D00, 0x1D03, 0xAA02, 0x5001, 0x5201, 0x5202, 0x4300, 0x4E0D, 0x4E0E, 0x5702, 0x1234)
        for (round in 0 until 200) {
            val p = Phone(test = this)
            p.sync()
            for (i in 0 until 30) {
                val body = ByteArray(rnd.nextInt(40))
                rnd.nextBytes(body)
                if (rnd.nextBoolean() && body.size >= 4) { body[0] = 0; body[1] = (4 + rnd.nextInt(8)).toByte(); body[2] = 0; body[3] = rnd.nextInt(32).toByte() }
                p.say(ids[rnd.nextInt(ids.size)], body.joinToString("") { "%02X".format(it) })
            }
        }
    }

    // ---------------------------------------------------------------- 鉴权芯片

    /** 假的总线：记下每一次读写，按寄存器号回数据。 */
    private class Bus(val at: Int) : Mfi.Bus {
        val log = ArrayList<String>()
        val regs = HashMap<Int, ByteArray>()
        var selected = -1
        var busy = 0          // 接下来有几次不应答
        var statusAfter = 3   // 签名要问几次才好
        var slept = 0L

        override fun write(address: Int, data: ByteArray, len: Int): Boolean {
            if (address != at) return false
            if (busy > 0) { busy--; log.add("nack"); return false }
            selected = data[0].toInt() and 0xff
            if (len == 1) { log.add("sel %02X".format(selected)); return true }
            log.add("w %02X %d".format(selected, len - 1))
            regs[selected] = data.copyOfRange(1, len)
            if (selected == 0x10) regs[0x10] = byteArrayOf(0)
            return true
        }

        override fun read(address: Int, out: ByteArray, len: Int): Boolean {
            if (address != at) return false
            if (selected == 0x10 && regs[0x21] != null && --statusAfter == 0) regs[0x10] = byteArrayOf(0x10)
            val v = regs[selected] ?: return false
            log.add("r %02X %d".format(selected, len))
            System.arraycopy(v, 0, out, 0, minOf(len, v.size))
            return true
        }
    }

    @Test
    fun chipCertificateAndSignatureSequences() {
        val bus = Bus(0x11)
        bus.regs[0x00] = byteArrayOf(0x07)
        bus.regs[0x02] = byteArrayOf(0x03)
        bus.regs[0x30] = hex("01 2C")                                  // 证书 300 字节
        val cert = ByteArray(300) { (it * 3).toByte() }
        bus.regs[0x31] = cert.copyOfRange(0, 128)
        bus.regs[0x32] = cert.copyOfRange(128, 256)
        bus.regs[0x33] = cert.copyOfRange(256, 300)
        bus.busy = 2                                                   // 芯片刚被叫醒，头两次不应答
        val chip = Mfi(bus) { bus.slept += it }
        assertArrayEquals(cert, chip.certificate())
        assertEquals(0x11, chip.address)
        assertEquals(3, chip.protocol)
        assertEquals(listOf("sel 30", "r 30 2", "sel 31", "r 31 128", "sel 32", "r 32 128", "sel 33", "r 33 44"), bus.log.takeLast(8))
        // 第二次直接用留着的，不再碰总线
        val n = bus.log.size
        assertArrayEquals(cert, chip.certificate())
        assertEquals(n, bus.log.size)

        // 签名：写长度、写质询、写「开始」，问到状态是「好了」再读长度和内容
        bus.log.clear()
        bus.regs[0x11] = hex("00 40")
        bus.regs[0x12] = ByteArray(64) { 0x77 }
        val challenge = ByteArray(32) { it.toByte() }
        bus.slept = 0
        val sig = chip.sign(challenge)!!
        val sleptForSign = bus.slept
        assertEquals(64, sig.size)
        assertTrue(sig.all { it == 0x77.toByte() })
        assertArrayEquals(challenge, bus.regs[0x21])
        assertArrayEquals(hex("00 20"), bus.regs[0x20])
        assertEquals(
            listOf("w 20 2", "w 21 32", "w 10 1", "sel 10", "r 10 1", "sel 10", "r 10 1", "sel 10", "r 10 1", "sel 11", "r 11 2", "sel 12", "r 12 64"),
            bus.log,
        )
        assertNull(chip.sign(ByteArray(0)))
        assertNull(chip.sign(ByteArray(129)))

        // 这台车机的芯片慢：写完寄存器号等 10 毫秒再读，写完内容等 5 毫秒。上面那次签名：
        // 三次写各等 5，问了三次状态（每次先等 10、选完再等 10），读长度和内容各等 10
        assertEquals(3 * 5 + 3 * 20 + 2 * 10L, sleptForSign)

        // 芯片一直算不出来：3 秒后放弃
        bus.statusAfter = Int.MAX_VALUE
        bus.slept = 0
        assertNull(chip.sign(challenge))
        assertEquals(15L + 3000L, bus.slept)
    }

    @Test
    fun chipMissingIsReportedAfterTwoSeconds() {
        val bus = Bus(0x55)                       // 两个地址上都没有东西
        val chip = Mfi(bus) { bus.slept += it }
        assertFalse(chip.probe())
        assertEquals(2000L, bus.slept)            // 没人应答写寄存器号，所以没有等读的那 10 毫秒
        assertNull(chip.certificate())
        // 地址上有应答但读出来是 0xFF：也不算
        val ghost = Bus(0x10)
        ghost.regs[0x00] = byteArrayOf(0xFF.toByte())
        assertFalse(Mfi(ghost) { }.probe())
    }

    @Test
    fun fileTransferReceivesArtworkAndRejectsOversized() {
        val p = Phone(tunnel = true, test = this)
        p.s.start(0)
        val syn = pkt(0xC0, 144, 99, 0, hex("01 04 FF FF 00 00 00 00 00 00 0A 00 02 0C 01 02"))
        p.s.onBytes(syn, 0, syn.size, 20)
        p.raw.clear()

        // 0x5001 group 0 param 26 (artworkId = 0x7B)
        p.say(0x5001, "00 09 00 00 00 05 00 1A 7B")
        assertEquals(0x7B, p.s.artworkId)

        fun sendFt(payload: ByteArray) {
            val f = pkt(0x40, ++p.seq, p.ours, Iap2Link.FILE_TRANSFER, payload)
            p.s.onBytes(f, 0, f.size, ++p.now)
        }
        fun ftReplies(): List<String> {
            val out = p.raw.filter { it.size > 9 && it[7].toInt() == Iap2Link.FILE_TRANSFER }
                .map { it.copyOfRange(9, it.size - 1).hex() }
            p.raw.clear()
            return out
        }

        // SETUP 6 bytes -> START
        sendFt(hex("7B 04 00 00 00 00 00 00 00 06"))
        assertEquals(listOf("7B 01"), ftReplies())
        // FIRST (0x80) 3 bytes
        sendFt(hex("7B 80 FF D8 FF"))
        assertTrue(ftReplies().isEmpty())
        // LAST (0x40) 3 bytes -> SUCCESS + callback
        sendFt(hex("7B 40 E0 00 10"))
        assertEquals(listOf("7B 08"), ftReplies())
        assertEquals(1, p.artworks.size)
        assertEquals(0x7B, p.artworks[0].first)
        assertEquals("FF D8 FF E0 00 10", p.artworks[0].second.hex())

        // Oversized SETUP (2 MB) -> CANCEL
        sendFt(hex("7C 04 00 00 00 00 00 20 00 00"))
        assertEquals(listOf("7C 02"), ftReplies())
        assertEquals(1, p.artworks.size)
    }
}
