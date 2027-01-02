package com.camry.play.carplay

import java.io.ByteArrayOutputStream

/**
 * iAP2 上车机这一头要做的事：报身份、过鉴权、把热点和投屏入口告诉手机，
 * 之后收曲目和导航。蓝牙上跑一遍；手机连上 Wi-Fi 以后在投屏隧道里从头再跑一遍。
 * 和 [Iap2Link] 一样，全部调用在同一个线程上。
 */
class Iap2Session(private val cfg: Config, private val auth: Auth, private val io: Io) : Iap2Link.Host {
    class Config(
        /** 手机上显示的名字。 */
        val name: String,
        val model: String,
        val manufacturer: String,
        val serial: String,
        val firmware: String,
        val hardware: String,
        /** 车机自己的蓝牙地址，6 字节。 */
        val bluetooth: ByteArray,
        val ssid: String,
        val passphrase: String,
        val channel: Int,
        /** 车机在热点上的地址。 */
        val address: String,
        /** 投屏监听的 TCP 端口。 */
        val port: Int,
        /** 投屏这一侧的设备号（写成 MAC 的样子）和公钥（十六进制），和设备信息里报的一致。 */
        val deviceId: String,
        val publicKey: String,
        /** 是不是跑在投屏隧道里。 */
        val tunnel: Boolean,
        /** 有线时，CarPlay 的网络接口在 USB 设备里是第几号；-1 是没走有线。 */
        val usb: Int = -1,
        /** 有线时车机在 USB 网卡上的 IPv6 地址。 */
        val ipv6: String = "",
    )

    /** 苹果鉴权芯片。两个调用都可能要等上一会儿。 */
    interface Auth {
        /** 芯片的鉴权协议大版本：2 或 3。 */
        val protocol: Int
        fun certificate(): ByteArray?
        fun sign(challenge: ByteArray): ByteArray?
    }

    interface Io {
        fun write(buf: ByteArray, len: Int)

        /** 到了一个里程碑：[LINK]、[AUTHENTICATED]、[STARTED]。 */
        fun onStage(stage: Int)

        /** 曲目或者导航变了，到这个对象上取新的值。 */
        fun onTrack(s: Iap2Session)
        fun onRoute(s: Iap2Session)

        /** 电话的状态（[call]）变了。 */
        fun onCall(s: Iap2Session) {}

        /** 收到通过 iAP2 File Transfer 会话传来的专辑封面数据。 */
        fun onArtwork(id: Int, data: ByteArray) {}

        fun onClosed(reason: String)
        fun log(msg: String)
    }

    companion object {
        const val LINK = 0
        const val AUTHENTICATED = 1
        const val STARTED = 2

        const val NO_CALL = 0
        const val RINGING = 1
        /** 拨出、接通中、通话中、保持。 */
        const val IN_CALL = 2

        /** 导航显示部件的编号：报身份时声明，订阅导航时要对上。 */
        private const val ROUTE_DISPLAY = 42
        private const val WPA2 = 2
        private const val MAX_ARTWORK_BYTES = 1_048_576
        /**
         * 有线时报给手机能取多少电，毫安。报 0 时 Lightning 的手机投屏一两秒后就说没在充电，报 500 一直说在充。
         * 鉴权刚通过、报出去的那一刻偶尔会断一下再自己连上，报 0 也一样：50 欧时报 500 是 34 次里 4 次，报 0 是 21 次里 1 次（2026-12-26 台架）。
         * 再多就不行了，投着屏每几秒断一次：报 1000 的 85 秒断 17 次，报 1500 的 38 秒断 5 次；报 500 连过 157、90、39 秒都没断。
         */
        private const val USB_MA = 500
        const val SOURCE_VERSION = "950.7.1"
    }

    private val link = Iap2Link(this, cfg.tunnel)
    private val w = Iap2Writer()
    private val r = Iap2Reader()
    private val g = Iap2Reader()
    private var now = 0L
    private var closed = false

    // 一条控制消息可能跨几包，也可能几条挤在一包里：先攒着
    private var msg = ByteArray(1024)
    private var msgLen = 0

    // 报给手机的两张清单：我们会发的消息、手机可以发来的消息。手机不认的会被它点名，去掉重报一次。
    private val sends = intArrayOf(0xAA01, 0xAA03, 0x5000, 0x5002, 0x5200, 0x5203, 0xAE00, 0xAE02, 0x4157, 0x4159, 0x4154, 0x4156, 0x4301, 0x5703)
    private var sendCount = sends.size
    private val receives = intArrayOf(0xAA00, 0xAA02, 0xAA04, 0xAA05, 0xEA00, 0xEA01, 0x5001, 0x5201, 0x5202, 0x5204, 0xAE01, 0x4158, 0x4155, 0x4300, 0x4E0D, 0x4E0E, 0x5702)
    private var receiveCount = receives.size
    private var retried = false

