package com.camry.play.carplay

import java.util.ArrayDeque

/**
 * iAP2 的链路层：同步、编号、确认、重发。蓝牙串口上和投屏隧道里各用一份。
 * 只管字节进出和计时，不碰线程和 socket：收到的字节用 [onBytes] 喂进来，
 * 到了 [nextDeadline] 的时间调一次 [tick]。全部调用要在同一个线程上。
 * 底下的通道（蓝牙串口、TCP）本身不丢包不乱序，所以乱序的包直接丢掉重新要，不做缓存。
 */
class Iap2Link(private val host: Host, private val tunnel: Boolean) {
    interface Host {
        /** 把一整包发给手机。buf 之后还会被链路层留着重发，不要改它。 */
        fun write(buf: ByteArray, len: Int)

        fun onLinkUp()

        /** 收到一段会话数据。buf 只在这次调用里有效。 */
        fun onData(session: Int, buf: ByteArray, off: Int, len: Int)

        fun onLinkDead(reason: String)
    }

    private class Sent(val bytes: ByteArray, val seq: Int, var deadline: Long, var tries: Int)
    private class Pending(val session: Int, val data: ByteArray)

    companion object {
        /** 控制消息走的会话。 */
        const val CONTROL = 10

        /** 文件传输会话（用于接收 iPhone 推送的 CarPlay 专辑封面）。 */
        const val FILE_TRANSFER = 12

        private const val SYN = 0x80
        private const val ACK = 0x40
        private const val EAK = 0x20
        private const val RST = 0x10
        private val MARKER = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
        private const val FIRST_SEQ = 99
        private const val MAX_RX = 70_000

        private const val IDLE = 0
        private const val WAIT_MARKER = 1
        private const val SYNC = 2
        private const val UP = 3
        private const val DEAD = 4

        private fun sum(b: ByteArray, off: Int, n: Int): Int {
            var s = 0
            for (i in off until off + n) s += b[i]
            return s and 0xff
        }

        private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xff shl 8) or (b[at + 1].toInt() and 0xff)

        private fun packet(ctrl: Int, seq: Int, ack: Int, session: Int, data: ByteArray?, n: Int): ByteArray {
            val len = if (n > 0) 10 + n else 9
            val b = ByteArray(len)
            header(b, len, ctrl, seq, ack, session)
            if (n > 0) {
                System.arraycopy(data!!, 0, b, 9, n)
                b[len - 1] = (-sum(b, 9, n)).toByte()
            }
            return b
        }

