package com.camry.play

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.camry.play.carplay.Iap2Session
import java.io.DataInputStream
import java.io.File
import java.io.IOException

/**
 * 有线 CarPlay。root 助手（wired.c）把 USB 口切好、转 iAP2 的字节，这里跑 iAP2 会话；
 * 手机拿到投屏入口后从 USB 网卡连到 [Cast.PORT]，之后和无线一样。
 * app 没了连接就断，助手自己还原退出。
 *
 * 插上 iPhone 自动开始（[plugged]），没连上的不再自己试。出过画面又断了、手机还在的，自己接着连。
 * 有线和无线同时只走一个：手机已经从无线连来的不动，只充电；无线还连着一半的，停下它走有线（[Bluetooth.giveWay]），
 * 但入口刚发给手机的先等一等，看手机来不来（[plugged]）。
 * 有线用着的时候蓝牙不发起无线投屏，拔掉后交回给它（[Bluetooth.takeOver]）。用户点了别的手机就停下，让给那台（[Link.connect]）。
 */
internal object Wired {
    private const val RUN = "/data/data/" + BuildConfig.APPLICATION_ID + "/files/run"
    private const val BIN = "/data/data/" + BuildConfig.APPLICATION_ID + "/lib/libwired.so"

    /** 网络接口在我们的 USB 设备里的编号：0 是 iAP2，1 和 2 是 NCM 的控制和数据。 */
    private const val NCM_INTERFACE = 1

    private const val APPLE = 0x05ac

    /** 无线入口发给手机以后，最多等它这么久。 */
    private const val OFFER_MS = 3_000L

    /** 有线的入口发给手机以后，这么久没来就提示用户。正常 0.4～0.6 秒就来（2026-12-26 实车）。 */
    private const val LOST_MS = 8_000L

    /** 这次插着的手机已经试过了，拔掉以前不再试。只在主线程读写。 */
    private var tried = false

    /** 一直掉线，自己从头再来过几次。拔掉或者用户点了重试重新算。只在主线程读写。 */
    private var retries = 0

    /**
     * 还原完了，手机在不在（[there]）。在的话多半是拔了马上又插上，出过画面就接着连，插拔多少次都一样。
     * 一直掉线的自己从头再来，最多两次：断一下电重新请手机，不动线也能好（2026-12-26 台架）。
     * 用户自己断开的、没出过画面的不接着连，等用户点重试或重新插。
     */
    private fun left(there: Boolean) {
        val shaky = tell == "连接不稳"
        tried = there && (stopped || (if (shaky) retries >= 2 else step < 7))
        if (!there) retries = 0
        else if (shaky && !tried) Logs.core("一直掉线，自己从头再来，第 ${++retries} 次")
    }