    init {
        // 有线不用热点：换掉给热点信息的那条，改报供电；手机那几条和热点有关的也不要
        if (cfg.usb >= 0) {
            sends[sends.indexOf(0x5703)] = 0xAE03
            drop(0x4E0D)
            drop(0x4E0E)
            drop(0x5702)
        }
    }

    private var wifiSends = 0
    private var startSends = 0

    // 热点能连了没有；还不能连时手机来要过什么，见 [hotspot]
    private var open = true
    private var owesWifi = false
    private var owesStart = false

    // ---- 曲目
    var title = ""; private set
    var artist = ""; private set
    var album = ""; private set
    var durationMs = 0L; private set
    var elapsedMs = 0L; private set
    /** 0 停止、1 播放、2 暂停。 */
    var playback = 0; private set
    /** 专辑封面文件传输标识（0x5001 group 0 param 26）。 */
    var artworkId = -1; private set

    // 文件传输接收状态（iAP2 File Transfer Datagram）
    private var ftId = -1
    private var ftExpected = 0
    private var ftBuf: ByteArrayOutputStream? = null

    // ---- 电话。手机每个电话各发各的，按它给的编号记着
    /** [NO_CALL]、[RINGING] 或 [IN_CALL]。几个电话同时有时，有一个在响就算响。 */
    var call = NO_CALL; private set
    private val callId = Array(4) { "" }
    private val callState = IntArray(4)

    // ---- 手机的电量（百分比）和充电状态，-1 是还没报。只有有线时订，记日志用
    private var level = -1
    private var charging = -1

    // ---- 导航
    var routeActive = false; private set
    /** 手机最近一次给的导航状态原值，和它最近一次有没有给导航软件的名字。记日志用。 */
    var routeState = -1; private set
    var routeNamed = true; private set
    /** 下一个动作的类型（苹果的编号），没有是 -1。 */
    var maneuver = -1; private set
    /** 到下一个动作的距离，米。手机还没给这个动作的距离时是 -1。 */
    var distance = -1; private set
    /** 动作之后要上的路。 */
    var road = ""; private set
    private var current = -1
    /** 当前这个动作在路线里的编号，没有是 -1。换了一个动作它就变。 */
    val step: Int get() = current
    private val stepIndex = IntArray(16) { -1 }
    private val stepType = IntArray(16)
    private val stepRoad = Array(16) { "" }
    private var stepNext = 0

    fun start(now: Long) {
        this.now = now
        link.start(now)
    }

    fun onBytes(buf: ByteArray, off: Int, len: Int, now: Long) {
        this.now = now
        link.onBytes(buf, off, len, now)
    }

    fun tick(now: Long) {
        this.now = now
        link.tick(now)
    }

    fun nextDeadline(): Long = link.nextDeadline()

    /**
     * 热点能连了没有。还不能连的时候照样握手、鉴权，只是手机来要热点信息和投屏入口时先不答，能连了马上补上：
     * 早说了手机找不到热点，要过好几秒才再找。有线时说的是 USB 上那块网卡，见 Wired.ready。
     */
    fun hotspot(on: Boolean, now: Long) {
        this.now = now
        open = on
        if (closed || !on) return
        if (owesWifi) sendWifi()
        if (owesStart) sendStart()
    }

    /** 手机拿了投屏入口却没来连：再发一次。还没发过的不发。 */
    fun startAgain(now: Long) {
        this.now = now
        if (!closed && open && startSends > 0) send(startSession())
    }

    fun close() {
        closed = true
        link.close()
    }

    // ---------------------------------------------------------------- 链路层回调

    override fun write(buf: ByteArray, len: Int) = io.write(buf, len)

    override fun onLinkUp() = io.onStage(LINK)

    override fun onLinkDead(reason: String) = fail(reason)

