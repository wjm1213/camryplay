package com.camry.play

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import com.camry.play.carplay.Iap2Session
import java.util.ArrayDeque
import java.io.File
import java.io.IOException

/**
 * 蓝牙。用车机原厂的蓝牙栈，我们只做两件事：
 * 启动时替蓝牙服务把它漏掉的「串口回调」补登记上（[register]），然后在手机的 iAP2 串口上收发数据。
 *
 * 都在自己的一条线程（bt）上做；回调来自 binder 线程，转到这条线程上再处理。
 */
internal object Bluetooth : IBinder.DeathRecipient {
    private const val SERVICE = "jp.pioneer.ceam.Blueforce.manage"
    private const val RUN = "/data/data/" + BuildConfig.APPLICATION_ID + "/files/run"
    private const val BTREG = "/data/data/" + BuildConfig.APPLICATION_ID + "/lib/libbtreg.so"

    /**
     * 补登记。结果那一行写在运行目录里（root 通道只带得回成没成功）。
     * 这个小程序自己会核对固件、已经登记过就什么都不做，所以每次启动都跑。
     */
    internal const val REGISTER = "cd $RUN || exit 1; $BTREG > btreg.txt 2> /dev/null; r=\$?; chmod 644 btreg.txt; exit \$r"

    /** 外面的东西，测试时换成假的。 */
    internal interface Outside {
        fun root(cmd: String): String?
        fun service(): IBinder?
    }