        private fun header(b: ByteArray, len: Int, ctrl: Int, seq: Int, ack: Int, session: Int) {
            b[0] = 0xFF.toByte()
            b[1] = 0x5A
            b[2] = (len shr 8).toByte()
            b[3] = len.toByte()
            b[4] = ctrl.toByte()
            b[5] = seq.toByte()
            b[6] = ack.toByte()
            b[7] = session.toByte()
            b[8] = (-sum(b, 0, 8)).toByte()
        }
    }

    private var state = IDLE
    private var timer = 0L
    private var tries = 0

    // 我们这头
    private var seq = FIRST_SEQ
    private val sent = ArrayList<Sent>(4)
    private val pending = ArrayDeque<Pending>()
    private val ackBuf = ByteArray(9)
    private val synBytes = syn()

    // 手机那头：它在同步包里给的参数管着我们怎么发
    private var peerSeq = 0
    private var peerSyn: ByteArray? = null
    private var peerSynSeq = 0
    private var peerWindow = 1
    private var peerMaxLen = 0
    private var peerRto = 0
    private var peerAckMs = 0
    private var peerRetries = 0
    private var peerCumAcks = 0
    private var gotData = false
    private var owed = 0
    private var ackAt = 0L

    private var rx = ByteArray(2048)
    private var rxLen = 0

    val up: Boolean get() = state == UP

    private fun syn(): ByteArray {
        val p = ByteArray(19)
        p[0] = 1                       // 链路版本
        p[1] = 4                       // 最多 4 包没确认
        p[2] = 0xFF.toByte()           // 一包最长 65535
        p[3] = 0xFF.toByte()
        if (!tunnel) {
            p[4] = 0x0F; p[5] = 0xA0.toByte()   // 4000 毫秒没确认就重发
            p[6] = 0x01; p[7] = 0xF4.toByte()   // 最晚 500 毫秒给确认
            p[8] = 4                            // 最多重发 4 次
            p[9] = 3                            // 攒 3 包确认一次
        }                              // 隧道里底下是 TCP：这几项全 0，不确认不重发
        // 三个会话：编号、类型、版本
        p[10] = 10; p[11] = 0; p[12] = 2        // 控制
        p[13] = 11; p[14] = 2; p[15] = 1        // 外设协议（不用，照常声明）
        p[16] = 12; p[17] = 1; p[18] = 2        // 文件传输（不用，照常声明）
        return packet(SYN, FIRST_SEQ, 0, 0, p, p.size)
    }

    /** 开始同步。蓝牙上先发探测标记，等手机回标记再发同步包；隧道里两个连着发。 */
    fun start(now: Long) {
        if (state != IDLE) return
        host.write(MARKER, MARKER.size)
        tries = 1
        if (tunnel) {
            state = SYNC
            host.write(synBytes, synBytes.size)
            timer = now + 500
        } else {
            state = WAIT_MARKER
            timer = now + 1000
        }
    }

    /** 下一次要调 [tick] 的时间；没有要等的事返回 Long.MAX_VALUE。 */
    fun nextDeadline(): Long {
        if (state == WAIT_MARKER || state == SYNC) return timer
        if (state != UP) return Long.MAX_VALUE
        var t = if (ackAt != 0L) ackAt else Long.MAX_VALUE
        for (i in sent.indices) if (sent[i].deadline < t) t = sent[i].deadline
        return t
    }

    fun tick(now: Long) {
        when (state) {
            WAIT_MARKER -> if (now >= timer) {
                if (++tries > 15) return die("手机没有回应")
                host.write(MARKER, MARKER.size)
                timer = now + 1000
            }
            SYNC -> if (now >= timer) {
                if (++tries > 20) return die("手机没有回应同步")
                host.write(synBytes, synBytes.size)
                timer = now + 500
            }
            UP -> {
                if (ackAt != 0L && now >= ackAt) sendAck()
                var i = 0
                while (state == UP && i < sent.size) {
                    val s = sent[i++]
                    if (now >= s.deadline) resend(s, now)
                }
            }
        }
    }

    /** 发一段会话数据。超过手机能收的包长时拆成几包。链路没通时丢掉。 */
    fun send(session: Int, data: ByteArray, off: Int, len: Int, now: Long) {
        if (state != UP) return
        val max = peerMaxLen - 10
        var p = off
        while (p < off + len) {
            val n = minOf(max, off + len - p)
            pending.add(Pending(session, data.copyOfRange(p, p + n)))
            p += n
        }
        flush(now)
    }

    private fun flush(now: Long) {
        // 手机说不用重发（隧道）时，发出去就算数，不占窗口
        while (state == UP && !pending.isEmpty() && (peerRetries == 0 || sent.size < peerWindow)) {
            val x = pending.poll()!!
            seq = (seq + 1) and 0xff
            val pkt = packet(ACK, seq, peerSeq, x.session, x.data, x.data.size)
            if (peerRetries != 0) sent.add(Sent(pkt, seq, now + peerRto, 0))
            owed = 0          // 数据包顺带了确认
            ackAt = 0
            host.write(pkt, pkt.size)
        }
    }

    private fun sendAck() {
        header(ackBuf, 9, ACK, seq, peerSeq, 0)
        owed = 0
        ackAt = 0
        host.write(ackBuf, 9)
    }

    private fun resend(s: Sent, now: Long) {
        if (s.tries >= peerRetries) return die("手机不确认收到的数据")
        s.tries++
        s.deadline = now + peerRto
        host.write(s.bytes, s.bytes.size)
    }

    private fun die(reason: String) {
        if (state == DEAD) return
        state = DEAD
        sent.clear()
        pending.clear()
        host.onLinkDead(reason)
    }

    /** 停掉，不再收发，也不回调。 */
    fun close() {
        state = DEAD
        sent.clear()
        pending.clear()
    }

    /** 喂进收到的字节。可以是任意切分的：半个包、几个包连在一起都行。 */
    fun onBytes(buf: ByteArray, off: Int, len: Int, now: Long) {
        if (state == IDLE || state == DEAD || len <= 0) return
        if (rxLen + len > rx.size) {
            if (rxLen + len > MAX_RX) return die("手机发来的数据不成包")
            rx = rx.copyOf(maxOf(rx.size * 2, rxLen + len))
        }
        System.arraycopy(buf, off, rx, rxLen, len)
        rxLen += len
        var p = 0
        if (state == WAIT_MARKER) {
            p = marker()
            if (p < 0) {
                if (rxLen > 64) die("手机发来的不是 iAP2")
                return
            }
            state = SYNC
            tries = 1
            host.write(synBytes, synBytes.size)
            timer = now + 500
        }
        while (state != DEAD) {
            // 找包头 FF 5A，别的字节一个一个丢
            while (p < rxLen && !(rx[p] == 0xFF.toByte() && (p + 1 == rxLen || rx[p + 1] == 0x5A.toByte()))) p++
            if (rxLen - p < 9) break
            val n = u16(rx, p + 2)
            if (n < 9 || n == 10 || sum(rx, p, 9) != 0) {
                p++
                continue
            }
            if (rxLen - p < n) break
            // 数据校验不过的包直接丢，手机没等到确认会重发
            if (n == 9 || sum(rx, p + 9, n - 9) == 0) {
                handle(rx[p + 4].toInt() and 0xff, rx[p + 5].toInt() and 0xff, rx[p + 6].toInt() and 0xff, rx[p + 7].toInt() and 0xff, p + 9, maxOf(0, n - 10), now)
            }
            p += n
        }
        if (state == DEAD) {
            rxLen = 0
        } else if (p > 0) {
            System.arraycopy(rx, p, rx, 0, rxLen - p)
            rxLen -= p
        }
    }

    /** 在收到的字节里找探测标记，返回它后面的位置；没有返回 -1。 */
    private fun marker(): Int {
        var i = 0
        while (i + MARKER.size <= rxLen) {
            var k = 0
            while (k < MARKER.size && rx[i + k] == MARKER[k]) k++
            if (k == MARKER.size) return i + k
            i++
        }
        return -1
    }

    private fun handle(ctrl: Int, pseq: Int, pack: Int, session: Int, off: Int, n: Int, now: Long) {
        if (ctrl and RST != 0) return die("手机重置了链路")
        if (ctrl and SYN != 0) return onSyn(ctrl, pseq, pack, off, n)
        if (state != UP) return
        if (ctrl and ACK != 0) {
            // 确认号之前（含）的包都到了
            var i = 0
            while (i < sent.size) if ((pack - sent[i].seq) and 0xff < 128) sent.removeAt(i) else i++
            flush(now)
        }
        if (ctrl and EAK != 0) {
            // 手机点名要重发的包
            for (k in 0 until n) {
                val want = rx[off + k].toInt() and 0xff
                for (i in sent.indices) if (sent[i].seq == want) {
                    resend(sent[i], now)
                    break
                }
                if (state != UP) return
            }
            return
        }
        if (n == 0) return
        if ((pseq - peerSeq) and 0xff != 1) {
            // 重复的或者跳号的：不要，告诉手机我们收到哪了
            if (peerCumAcks != 0) sendAck()
            return
        }
        peerSeq = pseq
        gotData = true
        owed++
        host.onData(session, rx, off, n)
        // 上面如果顺手回了数据，确认已经带走了
        if (state != UP || owed == 0 || peerCumAcks == 0) return
        if (owed >= minOf(peerWindow, peerCumAcks)) sendAck() else if (ackAt == 0L) ackAt = now + peerAckMs
    }

    private fun onSyn(ctrl: Int, pseq: Int, pack: Int, off: Int, n: Int) {
        if (ctrl and ACK == 0 || n < 10 || rx[off].toInt() != 1) return
        if (state == SYNC) {
            if (pack != FIRST_SEQ) return
            peerWindow = rx[off + 1].toInt() and 0xff
            peerMaxLen = u16(rx, off + 2)
            peerRto = u16(rx, off + 4)
            peerAckMs = u16(rx, off + 6)
            peerRetries = rx[off + 8].toInt() and 0xff
            peerCumAcks = rx[off + 9].toInt() and 0xff
            if (peerMaxLen <= 10 || peerWindow == 0) return die("手机给的链路参数不能用")
            peerSeq = pseq
            peerSynSeq = pseq
            peerSyn = rx.copyOfRange(off, off + n)
            state = UP
            sendAck()
            host.onLinkUp()
        } else if (state == UP && !gotData && pseq == peerSynSeq) {
            // 手机没看到我们的确认会一直重发同一个同步包，每次都要再确认，不然它不往下走
            val first = peerSyn!!
            if (first.size != n) return
            for (i in 0 until n) if (first[i] != rx[off + i]) return
            sendAck()
        }
    }
}