    override fun onData(session: Int, buf: ByteArray, off: Int, len: Int) {
        if (session == Iap2Link.FILE_TRANSFER) {
            fileTransfer(buf, off, len)
            return
        }
        if (session != Iap2Link.CONTROL) return
        if (msgLen + len > msg.size) {
            if (msgLen + len > 0x20000) return fail("手机发来的消息不成形")
            msg = msg.copyOf(maxOf(msg.size * 2, msgLen + len))
        }
        System.arraycopy(buf, off, msg, msgLen, len)
        msgLen += len
        var p = 0
        while (!closed && msgLen - p >= 6) {
            val n = (msg[p + 2].toInt() and 0xff shl 8) or (msg[p + 3].toInt() and 0xff)
            if (msg[p] != 0x40.toByte() || msg[p + 1] != 0x40.toByte() || n < 6) {
                p++
                continue
            }
            if (msgLen - p < n) break
            message((msg[p + 4].toInt() and 0xff shl 8) or (msg[p + 5].toInt() and 0xff), p + 6, p + n)
            p += n
        }
        if (p > 0) {
            System.arraycopy(msg, p, msg, 0, msgLen - p)
            msgLen -= p
        }
    }

    private fun send(b: ByteArray) = link.send(Iap2Link.CONTROL, b, 0, b.size, now)

    private fun sendFtCtrl(id: Int, type: Int) {
        val b = byteArrayOf(id.toByte(), type.toByte())
        link.send(Iap2Link.FILE_TRANSFER, b, 0, 2, now)
    }

    private fun fileTransfer(buf: ByteArray, off: Int, len: Int) {
        if (len < 2) return
        val id = buf[off].toInt() and 0xff
        val type = buf[off + 1].toInt() and 0xff
        if (type == 0x04) {
            // SETUP: 8-byte big-endian uint64 file size
            if (len < 10) {
                sendFtCtrl(id, 0x02) // CANCEL
                return
            }
            var size = 0L
            for (i in 0 until 8) {
                size = (size shl 8) or (buf[off + 2 + i].toLong() and 0xffL)
            }
            if (size in 1L..MAX_ARTWORK_BYTES.toLong()) {
                ftId = id
                ftExpected = size.toInt()
                ftBuf = ByteArrayOutputStream(minOf(ftExpected, 65536))
                sendFtCtrl(id, 0x01) // START
            } else {
                ftId = -1
                ftExpected = 0
                ftBuf = null
                sendFtCtrl(id, 0x02) // CANCEL
            }
            return
        }
        if (type == 0x02) {
            // CANCEL
            if (id == ftId) {
                ftId = -1
                ftExpected = 0
                ftBuf = null
            }
            return
        }
        if ((type and 0x3F) == 0) {
            // Data datagram: 0x80 FIRST, 0x00 MID, 0x40 LAST, 0xC0 FIRST|LAST
            val b = ftBuf ?: return
            if (id != ftId) return
            val payloadLen = len - 2
            if (payloadLen > 0) {
                if (b.size() + payloadLen > MAX_ARTWORK_BYTES) {
                    ftId = -1
                    ftExpected = 0
                    ftBuf = null
                    sendFtCtrl(id, 0x02) // CANCEL
                    return
                }
                b.write(buf, off + 2, payloadLen)
            }
            if ((type and 0x40) != 0) {
                val bytes = b.toByteArray()
                ftId = -1
                ftExpected = 0
                ftBuf = null
                sendFtCtrl(id, 0x08) // SUCCESS
                if (bytes.isNotEmpty()) {
                    io.onArtwork(id, bytes)
                }
            }
        }
    }

    private fun fail(reason: String) {
        if (closed) return
        close()
        io.onClosed(reason)
    }

    // ---------------------------------------------------------------- 消息

    private fun message(id: Int, off: Int, end: Int) {
        r.reset(msg, off, end)
        when (id) {
            0x1D00 -> send(identification())
            0x1D02 -> io.log("手机接受了识别信息")
            0x1D03 -> rejected()
            0xAA00 -> {
                val cert = auth.certificate() ?: return fail("读不出鉴权芯片的证书")
                send(w.begin(0xAA01).blob(0, cert).finish())
            }
            0xAA02 -> {
                if (!r.next() || r.id != 0 || r.size !in 1..128) return fail("手机发来的鉴权质询不对")
                val sig = auth.sign(r.blob()) ?: return fail("鉴权芯片没有给出签名")
                send(w.begin(0xAA03).blob(0, sig).finish())
            }
            0xAA04 -> fail("手机不认鉴权芯片的签名")
            0xAA05 -> {
                io.onStage(AUTHENTICATED)
                if (cfg.usb >= 0) send(w.begin(0xAE03).u16(0, USB_MA).u8(1, 1).finish())
                // 蓝牙串口投屏时还留着，在那边也订的话，手机每秒要多发一份没人用的导航
                if (cfg.tunnel) subscribe()
            }
            0x5702 -> sendWifi()
            0x4E0E -> sendWifi()                   // 手机报了它的传输标识之后要再发一次
            0x4E0D -> io.log("手机报告无线 CarPlay " + if (r.next() && r.u8() == 1) "可用" else "不可用")
            0x4300 -> sendStart()
            0x5001 -> nowPlaying()
            0x4155 -> callUpdate()
            0xAE01 -> battery()
            0x5201 -> routeUpdate()
            0x5202 -> maneuverUpdate()
        }
    }