    /** 开始收插拔 USB 的通知；手机可能早就插着，先看一眼。主线程上调。 */
    fun watch(app: Context) {
        val f = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                if (d.vendorId != APPLE) return
                if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) return plugged(app)
                tried = false
                if (waiting) {          // 没等到就拔了：无线的串口可能已经断了，接着连
                    unwait()
                    if (Session.stage < 3) Bluetooth.takeOver(true)
                }
                if (running) return     // 切换时手机也会离开一下，不是拔了
                retries = 0
                if (Session.wired && Session.state == Session.CONNECTING) Session.end()     // 正要从头再来，线拔了
            }
        }, f)
        check(app)
    }

    /** iPhone 要是已经插着就开始。主线程上调。 */
    fun check(app: Context) {
        if (!Prefs.on(Prefs.WIRED) || running) return
        val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        if (usb.deviceList.values.any { it.vendorId == APPLE }) plugged(app)
    }

    /** 用户点了连接或重试：iPhone 还插着就再走一次有线。返回走没走。主线程上调。 */
    fun retry(app: Context): Boolean {
        if (running) {
            // 刚断开，助手还在还原，这时认不到手机：先记下，还原完再看它在不在
            if (stopped && !again) {
                again = true
                Logs.core("点了连接，等有线收尾")
                switching(SystemClock.uptimeMillis())
            }
            return again
        }
        tried = false
        retries = 0
        power()
        check(app)
        return busy
    }

    private fun plugged(app: Context) {
        if (!Prefs.on(Prefs.WIRED) || busy || tried) return
        val half = Session.state == Session.CONNECTING && !Session.wired
        if (Session.state == Session.CONNECTED || half && Session.stage >= 3) return Logs.core("插上了 iPhone，正在无线投屏，只充电")
        // 无线入口发出去就收不回来，紧接着切有线，手机哪头都不来（2026-12-26 实车）。先等它，不来再走有线
        val rest = if (Bluetooth.offered > 0) Bluetooth.offered + OFFER_MS - SystemClock.uptimeMillis() else 0
        if (rest > 0) {
            Logs.core("插上了 iPhone，无线入口刚发给它，先等 $rest 毫秒")
            waiting = true
            stopped = false
            later = Runnable {
                waiting = false
                check(app)
            }.also { main.postDelayed(it, rest) }
            return
        }
        tried = true
        Bluetooth.giveWay()
        if (half) switching(SystemClock.uptimeMillis())
        start(app, "auto")
    }

    /** 插上线了，在等手机从无线那头来不来。 */
    @Volatile
    private var waiting = false

    @Volatile
    private var later: Runnable? = null

    /** 有线正用着或者正要用，无线不要动。 */
    val busy get() = running || waiting

    /** 同上，但用户已经停下、只剩还原 USB 口的不算。 */
    val active get() = busy && !stopped

    private fun unwait() {
        later?.let { main.removeCallbacks(it) }
        waiting = false
    }

    @Volatile
    var running = false
        private set

    /**
     * 正在连，还没出画面：热点先不起，等连完、没连上或者手机迟迟不来（[lost]）。
     * 两边都要改防火墙，刚上电时一起做，我们的网卡要 3 秒才好，平时 0.3 秒（2026-12-27 实车）。只在主线程写。
     */
    @Volatile
    var connecting = false
        internal set

    private fun settled() {
        if (!connecting) return
        connecting = false
        Hotspot.go()
    }

    /** 助手最后一句给用户看的话。只在主线程读写。 */
    private var tell = ""

    /** 走到第几步：1 插上手机，2 同意切换，3 车机切好，4 认出车机，5 鉴权，6 网络，7 画面。只在主线程读写。 */
    private var step = 0
    private val main = Handler(Looper.getMainLooper())

    // iAP2 会话只在 wired 线程上动
    @Volatile
    private var worker: Handler? = null
    private var session: Iap2Session? = null
    private var peer: LocalSocket? = null
    private var address = ""

    /**
     * 可以把投屏入口给手机了：我们的网卡好了 0.6 秒，手机那头也跟上了。给早了它扑个空就不再来（2026-12-27 实车两次：
     * 早 0.77 秒，和网卡刚好 5 毫秒）。平时还在鉴权就到了，不耽误。只在 wired 线程上读写。
     */
    private var ready = false
    private val tick = Runnable {
        session?.tick(SystemClock.uptimeMillis())
        arm()
    }

    private fun show(line: String) {
        Logs.core("有线 $line")
        if ('※' in line) main.post { tell = line.substringAfter('※').substringBefore('|').trim() }
    }

    private fun reach(n: Int) {
        main.post { if (n > step) step = n }
    }

    /** 手机拿了投屏入口，过了 [LOST_MS] 还没来。它可能锁着，说一声，接着等。 */
    private val lost = Runnable {
        settled()
        if (running && !stopped && step < 6) Session.advise("请解锁 iPhone；还不行就点取消，再点连接")
    }

    /** 连接页显示成正在连有线，从 [since] 开始计时。 */
    private fun switching(since: Long) {
        Session.begin("iPhone", since, true)
        Session.advise("正在切换 USB，先不要拔线")
    }

    /** 投屏那边的进展：手机从网络上连来了、出画面了。 */
    private val onSession = Runnable {
        if (Session.state == Session.CONNECTED) settled()
        if (running) reach(if (Session.state == Session.CONNECTED) 7 else if (Session.state == Session.CONNECTING && Session.stage >= 3) 6 else 0)
    }

    /** 台架上接着电脑试还原：切成接手机的样子（不供电），过几秒再还给 adb。 */
    fun tryHost(): String? = Root.run("( $BIN host $RUN; sleep 6; $BIN restore $RUN ) > /dev/null 2>&1 &")

    /** [mode]：auto 接手机，dry 接着电脑空跑。只在主线程调。 */
    fun start(context: Context, mode: String) {
        if (mode != "dry" && mode != "auto" || running) return
        running = true
        stopped = false
        again = false
        val auto = mode == "auto"
        connecting = auto
        there = false
        tell = "正在启动"
        step = 0
        Session.listen(onSession)
        val app = context.applicationContext
        val sock = File(context.filesDir, "run/wired.sock")
        Thread({
            val t = HandlerThread("wired").apply { start() }
            val h = Handler(t.looper)
            worker = h
            h.post { ready = false }
            try {
                run(sock, mode, h)
            } catch (e: IOException) {
                // 助手做完就挂断，结论它已经说过了
                Logs.v { "有线助手挂断：${e.message}" }
            } finally {
                h.post { end() }
                t.quitSafely()
                sock.delete()
                main.post {
                    running = false             // 在主线程上改：收尾没做完，插拔的通知就不会又开始一轮
                    settled()
                    Session.unlisten(onSession)
                    // 线拔了网络上没有任何动静，投屏那头自己发现不了
                    // 用户自己停的，收尾前就断过了；这会儿投着的可能是无线
                    if (step >= 6 && !stopped) Cast.disconnect("有线断开了")
                    else if (Session.wired && !again) {     // 收尾要几秒，这期间用户可能已经去连无线了
                        if (auto && there && !tried) Session.advise("手机一直掉线，正在自动重连，不用拔线")
                        else if (stopped || step >= 4 && tell != "连接不稳") Session.end()
                        else Session.fail(if (tell.startsWith("正在")) "有线没连上" else tell,
                            "点重试，或把线拔下重新插一次", SystemClock.uptimeMillis())
                    }
                    if (auto) {
                        // 手机还在就接着连有线；系统还没认到它的话，认到时会来通知。
                        // 用户自己停的不接着连，除非他在收尾这几秒里又点了连接
                        if (again) tried = false
                        if (there && !tried) main.post { check(app) }
                        else if (again) {
                            Session.end()
                            Bluetooth.connect("")
                        } else Bluetooth.takeOver(step >= 2 && !stopped)
                    }
                }
                Logs.core("有线结束")
            }
        }, "wired-link").start()
    }

    /** 用户自己停的：不接着去连无线。 */
    @Volatile
    private var stopped = false

    /** 停下以后、还原完以前，用户又点了连接。 */
    @Volatile
    private var again = false

    /** 助手还原完时 iPhone 还在。只在主线程读写。 */
    private var there = false

    /**
     * 停下：助手发现这头不说话了，自己还原，做完才挂断。哪条线程都能调。
     * 只关发的那头：两头都关的话，助手还在还原，这边就当它做完了，[adb] 会和它抢着切口子（2026-12-25 台架）。
     */
    fun stop() {
        stopped = true
        again = false
        unwait()
        worker?.post { end() }
        try {
            peer?.shutdownOutput()
        } catch (e: IOException) {
        }
    }

    /**
     * 把 USB 口切到 adb。有线正用着就先停下，等助手还原完：两头一起切，口子会停在供电的状态，
     * 这时插上电脑就是两边对着供电（2026-12-25 台架，内核报过流）。会等，不要在主线程调。
     */
    fun adb(): String? {
        if (busy) stop()
        for (i in 0 until 100) if (running) Thread.sleep(200)
        if (running) return "有线还没停下来"
        // 插手机没反应时，靠这一行分清是口子没电还是没认到手机
        Logs.core("切到 adb 之前：供电 ${sys(VBUS)}，选择 ${sys(SEL)}，主机总线 ${sys("bus/usb/devices/usb1/power/runtime_status")}")
        return Root.adb()
    }

    @Volatile
    private var looking = false

    /**
     * 口子没电就把电打开。过流以后系统把供电关了，不会自己再开，插什么都没有反应，以前只有点「打开 adb」或重启才好
     * （台架上四次；2026-12-28 那次是拔了电脑线 10 秒后内核报过流，之后插 iPhone 没反应）。
     * 界面回到前面、用户点连接或重试时看一眼。我们自己正在切换时不看：那时断电是有意的。
     * 要读文件、跑 root 命令，自己起一条线程，看完就退。
     */
    fun power() {
        if (!Prefs.on(Prefs.WIRED) || busy || looking) return
        looking = true
        Thread({
            try {
                repower()
            } finally {
                looking = false
            }
        }, "usb-power").start()
    }

    /** 只在口子是接手机的样子（选择是 0）时开：切成 adb 时是电脑在供电，两边对着供电就是过流。返回开了没有。 */
    internal fun repower(read: (String) -> String = ::sys, run: (String) -> String? = Root::run): Boolean {
        if (read(SEL) != "0" || read(VBUS) != "0") return false
        // 命令里再看一遍：这中间可能刚好切成了 adb
        val why = run("[ \"$(cat /sys/$SEL)\" = 0 ] && echo 1 > /sys/$VBUS")
        if (why == null) Logs.warn("USB 口没有供电，重新打开了（多半是过流后被系统关掉的）") else Logs.warn("USB 口没有供电，没能打开：$why")
        return why == null
    }

    private const val SEL = "class/gpio/gpio34/value"
    private const val VBUS = "class/gpio/gpio111/value"

    private fun sys(path: String) = try {
        java.io.File("/sys/$path").readText().trim()
    } catch (e: java.io.IOException) {
        "无"
    }

    private fun run(sock: File, mode: String, h: Handler) {
        sock.parentFile?.mkdirs()
        sock.delete()
        val holder = LocalSocket()
        holder.bind(LocalSocketAddress(sock.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(holder.fileDescriptor)
        try {
            // 助手自己崩了，后面那条 restore 兜底；auto 自己有父进程兜底
            val then = if (mode == "auto") "" else "; $BIN restore $RUN"
            val problem = Root.run("( $BIN $mode $RUN$then ) > /dev/null 2>&1 &")
            if (problem != null) return show("※ 起不来|$problem")
            server.accept().use { c ->
                peer = c
                val input = DataInputStream(c.inputStream.buffered(4096))
                var since = 0L
                while (true) {
                    val type = input.readUnsignedByte()
                    val size = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
                    val b = ByteArray(size)
                    input.readFully(b)
                    when (type.toChar()) {
                        'L' -> show(String(b))
                        'P' -> {
                            val n = b[0].toInt()
                            reach(n)
                            // 开始切换了
                            if (n == 1) {
                                since = SystemClock.uptimeMillis()
                                main.post { if (Session.state != Session.CONNECTING) switching(since) }
                            }
                            if (n == 2) main.post {
                                // 用户点了连接、在等收尾的，已经从点的时候计着了，接着计
                                val from = if (Session.wired && Session.state == Session.CONNECTING) Session.startedAt else since
                                Link.yieldToWired()
                                switching(from)
                            }
                        }
                        // 线拔了网络上没有动静。口子还原还要几秒，不等它
                        'G' -> main.post { Cast.disconnect("有线断开了") }
                        'H' -> main.post {
                            there = b[0].toInt() != 0
                            left(there)
                        }
                        'N' -> {
                            address = String(b).substringAfter(' ')
                            h.post { ready = false }        // 换了一块新网卡
                        }
                        'R' -> h.post {
                            ready = true
                            session?.hotspot(true, SystemClock.uptimeMillis())
                            arm()
                        }
                        'E' -> h.post { if (b[0].toInt() != 0) begin(c) else end() }
                        'I' -> h.post {
                            session?.onBytes(b, 0, b.size, SystemClock.uptimeMillis())
                            arm()
                        }
                    }
                }
            }
        } finally {
            peer = null
            server.close()
            holder.close()
        }
    }

    /** 手机启用了设备，但投屏的身份还没加载好，开场欠着。刚上电时会碰到。只在 wired 线程上读写。 */
    private var owed: LocalSocket? = null

    /** 投屏的身份加载好了：欠着的开场补上，不然手机等不到，助手 5 秒后会当成没认出、断电重来（2026-12-27 实车）。哪条线程都能调。 */
    fun proceed() {
        worker?.post {
            val c = owed ?: return@post
            show("投屏准备好了，补发开场")
            begin(c)
        }
    }

    private fun begin(c: LocalSocket) {
        end()
        val cfg = Cast.iapWired(NCM_INTERFACE, address)
        if (cfg == null) {
            owed = c
            return show("投屏还没准备好，等它好了再开场")
        }
        val now = SystemClock.uptimeMillis()
        session = Iap2Session(cfg, Chip.mfi, Io(c)).also {
            it.hotspot(ready, now)
            it.start(now)
        }
        arm()
    }

    /** 投屏起来了：手机在这之前报过的曲目、导航、电话补给它。哪条线程都能调。 */
    fun replay() {
        if (running) worker?.post {
            val s = session ?: return@post
            Cast.onTrack(s)
            Cast.onRoute(s)
            if (s.call != Iap2Session.NO_CALL) Cast.onCall(s)
        }
    }

    private fun end() {
        main.removeCallbacks(lost)
        owed = null
        session?.close()
        session = null
        worker?.removeCallbacks(tick)
    }

    private fun arm() {
        val h = worker ?: return
        h.removeCallbacks(tick)
        val at = session?.nextDeadline() ?: return
        if (at != Long.MAX_VALUE) h.postAtTime(tick, at)
    }

    private class Io(private val c: LocalSocket) : Iap2Session.Io {
        override fun write(buf: ByteArray, len: Int) {
            try {
                c.outputStream.write(buf, 0, len)
            } catch (e: IOException) {
                Logs.warn("有线 iAP2 写不出去：${e.message}")
            }
        }

        override fun onStage(stage: Int) {
            val now = SystemClock.uptimeMillis()
            when (stage) {
                Iap2Session.LINK -> {
                    show("iAP2 链路建立")
                    main.post { Session.reach(0, now) }
                }
                Iap2Session.AUTHENTICATED -> {
                    show("鉴权通过")
                    reach(5)
                    main.post { Session.reach(1, now) }
                }
                Iap2Session.STARTED -> {
                    show("已告诉手机投屏入口 $address")
                    main.postDelayed(lost, LOST_MS)
                }
            }
        }

        // 有线时手机不开投屏隧道（2026-12-25 台架，44 次一次都没开），曲目、导航、电话都从这条来。
        // 没在投屏时不转，免得断开以后又写到仪表和 HUD 上；投屏起来时由 [replay] 补
        override fun onTrack(s: Iap2Session) { if (Cast.live) Cast.onTrack(s) }
        override fun onRoute(s: Iap2Session) { if (Cast.live) Cast.onRoute(s) }
        override fun onCall(s: Iap2Session) { if (Cast.live) Cast.onCall(s) }
        override fun onArtwork(id: Int, data: ByteArray) { if (Cast.live) Cast.onArtwork(id, data) }

        override fun onClosed(reason: String) {
            show("※ 连接断了|$reason")
            main.post {
                settled()
                Session.fail("有线连接断了", reason, SystemClock.uptimeMillis())
            }
        }

        override fun log(msg: String) = show(msg)
    }
}