    internal var outside: Outside = object : Outside {
        override fun root(cmd: String) = Root.run(cmd)
        override fun service(): IBinder? = try {
            Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java).invoke(null, SERVICE) as? IBinder
        } catch (e: Exception) {
            null
        }
    }

    /** 给调试页看：第一个字符 + 正常、- 异常、? 还没做。 */
    @Volatile var state = "?未启动"; private set

    @Volatile
    private var bt: Handler? = null
    private lateinit var app: Context
    private var service: IBinder? = null
    private var retries = 0

    /** 现在这个蓝牙服务进程里，串口回调补登记上了没有。 */
    private var registered = false

    /** app 启动时在主线程调一次。 */
    fun start(context: Context) {
        app = context.applicationContext
        val t = HandlerThread("bt")
        t.start()
        bt = Handler(t.looper).also { it.post(::attach) }
        // 热点那边可能比我们先看到系统 Wi-Fi 没开、已经把 [Hotspot.started] 置上了：补叫一次，别把那次 proceed 丢了
        proceed()
    }

    /** 找到蓝牙服务，补登记，盯着它是不是重启了。 */
    private fun attach() {
        val s = outside.service()
        if (s == null) {
            // 蓝牙服务刚重启时会有一小会儿找不到：隔一会儿再找，找几次就不找了
            state = "-找不到蓝牙服务"
            if (retries++ < 5) bt?.postDelayed(::attach, 1000L shl retries) else Logs.warn("找不到蓝牙服务，蓝牙用不了")
            return
        }
        retries = 0
        service = s
        try {
            s.linkToDeath(this, 0)
        } catch (e: RemoteException) {
            bt?.postDelayed(::attach, 1000)
            return
        }
        // 服务刚重启时它的蓝牙库还没初始化，这时补不上：照样去当它的客户端等通知，连串口之前再补（[dialNow]）
        val problem = enlist()
        if (problem != null) Logs.warn("蓝牙串口回调还没补上：$problem")
        join()
    }

    /** 补登记。登记过了就什么都不做。null 是登记在了，否则是原因。 */
    private fun enlist(): String? {
        if (registered) return null
        val problem = register(File(app.filesDir, "run"), outside)
        registered = problem == null
        state = if (problem == null) "+串口回调已登记" else "-$problem"
        return problem
    }

    // ---------------------------------------------------------------- 和蓝牙服务说话

    /**
     * 蓝牙服务的接口名（和服务名是同一个）、它回调我们用的接口名、我们报给它的客户端编号。
     * 编号 0 是车机自己的主客户端、8 是它留给第 8 个串口的专用接收方，都不能用。
     */
    private const val NOTIFY = "jp.pioneer.ceam.Bluenotify.manage"
    private const val CLIENT = 9

    // 调用编号。照蓝牙服务实际分发的编号写，挨着的编号里有清空配对、重置蓝牙这类调用，不能凭规律推。
    private const val JOIN = 1
    private const val ADDRESS = 16
    private const val HANDSFREE = 27            // 给的是电话连接的编号，不是手机编号，见 [here]
    private const val AUTO_CONNECT = 43         // 车机自己的定时重连：没在跑就开起来，马上试一次
    private const val SPP_CONNECTED = 53
    private const val GET_SPP_APPLE = 62
    private const val DEVICE_CONNECT = 63
    private const val DEVICE_DISCONNECT = 64
    private const val DEVICE_CONNECTED = 65
    private const val DEVICE_ADDRESS = 74
    private const val DEVICE_NAME = 75
    private const val DEVICE_HANDSFREE = 76
    private const val DEVICE_PROFILES = 80
    private const val DEVICE_SETTING = 81
    private const val COMMAND = 157
    private const val DEVICE_TYPE = 104
    private const val CONNECT_PROFILE = 100

    /**
     * 「要用的服务」里串口的那几位，和我们加上去的那一位。
     *
     * 加哪一位有讲究。串口连上以后蓝牙服务会把这几位广播出去，原厂的 connectmanager 收到后按位去调各自的处理对象：
     * 0x10 那一位的对象在这台车机上是空的，它一调就崩（每次开机第一次连接崩一次，实测）；它崩了以后 vold 手里那条
     * 连接成了死连接，vold 不会放掉它，从此空转到重启，连带系统日志每小时往盘上写约 1.5 GB。
     * 0x20、0x40 有处理对象，会牵出原厂的别的功能。0x80 它不认识，只记一行日志就返回，所以用 0x80。
     */
    private const val SERIAL_BITS = 0xf0
    private const val SERIAL_BIT = 0x80

    /** 手机「要用的服务」里电话和音乐这两位。 */
    private const val PHONE_AND_MUSIC = 3

    /** 我们加过的位：0x10 是最早的版本用的。别的手机上留着这两位，就是以前借了没还上的。 */
    private const val OURS = 0x90
    private const val APPLE = 1
    private const val OTHER = 2                 // 不是苹果手机；0 是车机还没认出来

    /**
     * 为了连串口去改手机「要用的服务」。这个设定存在车机的蓝牙数据库里，是持久的改动，所以用完改回去。
     * 用户 2026-12-21 批准了这个做法。
     */
    private const val BORROW = true
    private const val PORT_CONNECT = 133
    private const val PORT_STATUS = 134
    private const val PORT_DISCONNECT = 135
    private const val PORT_WRITE = 136
    private const val PORT_ADDRESS = 140
    private const val PORT_CONNECTABLE = 141
    private const val PAIRED = 153

    /** 调用没发出去，或者服务没按格式回。 */
    private const val BROKEN = Int.MIN_VALUE

    /** 一次调用：请求里接口名后面的内容由 [fill] 写；回的第一个数是结果码（0 是成功），后面的由 [read] 读。 */
    private inline fun call(code: Int, fill: (Parcel) -> Unit, read: (Parcel) -> Unit): Int {
        val s = service ?: return BROKEN
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE)
            fill(data)
            if (!s.transact(code, data, reply, 0) || reply.dataAvail() < 4) return BROKEN
            val ret = reply.readInt()
            if (ret == 0) read(reply)
            return ret
        } catch (e: RemoteException) {
            return BROKEN
        } catch (e: RuntimeException) {
            return BROKEN
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun number(code: Int, arg: Int = NONE): Int {
        var v = BROKEN
        call(code, { if (arg != NONE) it.writeInt(arg) }) { v = it.readInt() }
        return v
    }

    private fun text(code: Int, arg: Int = NONE): String {
        var v = ""
        call(code, { if (arg != NONE) it.writeInt(arg) }) { v = string8(it) }
        return v
    }

    private const val NONE = Int.MIN_VALUE + 1
    private const val UNSET = Int.MIN_VALUE + 2

    /**
     * 单次事件处理用的配对槽位快照：只在 bt 线程上创建和使用，不跨消息、不跨蓝牙服务重启保留。
     * 最多按 [DEVICE_ADDRESS] 扫一遍 1..[DEVICES] 找出非空槽位，其余属性按需查并缓存。
     */
    private class SlotSnapshot {
        private var scanned = false
        private val addresses = arrayOfNulls<String>(DEVICES + 1)
        private val occupiedSlots = ArrayList<Int>(4)
        private val types = IntArray(DEVICES + 1) { UNSET }
        private val names = arrayOfNulls<String>(DEVICES + 1)
        private val handsfrees = IntArray(DEVICES + 1) { UNSET }
        private val connected = IntArray(DEVICES + 1) { UNSET }
        private val settings = IntArray(DEVICES + 1) { UNSET }
        private var handsfreeLine = UNSET

        fun address(dev: Int): String {
            if (dev !in 1..DEVICES) return text(DEVICE_ADDRESS, dev)
            addresses[dev]?.let { return it }
            return text(DEVICE_ADDRESS, dev).also { addresses[dev] = it }
        }

        fun occupied(): List<Int> {
            if (!scanned) {
                scanned = true
                for (dev in 1..DEVICES) {
                    val a = addresses[dev] ?: text(DEVICE_ADDRESS, dev).also { addresses[dev] = it }
                    if (a.isNotEmpty()) occupiedSlots.add(dev)
                }
            }
            return occupiedSlots
        }

        fun type(dev: Int): Int {
            if (dev !in 1..DEVICES) return command(DEVICE_TYPE, dev)
            val v = types[dev]
            if (v != UNSET) return v
            return command(DEVICE_TYPE, dev).also { types[dev] = it }
        }

        fun name(dev: Int): String {
            if (dev !in 1..DEVICES) return text(DEVICE_NAME, dev)
            names[dev]?.let { return it }
            return text(DEVICE_NAME, dev).also { names[dev] = it }
        }

        fun handsfree(dev: Int): Int {
            if (dev !in 1..DEVICES) return number(DEVICE_HANDSFREE, dev)
            val v = handsfrees[dev]
            if (v != UNSET) return v
            return number(DEVICE_HANDSFREE, dev).also { handsfrees[dev] = it }
        }

        fun connected(dev: Int): Int {
            if (dev !in 1..DEVICES) return number(DEVICE_CONNECTED, dev)
            val v = connected[dev]
            if (v != UNSET) return v
            return number(DEVICE_CONNECTED, dev).also { connected[dev] = it }
        }

        fun setting(dev: Int): Int {
            if (dev !in 1..DEVICES) return number(DEVICE_SETTING, dev)
            val v = settings[dev]
            if (v != UNSET) return v
            return number(DEVICE_SETTING, dev).also { settings[dev] = it }
        }

        fun handsfreeLine(): Int {
            if (handsfreeLine != UNSET) return handsfreeLine
            return number(HANDSFREE).also { handsfreeLine = it }
        }

        fun invalidateSettings() {
            settings.fill(UNSET)
        }

        fun updateSetting(dev: Int, value: Int) {
            settings.fill(UNSET)
            if (dev in 1..DEVICES) settings[dev] = value
        }
    }

    /**
     * 「扩展命令」那个调用：命令号后面跟参数，回的只有结果本身，出错是整个调用失败。
     * 返回它回的那个数；没回东西（只是去做一件事的命令）算 0。
     */
    private fun command(cmd: Int, arg: Int, arg2: Int = NONE): Int {
        val s = service ?: return BROKEN
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE)
            data.writeInt(cmd)
            data.writeInt(arg)
            if (arg2 != NONE) data.writeInt(arg2)
            if (!s.transact(COMMAND, data, reply, 0)) return BROKEN
            return if (reply.dataAvail() >= 4) reply.readInt() else 0
        } catch (e: RemoteException) {
            return BROKEN
        } catch (e: RuntimeException) {
            return BROKEN
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** 蓝牙服务的字符串：字节数，然后是内容加一个结尾的 0，补齐到 4 的倍数。空串只有一个 0。 */
    internal fun string8(p: Parcel): String {
        val n = p.readInt()
        if (n <= 0 || n > 4096) return ""
        val bytes = ByteArray((n + 4) / 4 * 4)
        for (i in bytes.indices step 4) {
            val w = p.readInt()
            for (k in 0 until 4) bytes[i + k] = (w shr 8 * k).toByte()
        }
        return String(bytes, 0, n)
    }

    /** 蓝牙服务通知我们用的 binder。它调过来在 binder 线程上，这里只把内容取出来，转到 bt 线程。 */
    private val notify = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < 1 || code > 17) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(NOTIFY)
            if (code == 17) return true                       // 它问串口连接结果要不要同步，不用答
            val msg = data.readInt()
            val n = IntArray(5)
            var text = ""
            var bytes: ByteArray? = null
            when (code) {
                1, 2, 3 -> for (i in 0 until code) n[i] = data.readInt()
                4 -> for (i in 0 until 5) n[i] = data.readInt()
                5 -> {
                    n[0] = data.readInt()
                    bytes = data.readStrongBinder()?.let { Shared.read(it) }
                }
                6 -> text = string8(data)
                7 -> {
                    n[0] = data.readInt()
                    text = string8(data)
                }
                16 -> {
                    n[0] = data.readInt()
                    bytes = data.createByteArray()
                }
                else -> return true                           // 电话本、通话这些，用不上
            }
            bt?.post { event(msg, n, text, bytes) }
            return true
        }
    }

    /** 配对表还是空的：上电时可能是车机还没读出来，读出来了会来通知（[BONDS]），那时再 [greet]。 */
    private var blank = true

    /** 把我们登记成蓝牙服务的一个客户端，然后看一眼现在的状态。 */
    private fun join() {
        blank = true
        val ret = call(JOIN, { it.writeInt(Process.myPid()); it.writeStrongBinder(notify); it.writeInt(CLIENT) }) {}
        if (ret != 0) {
            state = "-蓝牙服务不收我们（$ret）"
            Logs.warn("登记成蓝牙服务的客户端没成功：$ret")
            return
        }
        address()
        Logs.core("蓝牙已接上，车机地址 ${Cast.bluetooth}")
        // 蓝牙库还没初始化时什么都问不到，等它起来以后的通知
        if (!registered) return
        look()
        val slots = SlotSnapshot()
        greet(last(slots), slots)
    }

    /** 收拾上次留下的，然后去连手机：已经连着车机的直接连串口，没有就叫车机去连地址是 [address] 的那台。 */
    private fun greet(address: String, slots: SlotSnapshot = SlotSnapshot()) {
        // 上次没来得及收的：还连着的串口、没改回去的设定
        val closing = leftover()
        giveBack(slots)
        // 投屏中蓝牙服务死了又起来：不去连手机，等投屏结束（[rejoin]）。不然连上又断开，有的车一断服务又死，没完没了
        if (casting) {
            phones(slots)
            near = if (parted > 0 && !blank) parted else here(slots)     // 它自己连回来时不当成新来的手机去连串口
            return
        }
        // 上次投屏断开了蓝牙电话，没来得及连回去
        val left = Undo.of(app).noted(Undo.PARTED)
        queue(if (left > 0) left else device(address, slots), slots)
        if (left > 0) reconnect(left, slots)
        phones(slots)
        // 手机可能早就连着了。串口正在断的话等它断了（[PORT_DOWN]）再连
        near = here(slots)
        if (!Prefs.on(Prefs.AUTO_CONNECT)) return
        if (near <= 0) {
            // 手机还没连上：车机自己的重连每 10 秒才试一次，刚上电时要白等几秒，现在就叫它去连上次那台（上面还设定时已经叫过的不用）
            if (left <= 0 && !wary && paging == 0) device(address, slots).let { if (it > 0) page(it, slots) }
            return
        }
        if (closing) {
            dialing(true)
            again = true
        } else {
            dial(false, slots)
        }
    }

    /** 读一遍车机的蓝牙地址。蓝牙还没起来时读不到，留着原来的。 */
    private fun address() {
        val a = text(ADDRESS)
        if (a.isNotEmpty()) Cast.bluetooth = a
    }

    /** 现在的状态记进详细日志。 */
    private fun look() {
        if (!Logs.verbose) return
        Logs.v { "蓝牙：苹果串口开关 ${number(GET_SPP_APPLE)}，有串口连着 ${number(SPP_CONNECTED)}，串口可连 ${number(PORT_CONNECTABLE)}，电话那一路 ${number(HANDSFREE)}，是手机 ${here()}" }
        for (port in 0..8) {
            val st = number(PORT_STATUS, port)
            Logs.v { "蓝牙：串口 $port 状态 $st 对方 ${text(PORT_ADDRESS, port)}" }
        }
        call(PAIRED, {}) { r ->
            for (i in 0 until 9) {
                val a = string8(r)
                val b = string8(r)
                val c = r.readInt()
                if (a.isNotEmpty() || b.isNotEmpty()) Logs.v { "蓝牙：配对表 $i：$a / $b / $c" }
            }
        }
        for (dev in 1..6) {
            val name = text(DEVICE_NAME, dev)
            if (name.isEmpty()) continue
            Logs.v { "蓝牙：手机 $dev $name ${text(DEVICE_ADDRESS, dev)} 连着 ${number(DEVICE_CONNECTED, dev)} 连着的服务 ${number(DEVICE_PROFILES, dev)} 设定要用的服务 ${number(DEVICE_SETTING, dev)} 类型 ${command(DEVICE_TYPE, dev)}" }
        }
    }

    // 通知的编号
    private const val DEVICE_UP = 0xcf
    private const val DEVICE_DOWN = 0xd1
    private const val MUSIC = 0x19a             // 蓝牙音乐放到哪了：这首歌多长、放到第几秒、1 在放 2 暂停
    private const val DATA = 0x1f4
    private const val PORT_UP = 0x1f6
    private const val PORT_DOWN = 0x1f7
    private const val WRITTEN = 0x1f8
    private const val BONDS = 0x69

    /** 串口状态里「连着」的那个值。 */
    private const val CONNECTED = 1

    /** 手机的编号从 1 起，蓝牙服务最多认这么多。 */
    private const val DEVICES = 35

    /** 车机去连手机的 iAP2 串口时用的端口号：蓝牙服务的端口表里第 0 个是苹果的那个服务。 */
    private const val APPLE_PORT = 0

    private fun event(msg: Int, n: IntArray, text: String, bytes: ByteArray?) {
        if (msg != DATA) Logs.v { "蓝牙通知 0x${Integer.toHexString(msg)}：${n.joinToString(" ")} $text" }
        when (msg) {
            // 手机连上了车机：这时去连它的串口
            // 这条通知不只在这时来：车机自己去连手机没连上、只连上音乐那一路、我们改它的服务设定，都会来一条。
            // 所以不看通知里的数，去问电话那一路现在连着谁，只认「从没连着变成连着」
            DEVICE_UP -> {
                val slots = SlotSnapshot()
                val now = here(slots)
                if (now > 0) {
                    others.clear()
                    paged(0)
                } else if (n[1] < 0) {
                    missing(n[0], slots)
                }
                // 投屏时又连上了：再断开。用户点了要连的那台不拦
                if (now > 0 && casting && calling == 0 && Prefs.on(Prefs.STAY_CUT)) {
                    near = now
                    phones(slots)
                    bt?.removeCallbacks(cut)
                    bt?.postDelayed(cut, CUT_MS)
                    return
                }
                // 蓝牙电话是我们断开的：手机还在
                val up = if (now == 0 && parted > 0) near else now
                // 用户点了叫车机去连的那台：连上了就接着连串口，关着「自动连接」也一样
                val asked = up > 0 && up == calling
                if (asked) calling(0)
                if (up != near || asked || redial && now > 0) {
                    near = up
                    redial = false
                    phones(slots)
                    if (asked || Prefs.on(Prefs.AUTO_CONNECT)) dial(asked, slots)
                    else if (port < 0 && !dialing) giveBack(slots)    // 串口没断不能改回去，改了就断不掉
                }
                if (calling > 0 && n[0] == calling && n[1] < 0) missed("没找到手机，看看它的蓝牙开了没有")
            }
            MUSIC -> playing = n[2] == 1
            DEVICE_DOWN -> {
                playing = false
                if (n[0] == resuming) {
                    resuming = 0
                    if (casting && SystemClock.uptimeMillis() - cutAt < RESUME_MS) bt?.postDelayed({ if (casting) playOn() }, PLAY_MS)
                }
                val slots = SlotSnapshot()
                if (parted == 0) near = here(slots)
                phones(slots)
                if ((dialing || wanted) && near == 0) closed("手机的蓝牙断开了", slots)
            }
            // 刚配对了新手机也会来，所以只叫上次投屏的那台，不去碰正在配对的
            BONDS -> {
                val slots = SlotSnapshot()
                if (blank && near == 0 && port < 0 && !dialing) greet(Prefs.lastPhone, slots) else phones(slots)
            }
            // 串口连接的结果：第一个数是端口，第二个 0 是连上了
            PORT_UP -> if (n[1] == 0) opened(n[0]) else closed("手机没有接（${n[1]}）")
            PORT_DOWN -> if (again && port < 0 && n[0] == APPLE_PORT) {
                again = false
                dialing(false)
                dial(false)
            } else if (n[0] == port) {
                closed("串口断了")
            }
            DATA -> if (n[0] == port && bytes != null) {
                Logs.v { "蓝牙串口收到 ${bytes.size} 字节：" + bytes.take(24).joinToString("") { "%02x".format(it) } }
                session?.onBytes(bytes, 0, bytes.size, SystemClock.uptimeMillis())
                arm()
            }
            // 一次写完成了：那块内存蓝牙服务已经用完
            WRITTEN -> sent.poll()?.close()
        }
    }

    // ---------------------------------------------------------------- 手机的 iAP2 串口（都在 bt 线程上）

    private val main = Handler(android.os.Looper.getMainLooper())
    private var port = -1
    private var session: Iap2Session? = null

    /** 正在连串口（或者在等旧串口断开好接着连），结果还没来。只用 [dialing] 那个函数改。 */
    private var dialing = false

    /** 上一次发起串口连接的时刻。 */
    private var dialedAt = NEVER

    /**
     * 去连串口以后蓝牙服务跟着就死了：不再自动去连，直到用户自己点连接。
     * 服务重启后手机往往会自己连回来，接着自动去连就可能一遍遍把它弄死，车机的蓝牙电话和音乐也跟着用不了。
     */
    private var wary = false

    /** 用户点了连接，车机正在去连的那台手机的编号，没有是 0。只用 [calling] 那个函数改。 */
    private var calling = 0

    /** 蓝牙连着车机的那台手机的编号，没有是 0。 */
    private var near = 0

    /** 用户点了连接，但热点还没开始起（多半是系统 Wi-Fi 还没开好）：正等着，好了就去连。只用 [wanting] 改。 */
    private var wanted = false

    /** 热点还没起来用户就取消了：热点这次起来以后不自己去连。 */
    private var cancelled = false

    /** 正等上次留下的串口断开，断了要接着连。 */
    private var again = false

    /** 交给蓝牙服务、它还没用完的内存块，按写的顺序。 */
    private val sent = ArrayDeque<Shared.Block>()
    private val tick = Runnable {
        session?.tick(SystemClock.uptimeMillis())
        arm()
    }

    private const val NEVER = Long.MIN_VALUE / 2

    /**
     * 串口连接的结果正常不到 1 秒就来，等这么久还没有就不等了。
     * 手机不应答时车机自己要等 15 秒多才放弃，这之前再连它只回「忙」，所以要比它长。
     */
    private const val DIAL_MS = 20_000L

    /** 连串口以后这么久以内蓝牙服务死了，就当是连串口引起的。 */
    private const val BLAME_MS = 30_000L

    private val late = Runnable { closed("等了 ${DIAL_MS / 1000} 秒没有结果") }

    private fun dialing(on: Boolean) {
        dialing = on
        Hotspot.dialing(on)
        bt?.removeCallbacks(late)
        if (on) bt?.postDelayed(late, DIAL_MS)
    }

    /** 热点还没开始起、投屏还没准备好时 [dialNow] 给的原因：不是失败，等一等再连。 */
    private const val LATER = "热点还没起来"

    /** 等热点最多等这么久：用户点了连接在等，或者手机已经连上串口、在等热点的名称和密码。 */
    private const val HOTSPOT_MS = 15_000L

    private val overdue = Runnable { noHotspot("看看车机的 Wi-Fi 开了没有，然后重试") }

    private fun wanting(on: Boolean, slots: SlotSnapshot = SlotSnapshot()) {
        if (on == wanted) return
        wanted = on
        bt?.removeCallbacks(overdue)
        if (!on) return
        bt?.postDelayed(overdue, HOTSPOT_MS)
        found(near, slots)
    }

    /** 界面上开始计时：在连 [dev] 这台手机。 */
    private fun found(dev: Int, slots: SlotSnapshot = SlotSnapshot()) {
        val name = slots.name(dev).ifEmpty { "iPhone" }
        val now = SystemClock.uptimeMillis()
        main.post { Session.found(name, now) }
    }

    /** 热点起不来或者等太久了：不让手机和用户接着等。 */
    private fun noHotspot(why: String) {
        wanting(false)
        Logs.warn("不等热点了：$why")
        tell(why, "车机热点没起来", 2)
        hangUp("热点没起来，不让手机再等")
    }

    // 投屏时手机的电话走 CarPlay。蓝牙电话还连着的话，来电时原厂的电话界面会盖住整个屏幕，所以投屏期间断开它。
    // 断的是整台手机，音乐那一路也断，投屏结束再连回来。只断一路的命令（101）回成功但什么都不做；而且只剩音乐连着时，
    // 车机不肯再去连这台手机（回 -108），电话就连不回来了。都是实测。
    // 0.1.7～0.1.22 是留着串口、把设定改成只剩串口：重开 app 快两三秒，但设定是持久的，app 没了蓝牙电话就一直连不上，
    // 逻辑也复杂。用户 2026-12-23 要求改回整个断开。

    /** 投屏期间断开了蓝牙电话的那台手机的编号，没有是 0。 */
    private var parted = 0

    /** app 上次留下的串口还连着就断开它，回答是不是正在断。要在改回设定之前：去掉了串口那一位就断不掉了。 */
    private fun leftover(): Boolean {
        if (number(PORT_STATUS, APPLE_PORT) != CONNECTED) return false
        val r = call(PORT_DISCONNECT, { it.writeInt(APPLE_PORT) }) {}
        Logs.v { "蓝牙：上次留下的串口还连着，断开它，结果 $r" }
        return r == 0
    }

    /** 热点重起好了要去连手机，可是它的蓝牙电话还没连回来：连回来了就去连。 */
    private var redial = false

    /** 出了画面、投屏还没结束。 */
    private var casting = false

    /**
     * 手机连上以后等这么久再断：几路服务是一路一路连的，每一路都会来通知，等它们连完，合成一次。
     * 手机要是不停地连回来，这也限住了我们断的快慢。
     */
    private const val CUT_MS = 1000L

    /**
     * 有的车一断开手机，蓝牙服务就跟着死（一台车 18 次断开死了 18 次，多数在 1 秒左右，最慢 2.6 秒；
     * 别的车没有）。原因是蓝牙库的一处漏洞，btreg 已经在内存里补上；这里防的是没补上、或者还有别的死法。断开后这么久之内死的算是断开弄的，这次投屏不再断。
     */
    private const val FATAL_MS = 5000L

    /** 上一次断开手机的时刻。 */
    private var cutAt = NEVER

    /** 这次投屏里断开手机把蓝牙服务弄死过。 */
    private var fragile = false

    /** 断开手机的蓝牙电话。先记一笔：app 没了的话下次启动时连回去。 */
    private val cut = Runnable {
        val dev = here()
        if (!casting || dev <= 0) return@Runnable
        if (fragile) {
            Logs.core("这次投屏断开手机时蓝牙服务死过，不再断")
            return@Runnable
        }
        cut(dev)
    }

    private fun cut(dev: Int) {
        // 已经断开过一台的，记录留给它：投屏结束要连回来的是它
        if (parted == 0) {
            if (!Undo.of(app).note(Undo.PARTED, dev)) return
            parted = dev
        }
        cutAt = SystemClock.uptimeMillis()
        val r = call(DEVICE_DISCONNECT, { it.writeInt(dev) }) {}
        Logs.core("投屏期间断开手机的蓝牙电话和音乐，结果 $r")
        if (r != 0 && parted == dev) {
            parted = 0
            Undo.of(app).done(Undo.PARTED)
        }
    }

    /** 出画面了：断开手机的蓝牙电话。哪条线程都能调。 */
    fun part() {
        bt?.post {
            casting = true
            others.clear()
            if (parted == 0) cut.run()
        }
    }

    /**
     * 从原厂蓝牙音乐回到了 iPhone 投屏：投屏的那台蓝牙还连着就断开一次，不然它可能还把声音往蓝牙送。
     * 不看「断开蓝牙」开关，之后它自己再连上照旧不管。哪条线程都能调。
     * 蓝牙一断 iPhone 会暂停，所以刚才在放的，断开以后叫它接着放（[playOn]）；本来就暂停着的不动。
     * 在不在放要现在就记：换了音源约 1 秒后车机会叫蓝牙那头暂停（2026-12-28 朋友的日志）。
     */
    fun back() {
        bt?.post {
            val was = playing
            bt?.postDelayed({
                if (!casting || fragile || calling != 0) return@postDelayed
                val slots = SlotSnapshot()
                var dev = if (parted > 0) parted else here(slots)
                if (dev <= 0) dev = device(Prefs.lastPhone, slots)      // 只连着音乐
                if (dev <= 0 || slots.connected(dev) != 1) return@postDelayed
                resuming = if (was) dev else 0
                cut(dev)
            }, CUT_MS)
        }
    }

    /** 蓝牙音乐正在放，见 [MUSIC]。 */
    private var playing = false

    /** 等这台手机的蓝牙真断开了，叫它接着放。0 是不用。 */
    private var resuming = 0

    /** 断开的命令发出去以后，这么久还没断开就不管了。 */
    private const val RESUME_MS = 5000L

    /** 蓝牙断开以后隔一下再叫手机放：等它先暂停、把声音转到投屏上。 */
    private const val PLAY_MS = 500L

    /** 叫手机接着放。测试里换成假的。 */
    internal var playOn: () -> Unit = Cast::playOn

    /** 「断开蓝牙」拨动了：打开时手机要是正连着，马上断开。哪条线程都能调。 */
    fun recut() {
        bt?.post { if (Prefs.on(Prefs.STAY_CUT)) cut.run() }
    }

    /**
     * 投屏结束了，蓝牙没连着就叫车机去连一次，不管是我们断开的还是手机自己断的。没连上就交回给车机自己重连。
     * 哪条线程都能调。
     */
    fun rejoin() {
        bt?.post {
            casting = false
            fragile = false
            bt?.removeCallbacks(cut)
            val slots = SlotSnapshot()
            val dev = if (parted > 0) parted else if (here(slots) == 0 && paging == 0) device(last(slots), slots) else 0
            parted = 0
            if (dev <= 0) return@post
            near = dev                                          // 连回来时不当成刚来的，不然刚断开又自己进投屏
            reconnect(dev, slots)
        }
    }

    private fun reconnect(dev: Int, slots: SlotSnapshot = SlotSnapshot()) {
        val r = page(dev, slots)
        Logs.core("把手机的蓝牙连回来，结果 $r")
        // 没肯去连的留着记录，下次启动再试；它自己已经连回来的就不用了
        if (r == 0 || here(slots) == dev) Undo.of(app).done(Undo.PARTED)
    }

    /** 车机去连手机，正常 10 秒左右就有连上或没连上的通知。万一没有，等这么久就不等了。 */
    private const val CALL_MS = 30_000L

    /** 我们叫车机去连、还没有结果的那台手机的编号，没有是 0。只用 [paged] 那个函数改。 */
    private var paging = 0
    private val giveUp = Runnable { resume() }

    /** 刚接上蓝牙时叫的那台不在的话，接着叫的别的 iPhone 的编号。一台只叫一次，有手机连上了就不叫了。 */
    private val others = ArrayList<Int>(4)

    /** 排好 [first] 不在时接着叫谁。[first] 是 0 就是不知道该先叫谁，或者正在配对新手机：都不叫。 */
    private fun queue(first: Int, slots: SlotSnapshot = SlotSnapshot()) {
        others.clear()
        if (first <= 0 || wary || casting || here(slots) > 0 || !Prefs.on(Prefs.AUTO_CONNECT)) return
        val seen = arrayListOf("", slots.address(first))         // 同一台手机会占不止一个编号
        for (dev in slots.occupied()) {
            val a = slots.address(dev)
            if (a in seen || slots.type(dev) != APPLE) continue
            seen.add(a)
            others.add(dev)
        }
    }

    /** 手机 [dev] 没连上。只认正在叫的那台：前一台的通知可能来两遍。同一台手机会占不止一个编号，所以比地址。 */
    private fun missing(dev: Int, slots: SlotSnapshot = SlotSnapshot()) {
        if (paging > 0 && slots.address(dev) == slots.address(paging)) resume(slots)
    }

    private fun paged(dev: Int) {
        paging = dev
        bt?.removeCallbacks(giveUp)
        if (dev > 0) bt?.postDelayed(giveUp, CALL_MS)
    }

    /** 叫车机马上去连手机 [dev]。这条命令会停掉车机自己的定时重连，没连上时要替它开回来（[resume]）。0 是去连了。 */
    private fun page(dev: Int, slots: SlotSnapshot = SlotSnapshot()): Int {
        paged(dev)
        // 别的手机连过车机，会把这台设定里的电话和音乐都拿走，这时 63 收下命令却什么也不连（2026-12-27 实测）。
        // 100 把两样加回来，同时就去连
        val s = slots.setting(dev)
        val none = s >= 0 && s and PHONE_AND_MUSIC == 0
        val r = if (none) command(CONNECT_PROFILE, dev, s or PHONE_AND_MUSIC).also { slots.invalidateSettings() } else call(DEVICE_CONNECT, { it.writeInt(dev) }) {}
        Logs.v { "蓝牙：让车机去连手机 $dev，设定 $s，结果 $r" }
        if (r != 0) resume(slots)
        return r
    }

    /** 叫车机去连的手机没连上：接着叫下一台，没有了就把车机自己的定时重连开回来，手机晚点来了照样能连上。 */
    private fun resume(slots: SlotSnapshot = SlotSnapshot()) {
        if (paging == 0) return
        paged(0)
        if (others.isNotEmpty()) {
            Logs.core("这台手机不在，叫下一台")
            page(others.removeAt(0), slots)
            return
        }
        val r = call(AUTO_CONNECT, {}) {}
        Logs.core("没连上手机的蓝牙，交回给车机自己重连，结果 $r")
    }

    private val unanswered = Runnable { missed("没找到手机，看看它的蓝牙开了没有") }

    private fun calling(dev: Int) {
        calling = dev
        bt?.removeCallbacks(unanswered)
        if (dev > 0) bt?.postDelayed(unanswered, CALL_MS)
    }

    /** 用户点了连接，车机没连上手机。 */
    private fun missed(why: String) {
        if (calling == 0) return
        calling(0)
        Logs.warn("车机没连上手机的蓝牙：$why")
        if (port < 0) tell(why)
    }

    /** 没连上，在界面上说一声。手机已经连上投屏、正在走有线或者过了第 [stage] 段（见 [Session]）的时候不打扰。 */
    private fun tell(why: String, what: String = "蓝牙连不上", stage: Int = 0) {
        val now = SystemClock.uptimeMillis()
        main.post {
            if (Session.state == Session.CONNECTED || Session.state == Session.CONNECTING && (Session.wired || Session.stage > stage)) return@post
            if (Session.state != Session.CONNECTING) Session.begin("iPhone", now)
            Session.fail(what, why, now, stage)
        }
    }

    /**
     * 让车机去连手机的 iAP2 串口。
     * 蓝牙服务只肯连「要用的服务」里带串口的手机，而手机配对后默认只有电话和音乐。
     * 所以先给它加上串口那一位（原来的值记一笔），串口断开后改回去（[giveBack]）。
     */
    private fun dial(asked: Boolean, slots: SlotSnapshot = SlotSnapshot()) {
        // 用户点的不陪着等那条迟迟不断的旧串口
        if (asked && again) {
            again = false
            dialing(false)
        }
        if (port >= 0) return
        if (Wired.busy) {
            Logs.v { "蓝牙：正在用有线，不连串口" }
            // 用户点了另一台 iPhone，有线正在收尾：收完就连它。别的等有线没用成再接着连，见 [takeOver]
            if (asked && !Wired.active) wanting(true, slots) else redial = true
            return
        }
        if (dialing) {
            Logs.v { "蓝牙：正在连串口，等它的结果" }
            return
        }
        if (asked) {
            // 上次没起来的再起一次；手机一直没进来的整个重起。已经进来了的不重起，那会把它踢掉
            Hotspot.retry(called >= CALLS && !inside())
            called = 0
        }
        val why = if (wary && !asked) "上次连串口时蓝牙服务死了，等用户点连接" else dialNow(slots)
        if (why != LATER) wanting(false)
        if (why == null) return
        Logs.v { "蓝牙：没去连串口，$why" }
        giveBack(slots)
        // 自己发现手机时连不了就算了；用户点的要让他看到为什么，或者替他等着
        if (asked) if (why == LATER) wanting(true, slots) else tell(why)
    }

    /**
     * 电话那一路连着的手机的编号，没有是 0。
     * 车机给的是电话连接的编号，和手机编号是两套：只配对一台时两个数碰巧一样，配对了两台就对不上。
     * 手机断开后它的电话编号还留着，会和后来连上的那台一样（2026-12-27 实测），所以先认真的连着的。
     */
    private fun here(slots: SlotSnapshot = SlotSnapshot()): Int {
        val h = slots.handsfreeLine()
        if (h <= 0) return 0
        var same = 0
        for (dev in slots.occupied()) if (slots.handsfree(dev) == h) {
            if (slots.connected(dev) == 1) return dev
            if (same == 0) same = dev
        }
        if (same > 0) return same
        Logs.warn("电话那一路连着（$h），但对不上是哪台手机")
        return 0
    }

    /**
     * 去掉手机 [dev] 设定里我们加的位，返回去掉以后的设定。[s] 是它现在的设定，[user] 是电话那一路连着的手机。
     * 改设定会让车机去连这台手机设定里的服务，还会把这些服务从别的手机上拿走，所以正用着的那台有的不留给它。
     */
    private fun strip(dev: Int, s: Int, user: Int, slots: SlotSnapshot = SlotSnapshot()): Int {
        val used = if (user <= 0 || user == dev) 0 else maxOf(slots.setting(user), 0) and SERIAL_BITS.inv()
        val r = command(CONNECT_PROFILE, dev, s and (OURS or used).inv())
        val now = number(DEVICE_SETTING, dev)
        slots.updateSetting(dev, now)
        Logs.v { "蓝牙：手机 $dev 的设定 $s，去掉串口位，结果 $r，现在是 $now" }
        // 手机不在的话车机这就去连它了，和 [page] 一样停掉了自己的定时重连
        if (r == 0 && now > 0 && user <= 0) paged(dev)
        return now
    }

    /**
     * 别的苹果手机不能带着串口位：车机挑手机时不看连没连着，配对表里第一台带串口位的就算，会去连不在场的那台。
     * 我们以前借了没还上的在这里清掉。都不占着了返回 null，否则是原因。
     */
    private fun clearOthers(dev: Int, slots: SlotSnapshot = SlotSnapshot()): String? {
        for (d in slots.occupied()) {
            if (d == dev) continue
            var s = slots.setting(d)
            if (s < 0 || s and SERIAL_BITS == 0 || slots.type(d) != APPLE) continue
            // 同一台手机的另一个编号，读写的是同一份设定，去掉就把正在用的也去掉了
            if (slots.address(d) == slots.address(dev)) continue
            if (s and OURS != 0) s = strip(d, s, dev, slots)
            if (s < 0 || s and SERIAL_BITS != 0) return "车机里配对的另一台手机占着串口，删掉它的配对再连"
        }
        return null
    }

    /** 发起串口连接。发起了返回 null，没发起返回原因。 */
    private fun dialNow(slots: SlotSnapshot = SlotSnapshot()): String? {
        if (service == null) return "车机的蓝牙服务还没起来"
        val dev = here(slots)
        if (dev <= 0) return "手机的蓝牙还没连上车机"
        if (slots.type(dev) != APPLE) return "连着的不是 iPhone"
        // 热点在起就可以连了：握手和鉴权要两秒左右，正好同时做。名称和密码等它起来了才发（[opened]、[proceed]）
        if (!Hotspot.started || !Cast.ready) return LATER
        // 没登记上的话连上了也收不到结果和数据。手机都连着了，蓝牙库肯定初始化好了，刚才没补上的现在能补
        enlist()?.let { return it }
        address()
        var setting = slots.setting(dev)
        if (setting < 0 || setting > 0xff) return "读不到这台手机的蓝牙设定"
        dialedAt = SystemClock.uptimeMillis()
        // 串口还连着时不能动设定里的串口位，动了就断不掉：等它断了会再走到这里
        if (number(PORT_STATUS, APPLE_PORT) != CONNECTED) {
            giveBack(slots)                                 // 记录只有一条：先还清上次的
            clearOthers(dev, slots)?.let { return it }
            setting = slots.setting(dev)
        }
        Logs.v { "蓝牙：要连的是手机 $dev，设定 $setting" }
        // 已经带着我们的位也记一笔：那是以前没还上的，这次用完一起还
        if (setting and SERIAL_BITS == 0 || setting and OURS != 0) {
            if (!BORROW) return "这台手机在车机里没开串口（设定 $setting）"
            if (!Undo.of(app).note(Undo.PROFILES, dev shl 8 or (setting and OURS.inv()))) return "记不下要还原的设定"
        }
        if (setting and SERIAL_BITS == 0) {
            val r = command(CONNECT_PROFILE, dev, setting or SERIAL_BIT)
            slots.invalidateSettings()
            Logs.v { "蓝牙：手机 $dev 要用的服务 $setting → ${setting or SERIAL_BIT}，结果 $r，现在是 ${slots.setting(dev)}" }
        }
        // 以前留下的串口还连着（没走到我们这里就断不掉）：先断开，等它断了（[PORT_DOWN]）再连
        if (number(PORT_STATUS, APPLE_PORT) == CONNECTED) {
            val r = call(PORT_DISCONNECT, { it.writeInt(APPLE_PORT) }) {}
            Logs.v { "蓝牙：串口还连着上次的，先断开，结果 $r" }
            if (r == 0) {
                dialing(true)
                again = true
                return null
            }
        }
        val ret = call(PORT_CONNECT, { it.writeInt(APPLE_PORT) }) {}
        Logs.v { "蓝牙：发起串口连接，结果 $ret" }
        if (ret != 0) return "车机的蓝牙不肯连串口（$ret）"
        dialing(true)
        return null
    }

    /** 配对过的手机重读一遍，交给界面。明确不是苹果的不列：投不了屏。 */
    private fun phones(slots: SlotSnapshot = SlotSnapshot()) {
        val list = ArrayList<Phone>(4)
        blank = true
        for (dev in slots.occupied()) {
            val address = slots.address(dev)
            if (address.isEmpty()) continue
            blank = false
            Logs.v { "蓝牙：配对的手机，编号 $dev，$address" }
            if (slots.type(dev) == OTHER) continue
            // 同一台手机会占不止一个编号
            if (list.any { it.address == address }) continue
            list.add(Phone(slots.name(dev).ifEmpty { address }, address, 0, slots.connected(dev) == 1))
        }
        main.post {
            Link.phones.clear()
            Link.phones.addAll(list)
        }
    }

    /**
     * 把「要用的服务」里我们加的位去掉。没加过就什么都不做。
     * 看到它真去掉了才把记录擦掉。蓝牙没起来时读不到设定，记录留着，下次手机连上、下次启动时再改。
     */
    private fun giveBack(slots: SlotSnapshot = SlotSnapshot()) {
        val undo = Undo.of(app)
        val v = undo.noted(Undo.PROFILES)
        if (v < 0) return
        val dev = v shr 8
        var now = slots.setting(dev)
        if (now < 0) {
            // 别的手机读得到、只有它读不到：它已经不在配对表里，没有东西可改了
            if (slots.address(dev).isEmpty() && slots.occupied().isNotEmpty()) undo.done(Undo.PROFILES)
            else Logs.v { "蓝牙：手机 $dev 的设定现在读不到，还没改回 ${v and 0xff}" }
            return
        }
        // 只剩串口的是 0.1.7～0.1.22 投屏中途没了留下的：把原来的几样加回去，车机跟着就会去连它们
        if (now and OURS != 0) now = strip(dev, if (now and OURS.inv() == 0) v and 0xff else now, here(slots), slots)
        if (now >= 0 && now and OURS == 0) undo.done(Undo.PROFILES) else Logs.warn("手机的蓝牙服务设定没改回去，下次再改")
    }

    /**
     * 界面上点了连接或重试。主线程上调。[address] 是要连的那台手机，空的是「现在蓝牙连着的那台，没有就上次那台」。
     * 那台手机蓝牙还没连着车机时先让车机去连它，连上了（[DEVICE_UP]）再连串口。
     */
    fun connect(address: String) {
        bt?.post {
            wary = false
            rebuilt = false
            cancelled = false
            others.clear()
            val slots = SlotSnapshot()
            val to = address.ifEmpty { if (slots.handsfreeLine() > 0) "" else last(slots) }
            val dev = device(to, slots)
            if (dev > 0) {
                if (dev == calling) return@post
                if (dev != here(slots)) {
                    // 打开 app 时已经叫过、还在连的不重复叫
                    val r = if (dev == paging) 0 else page(dev, slots)
                    // 不能接着往下走：电话那一路连着的可能是另一台，会连错
                    if (r != 0) return@post tell("车机现在连不了这台手机（$r）")
                    calling(dev)
                    found(dev, slots)
                    return@post
                }
            }
            dial(true, slots)
        }
    }

    /** 地址是 [address] 的那台配对过的手机的编号，没有是 0。 */
    private fun device(address: String, slots: SlotSnapshot = SlotSnapshot()): Int {
        if (address.isNotEmpty()) for (dev in slots.occupied()) if (slots.address(dev) == address) return dev
        return 0
    }

    /** 上次投屏的那台手机的地址。没有记过就看配对表，只配对了一台那就是它，否则是空的。 */
    private fun last(slots: SlotSnapshot = SlotSnapshot()): String {
        val a = Prefs.lastPhone
        if (a.isNotEmpty()) return a
        var only = ""
        for (dev in slots.occupied()) {
            val b = slots.address(dev)
            if (b.isEmpty() || b == only) continue
            if (only.isNotEmpty()) return ""
            only = b
        }
        return only
    }

    /**
     * 热点或投屏的准备有了进展：该连的去连，手机在等名称和密码的现在发，热点起不来的报出来。哪条线程都能调。
     */
    fun proceed() {
        bt?.post {
            val problem = Hotspot.problem
            if (cancelled) {
                cancelled = !Hotspot.up && problem.isEmpty()
                return@post
            }
            val auto = near > 0 && Prefs.on(Prefs.AUTO_CONNECT)
            if (problem.isNotEmpty()) {
                if (port >= 0 || wanted || auto) noHotspot(problem)
                return@post
            }
            if (Hotspot.up && port >= 0) {
                bt?.removeCallbacks(overdue)
                session?.hotspot(true, SystemClock.uptimeMillis())
                arm()
            }
            val slots = SlotSnapshot()
            if (wanted) dial(true, slots) else if (auto && port < 0 && !dialing) if (here(slots) > 0) dial(false, slots) else redial = true
        }
    }

    /**
     * 有线用完了，换无线来连：手机的蓝牙连着就现在连，没连着等它连回来。哪条线程都能调。
     * [used] 是真用过有线；没用成的，只有这期间挡下过无线才接着连。
     */
    fun takeOver(used: Boolean) {
        bt?.post {
            if (wanted) return@post dial(true)
            if (!used && !redial) return@post
            redial = false
            cancelled = false
            val slots = SlotSnapshot()
            if (Prefs.on(Prefs.AUTO_CONNECT)) if (here(slots) > 0) dial(false, slots) else redial = true
        }
    }

    /** 手机已经连上 Wi-Fi、iAP2 改走投屏隧道了，或者用户取消了：蓝牙串口用完了，断开它。哪条线程都能调。 */
    fun release() {
        bt?.post {
            calling(0)
            wanting(false)
            cancelled = !Hotspot.up
            redial = false
            offered = 0
            hangUp("用完了，断开")
        }
    }

    /** 插上线要走有线了：连着一半的无线停下。有线没用成的话 [takeOver] 会接着连。哪条线程都能调。 */
    fun giveWay() {
        bt?.post {
            if (port < 0) return@post
            redial = true
            hangUp("让给有线")
        }
    }

    private fun hangUp(why: String) {
        if (port < 0) return
        val r = call(PORT_DISCONNECT, { it.writeInt(port) }) {}
        Logs.v { "蓝牙：断开串口，结果 $r" }
        closed(why)
    }

    private fun opened(p: Int) {
        val ours = dialing
        dialing(false)
        if (port >= 0) return
        // 插着线时蓝牙会自己连回来，理了它手机就同时拿到两个投屏入口（2026-12-26 实车）
        if (Wired.busy) {
            if (ours) redial = true
            Logs.core("正在用有线，断开蓝牙串口")
            call(PORT_DISCONNECT, { it.writeInt(p) }) {}
            return
        }
        val address = text(DEVICE_ADDRESS, near)                 // 通知里也带手机编号，但实测是 0，用不上
        if (address.isNotEmpty()) Prefs.lastPhone = address
        val cfg = Cast.iap(false)
        if (cfg == null) {
            Logs.warn("手机的串口连上了，但投屏还没准备好")
            return
        }
        port = p
        val name = text(DEVICE_NAME, near).ifEmpty { "iPhone" }
        val now = SystemClock.uptimeMillis()
        Logs.core("$name 的蓝牙串口连上了（端口 $p）")
        main.post { Session.found(name, now) }
        val s = Iap2Session(cfg, Chip.mfi, io)
        session = s
        s.hotspot(Hotspot.up, now)
        s.start(now)
        arm()
        // 连串口的这一会儿里热点没起成
        if (!Hotspot.started) return noHotspot(Hotspot.problem.ifEmpty { LATER })
        if (!Hotspot.up) bt?.postDelayed(overdue, HOTSPOT_MS)
    }

    private fun closed(reason: String, slots: SlotSnapshot = SlotSnapshot()) {
        val waiting = dialing || wanted
        dialing(false)
        wanting(false)
        bt?.removeCallbacks(overdue)
        again = false
        if (port < 0) {
            if (waiting) {
                Logs.warn("蓝牙串口没连上：$reason")
                tell(reason)
            }
            giveBack(slots)
            return
        }
        port = -1
        session?.close()
        session = null
        bt?.removeCallbacks(tick)
        bt?.removeCallbacks(noShow)
        expecting = false
        patient = false
        while (true) (sent.poll() ?: break).close()
        Logs.core("蓝牙串口：$reason")
        giveBack(slots)
        val now = SystemClock.uptimeMillis()
        // 手机连上 Wi-Fi 以后蓝牙串口断开是正常的；还没到那一步就断了才算失败
        main.post { if (Session.state == Session.CONNECTING && !Session.wired && Session.stage < 2) Session.fail("蓝牙串口断了", reason, now) }
    }

    /** 投屏入口发出去，手机正常一两秒就来连。过了这么久没来就再发一次，最多 [CALLS] 次。 */
    private const val ANSWER_MS = 3_000L
    private const val CALLS = 3

    /** 手机拿到热点的地址以后，35 次里 34 次在这之内就来连了。还没来多半是没理第一遍，早点再叫。 */
    private const val SOON_MS = 1_200L
    private var called = 0

    /** 手机进了热点却一直不来投屏，已经替它重连过一遍串口了。 */
    private var rebuilt = false

    /**
     * 手机没进热点时多等这么久：没连上过的要用户在弹窗里点「使用 CarPlay」，或者自己慢慢去找热点（有一台等了 38 秒才入网）；
     * 连上过的可能先连了别的 Wi-Fi（行车记录仪），要用户自己去选。这期间不断蓝牙、不重起热点，断了它就得从头来。
     */
    private const val FIRST_MS = 60_000L

    /** 入口发出去了，手机还没拿到热点的地址。 */
    private var expecting = false

    /** 投屏入口是什么时候发给手机的。手机来了、用户取消了是 0；串口断了不清，发出去的收不回来。见 [Wired]。 */
    @Volatile
    var offered = 0L
        private set

    /** 手机没进热点，正在多等它。 */
    private var patient = false

    /** 有没有手机正连着热点。 */
    private fun inside() = outside.root(Hotspot.OCCUPIED) == null

    /** 手机拿到热点的地址了。来得晚的从现在起重新数，别刚进来就断开它。哪条线程都能调。 */
    fun entered() {
        bt?.post {
            if (!expecting) return@post
            expecting = false
            called = 0
            val late = patient
            patient = false
            main.post { Session.advise("") }
            bt?.removeCallbacks(noShow)
            bt?.postDelayed(noShow, if (late) ANSWER_MS else SOON_MS)
        }
    }

    /**
     * 投屏时车机的 Wi-Fi 断过的话，手机还不知道上一次投屏已经没了，这时发给它的入口它不理，以后也不会自己来，
     * 过几秒再发一次就来了（都是实测）。手机在热点里却一直不来，就重连一遍串口，还不来才报错。
     * 手机没进热点的，提示用户去选，热点不动，多等一阵（[FIRST_MS]），等完还不来直接报错：没连上过的手机马上开始等，
     * 连上过的先叫完那几次。
     */
    private val noShow = object : Runnable {
        override fun run() {
            if (Wired.busy) {                               // 插上线了，等着看要不要换有线，不再叫它
                bt?.postDelayed(this, SOON_MS)
                return
            }
            val phone = Prefs.lastPhone
            val fresh = !Prefs.met(phone)
            if (fresh && expecting && !patient && called == 0 && !inside()) {
                patient = true
                Logs.core("第一次连这台手机，多等它一会儿")
                main.post { Session.advise("请看一下 iPhone，如果弹出 CarPlay 提示，点「使用 CarPlay」") }
                bt?.postDelayed(this, FIRST_MS)
                return
            }
            if (called < CALLS) {
                if (called == 0 && !patient && !inside()) main.post { Session.advise("请在手机 Wi-Fi 里选 ${Hotspot.ssid()}") }
                called++
                Logs.core("手机没来连投屏，再叫它一次")
                offered = SystemClock.uptimeMillis()
                session?.startAgain(SystemClock.uptimeMillis())
                arm()
                bt?.postDelayed(this, ANSWER_MS)
                return
            }
            val within = inside()
            if (!within && !patient) {
                patient = true
                expecting = true
                Logs.core("手机没进热点，热点不动，多等它一会儿")
                bt?.postDelayed(this, FIRST_MS)
                return
            }
            hangUp("手机一直没来连投屏")
            if (rebuilt || fresh || !within) {
                Prefs.met(phone, false)                     // 手机上可能删过这台车，要重新点同意：下次多等
                if (within) tell("在 iPhone 上关掉再打开蓝牙，然后重试", "手机连上了热点，但没有开始投屏", 2)
                else tell("在手机的 Wi-Fi 里看看有没有 ${Hotspot.ssid()}，然后重试", "手机没有连上车机热点", 2)
                return
            }
            rebuilt = true
            dial(true)
        }
    }

    /** 手机连上投屏了。哪条线程都能调。 */
    fun joined() {
        offered = 0
        bt?.post {
            bt?.removeCallbacks(noShow)
            called = 0
            rebuilt = false
            expecting = false
            patient = false
            if (port >= 0) Prefs.met(Prefs.lastPhone, true)
        }
    }

    private fun arm() {
        val h = bt ?: return
        h.removeCallbacks(tick)
        val at = session?.nextDeadline() ?: return
        if (at != Long.MAX_VALUE) h.postAtTime(tick, at)
    }

    private val io = object : Iap2Session.Io {
        override fun write(buf: ByteArray, len: Int) {
            val s = service ?: return
            val block = try {
                Shared.Block(buf, len)
            } catch (e: Exception) {
                Logs.warn("蓝牙串口写不出去：${e.message}")
                return
            }
            sent.add(block)
            Logs.v { "蓝牙串口写 $len 字节：" + buf.take(minOf(len, 24)).joinToString("") { "%02x".format(it) } }
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(SERVICE)
                data.writeInt(port)
                data.writeStrongBinder(block)
                s.transact(PORT_WRITE, data, null, IBinder.FLAG_ONEWAY)
            } catch (e: RemoteException) {
            } finally {
                data.recycle()
            }
        }

        override fun onStage(stage: Int) {
            val now = SystemClock.uptimeMillis()
            when (stage) {
                Iap2Session.LINK -> main.post { Session.reach(0, now) }
                Iap2Session.AUTHENTICATED -> {
                    Logs.core("蓝牙上的 iAP2 鉴权通过")
                    main.post { Session.reach(1, now) }
                }
                else -> {
                    Logs.core("已把热点和投屏入口发给手机")
                    offered = now
                    called = 0
                    expecting = true
                    patient = false
                    bt?.postDelayed(noShow, ANSWER_MS)
                }
            }
        }

        // 曲目和导航等手机连上 Wi-Fi 以后在投屏隧道里收，这里不用
        override fun onTrack(s: Iap2Session) {}
        override fun onRoute(s: Iap2Session) {}

        override fun onClosed(reason: String) {
            Logs.warn("蓝牙上的 iAP2 断了：$reason")
            if (port >= 0) call(PORT_DISCONNECT, { it.writeInt(port) }) {}
        }

        override fun log(msg: String) = Logs.core(msg)
    }

    /** 蓝牙服务没了（它重启了）：登记和连接都跟着没了，等它回来从头来。在 binder 线程上。 */
    override fun binderDied() {
        Logs.warn("蓝牙服务重启了，等它回来重新登记")
        bt?.post {
            state = "?蓝牙服务重启中"
            service = null
            registered = false
            paged(0)
            near = 0
            if (!casting) parted = 0                            // 投屏中留着，结束时要连回来的是它
            val now = SystemClock.uptimeMillis()
            if (casting && now - cutAt < FATAL_MS) fragile = true
            if (now - dialedAt < BLAME_MS) wary = true
            missed("车机的蓝牙服务重启了")
            closed("车机的蓝牙服务重启了")
            retries = 0
            bt?.postDelayed(::attach, 1000)
        }
    }

    /** 补登记的步骤。null 是登记在了，否则是原因。 */
    internal fun register(dir: File, o: Outside): String? {
        val out = File(dir, "btreg.txt")
        try {
            dir.mkdirs()
            dir.setExecutable(true, false)
            out.delete()
        } catch (e: SecurityException) {
            return "写不了运行目录"
        }
        val problem = o.root(REGISTER)
        val lines = try {
            out.readLines()
        } catch (e: IOException) {
            emptyList()
        }
        // 前面可能有几行「guard」：防崩溃补上了没有。没补上不影响连接，只是连串口失败、断开手机时蓝牙服务可能会死
        for (l in lines) if (l.startsWith("guard ")) Logs.core("蓝牙防崩溃：${l.substring(6)}")
        val line = lines.lastOrNull().orEmpty().trim()
        return when {
            line.startsWith("ok ") -> {
                if (line != "ok 早就登记了") Logs.core("蓝牙串口回调：${line.substring(3)}")
                null
            }
            line.startsWith("no ") -> line.substring(3)
            else -> "补登记的程序没有跑起来" + if (problem != null) "（$problem）" else ""
        }
    }
}