    private fun identification(): ByteArray {
        w.begin(0x1D01)
        w.str(0, cfg.name).str(1, cfg.model).str(2, cfg.manufacturer).str(3, cfg.serial).str(4, cfg.firmware).str(5, cfg.hardware)
        w.u16s(6, sends, sendCount).u16s(7, receives, receiveCount)
        w.u8(8, if (cfg.usb >= 0) 2 else 0)        // 给不给手机供电
        w.u16(9, 20)
        w.group(10).u8(0, 1).str(1, "com.camry.play").u8(2, 0).end()
        w.str(12, "en").str(13, "en")
        if (cfg.usb >= 0) {
            // USB 这条通道：手机当主机，能跑 iAP2，也能跑 CarPlay，网络接口是第几号
            w.group(16).u16(0, 0).str(1, "USBHostTransport").flag(2).u8(3, cfg.usb).flag(4).end()
        } else {
            // 蓝牙这条通道
            w.group(17).u16(0, 0).str(1, "blue").flag(2).blob(3, cfg.bluetooth).str(4, "blue").flag(5).end()
            // 无线 CarPlay：告诉手机要连的热点名
            w.group(24).u16(0, 1).str(1, cfg.ssid).flag(2).u16(3, 1).flag(4).flag(5).end()
        }
        // 导航显示：路名最长 64，最多存 8 个动作；后两项是车道信息
        w.group(30).u16(0, ROUTE_DISPLAY).str(1, "RouteGuidance").u16(2, 64).u16(4, 64).u16(6, 8).u16(7, 64).u16(8, 8).end()
        return w.finish()
    }

    /** 手机不接受识别信息。只是清单里有它不认的消息时，去掉重报一次；别的情况没法继续。 */
    private fun rejected() {
        val what = StringBuilder()
        var fatal = retried
        var removed = 0
        while (r.next()) {
            what.append(' ').append(r.id)
            if (r.id != 6 && r.id != 7) {
                fatal = true
                continue
            }
            for (i in 0 until r.count16) {
                val m = r.u16At(i)
                what.append(':').append(Integer.toHexString(m))
                if (m ushr 8 == 0xAA) fatal = true
                removed += drop(m)
            }
        }
        io.log("手机拒绝了识别信息，参数$what")
        if (fatal || removed == 0) return fail("手机拒绝了识别信息")
        retried = true
        send(identification())
    }

    private fun drop(message: Int): Int {
        var n = 0
        for (i in 0 until sendCount) if (sends[i] == message) {
            System.arraycopy(sends, i + 1, sends, i, --sendCount - i)
            n++
            break
        }
        for (i in 0 until receiveCount) if (receives[i] == message) {
            System.arraycopy(receives, i + 1, receives, i, --receiveCount - i)
            n++
            break
        }
        return n
    }

    private fun subscribe() {
        // 曲目：歌名、时长、专辑、歌手、专辑封面文件传输 ID；播放状态、进度
        send(w.begin(0x5000).group(0).flag(1).flag(4).flag(6).flag(12).flag(26).end().group(1).flag(0).flag(1).end().finish())
        // 导航
        send(w.begin(0x5200).u16(0, ROUTE_DISPLAY).flag(1).flag(2).finish())
        // 电话
        send(w.begin(0x4154).flag(0).flag(1).flag(2).flag(3).flag(4).flag(11).finish())
    }

    private fun sendWifi() {
        owesWifi = !open
        if (!open || wifiSends++ >= 8) return
        send(w.begin(0x5703).str(1, cfg.ssid).str(2, cfg.passphrase).u8(3, WPA2).u8(4, cfg.channel).finish())
    }

    private fun sendStart() {
        owesStart = !open
        if (!open || startSends++ >= 3) return
        send(startSession())
        if (startSends > 1) return
        io.onStage(STARTED)
        // 有线时手机不开投屏隧道，曲目、导航、电话只能在这条上订。放在投屏入口后面，不耽误连接
        if (cfg.usb >= 0) {
            subscribe()
            // 有没有真的充进去：外接电源、充电状态、电量
            send(w.begin(0xAE00).flag(4).flag(5).flag(6).finish())
        }
    }

    private fun startSession(): ByteArray {
        w.begin(0x4301)
        if (cfg.usb >= 0) w.group(0).str(0, cfg.ipv6).end()
        else w.group(1).str(0, cfg.ssid).str(1, cfg.passphrase).u8(2, cfg.channel).str(3, cfg.address).u8(4, WPA2).end()
        w.u32(2, cfg.port.toLong()).str(3, cfg.deviceId).str(4, cfg.publicKey).str(5, SOURCE_VERSION)
        return w.finish()
    }

    /** 曲目更新是增量的：没带的项保持原样，带了空字符串是清掉。 */
    private fun nowPlaying() {
        while (r.next()) {
            r.enter(g)
            if (r.id == 0) {
                while (g.next()) when (g.id) {
                    1 -> title = g.str()
                    4 -> durationMs = g.u32()
                    6 -> album = g.str()
                    12 -> artist = g.str()
                    26 -> if (g.size >= 1) artworkId = g.u8()
                }
            } else if (r.id == 1) {
                while (g.next()) when (g.id) {
                    0 -> playback = g.u8()
                    1 -> elapsedMs = g.u32()
                }
            }
        }
        io.onTrack(this)
    }

    private fun battery() {
        val was = level * 8 + charging
        while (r.next()) when (r.id) {
            5 -> charging = r.uint().toInt()
            6 -> level = r.uint().toInt()
        }
        if (level * 8 + charging == was) return
        val state = when (charging) {
            0 -> "没在充电"
            1 -> "正在充电"
            2 -> "已充满"
            else -> "充电状态 $charging"
        }
        io.log("手机电量 $level%，$state")
    }

    private fun callUpdate() {
        var status = -1
        var id = ""
        while (r.next()) when (r.id) {
            2 -> status = r.u8()
            4 -> id = r.str()
        }
        if (status < 0) return
        // 0 已断开、6 正在断开：没有了；2 响铃；其余是拨出、接通中、通话中、保持
        val state = if (status == 0 || status == 6) NO_CALL else if (status == 2) RINGING else IN_CALL
        // 说断开却没说是哪个：全清掉，免得一直以为有电话、占着方向盘的电话键
        if (id.isEmpty() && state == NO_CALL) callState.fill(NO_CALL)
        var slot = -1
        for (i in callId.indices) if (callState[i] != NO_CALL && callId[i] == id) slot = i
        if (slot < 0) {
            if (state != NO_CALL) slot = callState.indexOf(NO_CALL)
        }
        if (slot >= 0) {
            callId[slot] = id
            callState[slot] = state
        }
        var now = NO_CALL
        for (s in callState) if (s == RINGING) now = RINGING else if (s == IN_CALL && now == NO_CALL) now = IN_CALL
        if (now == call) return
        call = now
        io.onCall(this)
    }

    private fun routeUpdate() {
        val last = current
        var measured = false
        while (r.next()) when (r.id) {
            // 0 没有路线、2 已到达；其余（已规划、加载、定位、重算、回到路线）都算在导航
            1 -> {
                routeState = r.u8()
                routeActive = routeState != 0 && routeState != 2
            }
            10 -> {
                distance = r.u32().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                measured = true
            }
            // 当前动作的编号。重算路线时手机会短暂发一个空的：保持上一个不动
            13 -> if (r.count16 > 0) current = r.u16At(0)
            // 导航软件的名字，空的是导航结束了
            19 -> {
                routeNamed = r.size > 1
                if (!routeNamed) routeActive = false
            }
        }
        if (!routeActive) {
            current = -1
            maneuver = -1
            road = ""
            distance = -1
        } else {
            // 换了动作而距离没一起来：手上的是上一个动作的，不能用
            if (current != last && !measured) distance = -1
            pick()
        }
        io.onRoute(this)
    }

    /** 每个动作手机只发一次，按编号记下来。 */
    private fun maneuverUpdate() {
        var index = -1
        var type = -1
        var name = ""
        while (r.next()) when (r.id) {
            1 -> index = r.u16()
            3 -> type = r.u8()
            4 -> name = r.str()
        }
        if (index < 0 || type < 0) return
        var slot = stepIndex.indexOf(index)
        if (slot < 0) {
            slot = stepNext
            stepNext = (stepNext + 1) % stepIndex.size
        }
        stepIndex[slot] = index
        stepType[slot] = type
        stepRoad[slot] = name
        if (index == current && routeActive) {
            pick()
            io.onRoute(this)
        }
    }

    private fun pick() {
        val slot = if (current < 0) -1 else stepIndex.indexOf(current)
        if (slot < 0) return
        maneuver = stepType[slot]
        road = stepRoad[slot]
    }
}
