package com.camry.play

import android.app.Application
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Identity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** 蓝牙服务半路死掉、串口连接没有结果这些时候，还能不能恢复过来。照 1.000132 那台车机的日志写的。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)   // 不用 App：它自己会启动一遍 Bluetooth，两个线程抢
class BluetoothTest {
    private val app = RuntimeEnvironment.getApplication()

    /** 假的蓝牙服务进程。重启就是换一个新的。手机的设定存在车机的数据库里，重启也还在，所以不放在这里面。 */
    private inner class Daemon(val library: Boolean = true) : Binder() {
        var client: IBinder? = null
        var phone = 0                       // 电话那一路连着的手机
        var loaded = library                // 配对表读出来了没有
        var stale = false                   // 断开的手机还留着旧的电话编号，和连着的那台一样
        var transactions = 0                // 同步 Binder 调用总次数
        val counts = HashMap<Int, Int>()    // 按调用编号统计的次数
        private val lines = ArrayList<Int>()

        fun resetCounts() {
            transactions = 0
            counts.clear()
        }

        fun count(code: Int) = counts[code] ?: 0

        /** 电话连接的编号：和手机编号是两套，从 5 往下，谁先被问到谁先拿。 */
        private fun line(dev: Int): Int {
            if (stale) return 5
            if (dev !in lines) lines.add(dev)
            return 5 - lines.indexOf(dev)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("jp.pioneer.ceam.Blueforce.manage")
            if (code == 136) return true        // 写串口：不等结果的调用
            transactions++
            counts[code] = (counts[code] ?: 0) + 1
            val r = reply!!
            fun known(dev: Int) = loaded && settings.containsKey(dev)
            when (code) {
                1 -> {
                    data.readInt()
                    client = data.readStrongBinder()
                    r.writeInt(0)
                }
                13 -> if (library) { r.writeInt(0); string(r, "Car MultiMedia") } else r.writeInt(-115)
                16 -> if (library) { r.writeInt(0); string(r, "02:00:00:00:00:01") } else r.writeInt(-115)
                27 -> if (phone > 0) { r.writeInt(0); r.writeInt(line(phone)) } else r.writeInt(-108)
                43 -> { resumed++; r.writeInt(0) }
                63 -> { calls.add(data.readInt()); r.writeInt(refuses) }
                64 -> { cuts.add(data.readInt()); r.writeInt(0) }
                65 -> { r.writeInt(0); r.writeInt(if (data.readInt() == phone) 1 else 0) }
                74, 75 -> data.readInt().let { if (known(it)) { r.writeInt(0); string(r, "02:00:00:00:00:0${it % 10}") } else r.writeInt(-109) }
                76 -> data.readInt().let { if (known(it)) { r.writeInt(0); r.writeInt(line(it)) } else r.writeInt(-109) }
                81 -> data.readInt().let { if (known(it)) { r.writeInt(0); r.writeInt(settings[it]!!) } else r.writeInt(-109) }
                133 -> {
                    // 真服务就是这么挑的：配对表里第一台带串口位的，不看连没连着
                    val to = settings.keys.firstOrNull { settings[it]!! and 0xf0 != 0 }
                    if (to != null) { dials++; dialed = to }
                    r.writeInt(if (to != null) 0 else -109)
                }
                135 -> { hangups++; open = false; r.writeInt(0) }
                134 -> { r.writeInt(0); r.writeInt(if (open) 1 else 0) }
                157 -> when (data.readInt()) {
                    104 -> r.writeInt(if (data.readInt() == android) 2 else 1)
                    100 -> {
                        val dev = data.readInt()
                        val want = data.readInt()
                        // 电话和音乐这两样同时只给一台：从别的手机上拿走。设定里有、又没连着的，车机会去连
                        for (d in settings.keys) if (d != dev) settings[d] = settings[d]!! and (want and 3).inv()
                        settings[dev] = want
                        if (want and 3 != 0 && dev != phone) paged.add(dev)
                    }
                }
                else -> r.writeInt(-1)
            }
            return true
        }

        fun tell(msg: Int, vararg n: Int) {
            val data = Parcel.obtain()
            data.writeInterfaceToken("jp.pioneer.ceam.Bluenotify.manage")
            data.writeInt(msg)
            for (v in n) data.writeInt(v)
            client!!.transact(if (n.size == 5) 4 else n.size, data, null, IBinder.FLAG_ONEWAY)
            data.recycle()
            settle()
        }

        fun phoneUp(dev: Int) {
            phone = dev
            tell(0xcf, dev, 0, 1, 1, 1)
        }

        fun phoneDown(dev: Int) {
            phone = 0
            tell(0xd1, dev, -108, 1, 0, 1)
        }

        private fun string(p: Parcel, s: String) {
            p.writeInt(s.length)
            val b = s.toByteArray().copyOf((s.length + 4) / 4 * 4)
            for (i in b.indices step 4) p.writeInt((0 until 4).fold(0) { w, k -> w or (b[i + k].toInt() and 0xff shl 8 * k) })
        }
    }

    private val settings = LinkedHashMap<Int, Int>()    // 按配对表的顺序
    private var dials = 0
    private var dialed = 0                      // 车机把串口拨给了哪台
    private var hangups = 0                     // 断开过几次串口
    private var open = false                    // 上次留下的串口还连着
    private val paged = ArrayList<Int>()        // 改设定招得车机去连的、不在场的手机
    private val calls = ArrayList<Int>()        // 叫车机去连过的手机
    private val cuts = ArrayList<Int>()         // 断开过哪些手机
    private var resumed = 0                     // 车机自己的定时重连开回来过几次
    private var android = 0                     // 哪台不是苹果手机
    private var refuses = 0                     // 叫车机去连手机，它回什么
    private var inside = false                  // 手机连着热点
    private var daemon: Daemon? = null
    private val undo get() = Undo.of(app).noted(Undo.PROFILES)
    private lateinit var bt: Looper

    private fun field(name: String) = Bluetooth::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun hotspot(started: Boolean, up: Boolean, problem: String = "") {
        fun f(name: String) = Hotspot::class.java.getDeclaredField(name).apply { isAccessible = true }
        f("started").setBoolean(null, started)
        f("up").setBoolean(null, up)
        f("problem").set(null, problem)
    }

    /** 热点那边变了，照真的那样通知一声。 */
    private fun hotspotTurns(started: Boolean, up: Boolean, problem: String = "") {
        hotspot(started, up, problem)
        Bluetooth.proceed()
        settle()
    }

    private fun cast(ready: Boolean) =
        Cast::class.java.getDeclaredField("identity").apply { isAccessible = true }.set(null, if (ready) Identity(ByteArray(32), ByteArray(64), "test") else null)

    private fun settle(ms: Long = 0) {
        shadowOf(bt).idleFor(Duration.ofMillis(ms))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun die(next: Daemon) {
        daemon = null
        Bluetooth.binderDied()
        settle()
        daemon = next
        settle(1000)
    }

    /** Bluetooth 整个进程只有一个：它的线程停干净了才能开始下一个测试。 */
    @After
    fun stop() {
        val t = (field("bt").get(null) as Handler?)?.looper ?: return
        t.quit()
        t.thread.join()
    }

    @Before
    fun start() {
        stop()
        Logs.verbose = false
        Prefs.init(app)
        Prefs[Prefs.AUTO_CONNECT] = 1
        Prefs[Prefs.STAY_CUT] = 0
        Prefs.lastPhone = ""
        for (d in 4..5) Prefs.met("02:00:00:00:00:0$d", true)
        for (f in arrayOf("dialing", "again", "wary", "registered", "wanted", "rebuilt", "redial", "cancelled", "expecting", "patient", "casting", "fragile")) field(f).setBoolean(null, false)
        field("dialedAt").setLong(null, Long.MIN_VALUE / 2)
        field("cutAt").setLong(null, Long.MIN_VALUE / 2)
        field("near").setInt(null, 0)
        field("parted").setInt(null, 0)
        field("resuming").setInt(null, 0)
        field("playing").setBoolean(null, false)
        field("called").setInt(null, 0)
        field("offered").setLong(null, 0)
        field("calling").setInt(null, 0)
        field("paging").setInt(null, 0)
        (field("others").get(null) as ArrayList<*>).clear()
        field("port").setInt(null, -1)
        field("retries").setInt(null, 0)
        field("session").set(null, null)
        Undo.of(app).done(Undo.PROFILES)
        Undo.of(app).done(Undo.PARTED)
        Session.end()
        hotspot(started = true, up = true)
        // 别的测试可能真的启动过 Hotspot：不让它在这里去起热点
        Hotspot::class.java.getDeclaredField("handler").apply { isAccessible = true }.set(null, null)
        cast(ready = true)
        settings[4] = 3
        settings[5] = 3
        daemon = Daemon()
        Bluetooth.outside = object : Bluetooth.Outside {
            override fun service(): IBinder? = daemon
            override fun root(cmd: String): String? {
                if (cmd == Hotspot.OCCUPIED) return if (inside) null else "命令没有成功"
                assertEquals(Bluetooth.REGISTER, cmd)
                File(app.filesDir, "run/btreg.txt").writeText(if (daemon!!.library) "ok 补登记了\n" else "no 蓝牙库还没初始化\n")
                return null
            }
        }
        Bluetooth.start(app)
        bt = (field("bt").get(null) as Handler).looper
        settle()
    }

    @Test
    fun recoversAfterTheServiceDiesWhileDialing() {
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
        assertEquals(0x83, settings[4])
        assertEquals(4 shl 8 or 3, undo)

        // 服务死了，回来时蓝牙库还没初始化：补登记补不上，设定也读不到，但记录不能丢
        val back = Daemon(library = false)
        die(back)
        assertEquals(Session.FAILED, Session.state)
        assertTrue(back.client != null)
        assertEquals(4 shl 8 or 3, undo)
        assertTrue(Bluetooth.state.startsWith("-"))

        // 又死一次，这回起来了，手机自己连回来：不自动去连，但把设定改回去
        val up = Daemon()
        die(up)
        up.phoneUp(4)
        assertEquals(1, dials)
        assertEquals(3, settings[4])
        assertEquals(-1, undo)

        // 用户点了重试：真的去连
        Bluetooth.connect("")
        settle()
        assertEquals(2, dials)
    }

    @Test
    fun registersRightBeforeDialingIfItCouldNotEarlier() {
        val slow = Daemon(library = false)
        die(slow)
        assertTrue(Bluetooth.state.startsWith("-"))
        // 同一个进程，蓝牙库后来初始化好了
        slow.loaded = true
        Bluetooth.outside = object : Bluetooth.Outside {
            override fun service(): IBinder? = slow
            override fun root(cmd: String): String? {
                assertEquals(0, dials)
                File(app.filesDir, "run/btreg.txt").writeText("ok 补登记了\n")
                return null
            }
        }
        slow.phoneUp(4)
        assertEquals("+串口回调已登记", Bluetooth.state)
        assertEquals(1, dials)
    }

    @Test
    fun givesUpWaitingAndSaysSo() {
        daemon!!.phoneUp(4)
        settle(19_000)
        Bluetooth.connect("")
        settle()
        assertEquals("还在等的时候不重复发起", 1, dials)
        settle(1000)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(3, settings[4])
        assertEquals(-1, undo)
        Bluetooth.connect("")
        settle()
        assertEquals(2, dials)
    }

    @Test
    fun phoneLeavingEndsTheWait() {
        daemon!!.phoneUp(4)
        daemon!!.phoneDown(4)
        assertEquals(Session.FAILED, Session.state)
        // 之后服务也死了：算在这次连接头上，手机回来不自动连
        val up = Daemon()
        die(up)
        up.phoneUp(4)
        assertEquals(1, dials)
    }

    /** 手机不在旁边时车机每 10 秒自己去连一次，没连上也发 0xcf；手机回来时先连上音乐，几秒后才连上电话。 */
    @Test
    fun connectsWhenThePhoneComesBackAfterFailedAttempts() {
        repeat(3) { daemon!!.tell(0xcf, 5, -108, 0, 0, 0) }
        daemon!!.tell(0xcf, 5, 0, 0, 0, 1)
        assertEquals(0, dials)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
        // 我们改它的设定招来的那条：不能再连一遍
        settle(20_000)
        daemon!!.tell(0xcf, 5, 0, 0, 1, 1)
        assertEquals(1, dials)
        // 走开再回来，还是这台手机
        daemon!!.phoneDown(5)
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        daemon!!.phoneUp(5)
        assertEquals(2, dials)
    }

    /** 重新打开 app，手机的蓝牙还没连上车机。 */
    private fun powerOn() {
        Prefs.lastPhone = "02:00:00:00:00:05"
        Bluetooth.start(app)
        bt = (field("bt").get(null) as Handler).looper
        settle()
    }

    /** 上电时不等车机自己那 10 秒一次的重连，马上叫它去连上次那台；连上了接着连串口。 */
    @Test
    fun callsTheLastPhoneRightAfterPowerOn() {
        stop()
        powerOn()
        assertEquals(listOf(5), calls)
        assertEquals("自己去连的，不打扰用户", Session.IDLE, Session.state)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
        settle(30_000)
        assertEquals(0, resumed)
        assertEquals(listOf(5), calls)
    }

    /** 上电时车机还没读出配对表：读出来了要补上，该改回去的设定也改回去，而且只补一次。 */
    @Test
    fun callsTheLastPhoneOnceThePairedListArrives() {
        stop()
        settings.remove(4)
        daemon!!.loaded = false
        powerOn()
        assertTrue(calls.isEmpty())
        daemon!!.tell(0x69, 0, 0, 0, 0, 0)          // 还是空的
        assertTrue(calls.isEmpty())
        daemon!!.loaded = true
        daemon!!.tell(0x69, 0, 0, 0, 0, 0)
        assertEquals(listOf(5), calls)
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        daemon!!.tell(0x69, 0, 0, 0, 0, 0)
        assertEquals("只补一次", listOf(5), calls)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
    }

    @Test
    fun putsTheSettingBackOnceThePairedListArrives() {
        stop()
        settings[5] = 0x80
        Undo.of(app).note(Undo.PROFILES, 5 shl 8 or 3)
        daemon!!.loaded = false
        powerOn()
        assertEquals(0x80, settings[5])
        daemon!!.loaded = true
        daemon!!.tell(0x69, 0, 0, 0, 0, 0)
        assertEquals(3, settings[5])
        assertEquals(-1, undo)
    }

    /** 从没投过屏、第一次配对也会来这条通知：不去打扰正在配对的手机。关着「自动连接」也不去连。 */
    @Test
    fun leavesANewlyPairedPhoneAlone() {
        for (known in listOf(false, true)) {
            stop()
            daemon!!.loaded = false
            powerOn()
            if (known) Prefs[Prefs.AUTO_CONNECT] = 0 else Prefs.lastPhone = ""
            daemon!!.loaded = true
            daemon!!.tell(0x69, 0, 0, 0, 0, 0)
            assertTrue(calls.isEmpty())
        }
    }

    /** 上车时手机不在：要把车机自己的重连开回来，手机晚点来了照样能连上。 */
    @Test
    fun handsBackToTheCarWhenThePhoneIsNotThereAtPowerOn() {
        stop()
        settings.remove(4)
        powerOn()
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(1, resumed)
        repeat(3) { daemon!!.tell(0xcf, 5, -108, 0, 0, 0) }    // 车机自己每次没连上的
        settle(30_000)
        assertEquals("只开一次", 1, resumed)
        assertEquals(Session.IDLE, Session.state)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
    }

    /** 断开的安卓手机还留着同一个电话编号：要认出真连着的是 iPhone，照样去连串口。 */
    @Test
    fun picksThePhoneThatIsReallyConnected() {
        stop()
        settings[4] = 3
        settings[5] = 3
        android = 4
        daemon!!.stale = true
        powerOn()
        daemon!!.phoneUp(5)
        assertEquals(5, dialed)
        assertEquals(1, dials)
    }

    /** 别的手机连过车机，上次投屏那台的电话和音乐被拿走了：光叫车机去连它什么也不会发生，要连设定一起加回来。 */
    @Test
    fun givesServicesBackToThePhoneThatLostThem() {
        stop()
        settings[4] = 3
        settings[5] = 0
        powerOn()
        assertEquals(3, settings[5])
        assertEquals("两样同时只给一台", 0, settings[4])
        assertTrue("加设定时车机就去连了，不再叫第二遍", calls.isEmpty())
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
    }

    @Test
    fun handsBackToTheCarWhenItRefusesOrNeverAnswers() {
        stop()
        settings.remove(4)
        refuses = -1
        powerOn()
        assertEquals(1, resumed)
        stop()
        refuses = 0
        powerOn()
        assertEquals(1, resumed)
        settle(30_000)
        assertEquals(2, resumed)
    }

    /** 上次投屏时断的电：还设定那一下车机就去连手机了，不叫第二遍；没连上一样要把重连开回来。 */
    @Test
    fun puttingTheSettingBackAlreadyCallsThePhone() {
        stop()
        settings.remove(4)
        settings[5] = 0x80
        Undo.of(app).note(Undo.PROFILES, 5 shl 8 or 3)
        powerOn()
        assertEquals(3, settings[5])
        assertEquals(listOf(5), paged)
        assertTrue(calls.isEmpty())
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(1, resumed)
    }

    /** 上次那台不在，另一台在：叫到它，投它。前一台没连上的通知来两遍，不能当成这一台也不在。 */
    @Test
    fun callsTheOtherPhoneWhenTheLastOneIsNotThere() {
        stop()
        settings[35] = 3                        // 5 号的另一个编号，不再叫一遍
        powerOn()
        assertEquals(listOf(5), calls)
        repeat(2) { daemon!!.tell(0xcf, 5, -108, 0, 0, 0) }
        assertEquals(listOf(5, 4), calls)
        assertEquals(0, resumed)
        assertEquals("自己去连的，不打扰用户", Session.IDLE, Session.state)
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
        assertEquals(4, dialed)
        settle(30_000)
        assertEquals(listOf(5, 4), calls)
        assertEquals(0, resumed)
    }

    /** 都不在：每台只叫一次，然后交回给车机。 */
    @Test
    fun callsEachPhoneOnceThenHandsBack() {
        stop()
        settings[6] = 3
        powerOn()
        for (dev in listOf(5, 4, 6)) daemon!!.tell(0xcf, dev, -108, 0, 0, 0)
        assertEquals(listOf(5, 4, 6), calls)
        assertEquals(1, resumed)
        for (dev in listOf(5, 4, 6)) daemon!!.tell(0xcf, dev, -108, 0, 0, 0)
        settle(30_000)
        assertEquals(listOf(5, 4, 6), calls)
        assertEquals(1, resumed)
    }

    /** 上次投屏时断的电，要连回去的那台不在：一样叫下一台。 */
    @Test
    fun callsTheOtherPhoneWhenTheOneToRejoinIsNotThere() {
        stop()
        Undo.of(app).note(Undo.PARTED, 5)
        powerOn()
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(listOf(5, 4), calls)
        daemon!!.phoneUp(4)
        assertEquals(4, dialed)
    }

    @Test
    fun doesNotCallAPhoneThatIsNotAnIPhone() {
        stop()
        android = 4
        powerOn()
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(listOf(5), calls)
        assertEquals(1, resumed)
    }

    /** 「切换手机」里不列安卓机。只剩安卓机时配对表也不算空的，不会一有通知就从头来。 */
    @Test
    fun listsOnlyIPhones() {
        stop()
        android = 4
        powerOn()
        assertEquals(listOf("02:00:00:00:00:05"), Link.phones.map { it.address })
        settings.remove(5)
        daemon!!.tell(0x69, 0, 0, 0, 0, 0)
        assertTrue(Link.phones.isEmpty())
        assertFalse(field("blank").getBoolean(null))
    }

    /** 用户点了要连哪台，就只连那台。 */
    @Test
    fun aPressStopsCallingTheOthers() {
        stop()
        powerOn()
        press()
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(listOf(5), calls)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(1, resumed)
    }

    @Test
    fun leavesTheCarAloneAtPowerOnWithAutoConnectOff() {
        stop()
        Prefs[Prefs.AUTO_CONNECT] = 0
        powerOn()
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aPressWhileTheCarIsAlreadyCallingGoesOn() {
        stop()
        powerOn()
        press()
        assertEquals("不重复叫", listOf(5), calls)
        assertEquals(Session.CONNECTING, Session.state)
        daemon!!.tell(0xcf, 5, -108, 0, 0, 0)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(1, resumed)
    }

    /** 点了连接（空地址就是主页那个按钮）。 */
    private fun press(address: String = "") {
        Bluetooth.connect(address)
        settle()
    }

    @Test
    fun theButtonCallsTheLastPhoneAndGoesOn() {
        // 上次用的是 5 号；「自动连接」关着
        daemon!!.phoneUp(5)
        daemon!!.tell(0x1f6, 0, 0, 0)
        daemon!!.tell(0x1f7, 0, 0)
        daemon!!.phoneDown(5)
        Prefs[Prefs.AUTO_CONNECT] = 0
        Session.end()
        dials = 0
        press()
        assertEquals(listOf(5), calls)
        assertEquals(Session.CONNECTING, Session.state)
        press()
        assertEquals("车机还在连，不重复叫", listOf(5), calls)
        // 先连上音乐，还不算；电话连上了才接着连串口
        daemon!!.tell(0xcf, 5, 0, 0, 0, 1)
        assertEquals(0, dials)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
        settle(30_000)
        assertEquals(listOf(5), calls)
    }

    @Test
    fun saysSoWhenThePhoneIsNotFound() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        Prefs.lastPhone = "02:00:00:00:00:04"
        press()
        daemon!!.tell(0xcf, 4, -108, 0, 0, 0)
        assertEquals(Session.FAILED, Session.state)
        // 点的那次已经结束了：手机后来自己连上，关着「自动连接」就不能进投屏
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
        assertEquals(Session.FAILED, Session.state)
        // 一直没有通知也不会干等
        daemon!!.phoneDown(4)
        press()
        assertEquals(Session.CONNECTING, Session.state)
        settle(30_000)
        assertEquals(Session.FAILED, Session.state)
    }

    @Test
    fun cancellingForgetsTheCall() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        Prefs.lastPhone = "02:00:00:00:00:04"
        press()
        Link.cancel()
        settle(30_000)
        assertEquals(Session.IDLE, Session.state)
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
    }

    @Test
    fun theButtonUsesThePhoneThatIsHereFirst() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        Prefs.lastPhone = "02:00:00:00:00:04"
        daemon!!.phoneUp(5)
        press()
        assertEquals(1, dials)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun withoutARecordItOnlyGuessesWhenThereIsOnePhone() {
        press()
        assertTrue("配对了两台，不知道连哪台", calls.isEmpty())
        assertEquals(Session.FAILED, Session.state)
        settings.remove(4)
        settings[35] = 3                        // 同一台手机的别名不算另一台
        press()
        assertEquals(listOf(5), calls)
    }

    @Test
    fun anotherPhoneArrivingDoesNotGiveBackMidDial() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
        Bluetooth.connect("")
        settle()
        settings[5] = 3
        daemon!!.phoneUp(5)
        assertEquals("串口没断不能改回去", 0x83, settings[4])
        settle(20_000)
        assertEquals("电话和音乐现在是 5 号在用，不能拿回来", 0, settings[4])
        assertEquals(3, settings[5])
        assertEquals(-1, undo)
    }

    @Test
    fun paysBackTheOldPhoneBeforeBorrowingFromANewOne() {
        settings[4] = 0x83
        Undo.of(app).note(Undo.PROFILES, 4 shl 8 or 3)
        daemon!!.phoneUp(5)
        assertEquals(0, settings[4])
        assertEquals(0x83, settings[5])
        assertEquals(5 shl 8 or 3, undo)
        assertTrue(paged.isEmpty())
    }

    @Test
    fun aServiceDeathNotCausedByUsKeepsAutoConnect() {
        val up = Daemon()
        die(up)
        up.phoneUp(4)
        assertEquals(1, dials)
        assertEquals(Session.IDLE, Session.state)
    }

    @Test
    fun forgetsTheRecordOnlyWhenThePhoneIsReallyGone() {
        daemon!!.phoneUp(4)
        settings.remove(4)
        val up = Daemon()
        up.loaded = false
        die(up)
        assertEquals("配对表还没读出来，不能当成手机没了", 4 shl 8 or 3, undo)
        up.loaded = true
        up.phoneUp(5)
        assertEquals("5 号还在、4 号没了", -1, undo)
    }

    // ---- 车机里配对了两台手机。照 1.000132 那台的日志：4 号连着，5 号不在场，设定里却带着串口位

    @Test
    fun dialsThePhoneThatIsHereNotTheOneThatIsAway() {
        settings.clear()
        settings[5] = 0x80
        settings[4] = 3
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
        assertEquals(4, dialed)
        assertEquals(0x83, settings[4])
        assertEquals(0, settings[5])
        assertEquals(4 shl 8 or 3, undo)
        assertTrue("不能去呼叫不在场的那台", paged.isEmpty())
        daemon!!.tell(0x1f6, 0, -108, 0)
        assertEquals(3, settings[4])
        assertEquals(-1, undo)
        // 再试，连上了：记住的是 4 号
        press()
        assertEquals(4, dialed)
        daemon!!.tell(0x1f6, 0, 0, 0)
        assertEquals("02:00:00:00:00:04", Prefs.lastPhone)
    }

    @Test
    fun clearingTheOtherPhoneLeavesTheOneInUseAlone() {
        settings.clear()
        settings[5] = 0x93                      // 最早的版本加的是 0x10
        settings[4] = 3
        daemon!!.phoneUp(4)
        assertEquals(4, dialed)
        assertEquals("电话和音乐还是 4 号的", 0x83, settings[4])
        assertEquals(0, settings[5])
        assertTrue(paged.isEmpty())
    }

    @Test
    fun refusesWhenAnotherPhoneHoldsAPortThatIsNotOurs() {
        settings.clear()
        settings[5] = 0x20
        settings[4] = 3
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
        assertEquals("不是我们加的，不动", 0x20, settings[5])
        assertEquals(3, settings[4])
        assertEquals(-1, undo)
        press()
        assertEquals(0, dials)
        assertEquals(Session.FAILED, Session.state)
    }

    @Test
    fun returnsABitLeftOverOnThePhoneItself() {
        settings[4] = 0x83
        daemon!!.phoneUp(4)
        assertEquals(4, dialed)
        daemon!!.tell(0x1f6, 0, -108, 0)
        assertEquals(3, settings[4])
        assertEquals(-1, undo)
    }

    @Test
    fun choosingTheOtherPhoneCallsItInsteadOfUsingTheOneHere() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        daemon!!.phoneUp(4)
        press("02:00:00:00:00:05")
        assertEquals(listOf(5), calls)
        assertEquals(0, dials)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
        assertEquals(5, dialed)
        assertEquals(0x83, settings[5])
    }

    /** 手机不应答，车机自己 15 秒多才放弃：这之前不能先报失败，之后能再试。 */
    @Test
    fun waitsForTheServicesOwnTimeout() {
        daemon!!.phoneUp(4)
        settle(15_500)
        assertEquals(Session.IDLE, Session.state)
        daemon!!.tell(0x1f6, 0, -108, 0)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(3, settings[4])
        press()
        assertEquals(2, dials)
    }

    // ---- 热点和蓝牙同时准备

    @Test
    fun dialsWhileTheHotspotIsStillComingUp() {
        hotspot(started = true, up = false)
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
        daemon!!.tell(0x1f6, 0, 0, 0)
        settle(14_000)
        assertEquals(Session.CONNECTING, Session.state)
        hotspotTurns(started = true, up = true)
        settle(20_000)
        assertEquals("热点已经起来了，不能再报等太久", Session.CONNECTING, Session.state)
        assertEquals(1, dials)
    }

    @Test
    fun doesNotDialBeforeTheHotspotStarts() {
        hotspot(started = false, up = false)
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
        assertEquals("不去动手机的设定", 3, settings[4])
        assertEquals("车机自己发现手机的，不打扰用户", Session.IDLE, Session.state)
        hotspotTurns(started = true, up = false)
        assertEquals(1, dials)
        hotspotTurns(started = true, up = true)
        assertEquals("已经在连了", 1, dials)
    }

    @Test
    fun doesNotDialBeforeCastIsReady() {
        cast(ready = false)
        daemon!!.phoneUp(4)
        assertEquals(0, dials)
        cast(ready = true)
        Bluetooth.proceed()
        settle()
        assertEquals(1, dials)
    }

    /** 系统 Wi-Fi 关着的时候用户点了连接：等它，好了接着连，「自动连接」关着也一样。 */
    @Test
    fun aPressWaitsForTheHotspot() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        hotspot(started = false, up = false)
        daemon!!.phoneUp(4)
        press()
        assertEquals(0, dials)
        assertEquals(Session.CONNECTING, Session.state)
        settle(14_000)
        press()
        hotspotTurns(started = true, up = false)
        assertEquals(1, dials)
        settle(2_000)
        assertEquals("等的那次已经结束了", Session.CONNECTING, Session.state)
    }

    @Test
    fun aPressIsToldWhenTheHotspotTakesTooLong() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        hotspot(started = false, up = false)
        daemon!!.phoneUp(4)
        press()
        settle(15_000)
        assertEquals(Session.FAILED, Session.state)
        assertEquals("车机热点没起来", Session.error)
        // 已经报过了，后来热点好了也不能自己连
        hotspotTurns(started = true, up = true)
        assertEquals(0, dials)
    }

    @Test
    fun cancellingForgetsThePressThatWaits() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        hotspot(started = false, up = false)
        daemon!!.phoneUp(4)
        press()
        Link.cancel()
        settle(20_000)
        assertEquals(Session.IDLE, Session.state)
        hotspotTurns(started = true, up = true)
        assertEquals(0, dials)
    }

    @Test
    fun cancellingWhileThePhoneWaitsForTheHotspot() {
        hotspot(started = true, up = false)
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        Link.cancel()
        settle()
        hotspotTurns(started = true, up = true)
        assertEquals("用户取消了，热点好了也不自己连", 1, dials)
        assertEquals(Session.IDLE, Session.state)
        press()
        assertEquals(2, dials)
    }

    @Test
    fun hangsUpWhenTheHotspotNeverComes() {
        hotspot(started = true, up = false)
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        settle(15_000)
        assertEquals(Session.FAILED, Session.state)
        assertEquals("车机热点没起来", Session.error)
        assertTrue(Session.hint, Session.hint.contains("Wi-Fi"))
        assertTrue(hangups > 0)
        assertEquals(3, settings[4])
        assertEquals(-1, undo)
    }

    @Test
    fun saysWhyTheHotspotFailed() {
        // 手机已经连上串口、在等名称和密码
        hotspot(started = true, up = false)
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        hotspotTurns(started = false, up = false, problem = "hostapd 起不来")
        assertEquals("车机热点没起来", Session.error)
        assertEquals("hostapd 起不来", Session.hint)
        assertEquals("停在蓝牙这一段，但坏的是 Wi-Fi", 0 to 2, Session.stage to Session.broken)
        assertEquals(1, hangups)
        // 点重试：不是马上又报一遍旧的，等它再起一次
        press()
        assertEquals("", Hotspot.problem)
        assertEquals(Session.CONNECTING, Session.state)
        assertEquals(1, dials)
        hotspotTurns(started = true, up = false)
        assertEquals(2, dials)
    }

    @Test
    fun theHotspotFailsBeforeThePortOpens() {
        hotspot(started = true, up = false)
        Prefs[Prefs.AUTO_CONNECT] = 0
        daemon!!.phoneUp(4)
        press()
        assertEquals(1, dials)
        hotspotTurns(started = false, up = false, problem = "DHCP 起不来")
        daemon!!.tell(0x1f6, 0, 0, 0)
        assertEquals(Session.FAILED, Session.state)
        assertEquals("DHCP 起不来", Session.hint)
        assertEquals(1, hangups)
        assertEquals(3, settings[4])
    }

    @Test
    fun aHotspotFailureIsNobodysBusinessWithoutAPhone() {
        hotspotTurns(started = false, up = false, problem = "hostapd 起不来")
        assertEquals(Session.IDLE, Session.state)
    }

    // ---- 投屏期间断开蓝牙电话

    /** 手机连上投屏、要求放开蓝牙：蓝牙电话断了。 */
    private fun casting(dev: Int) {
        daemon!!.phoneUp(dev)
        daemon!!.tell(0x1f6, 0, 0, 0)
        Bluetooth.joined()
        Bluetooth.release()
        Bluetooth.part()
        settle()
        daemon!!.phoneDown(dev)
    }

    @Test
    fun cutsTheWholePhoneWhileCasting() {
        casting(4)
        assertEquals("整台断开", listOf(4), cuts)
        assertEquals("串口也不留", 1, hangups)
        assertEquals("设定在断开之前就还了", 3 to -1, settings[4] to undo)
        daemon!!.tell(0xcf, 4, 0, 0, 0, 1)
        assertEquals("音乐那一路又报一次，也不当成手机走了又来", 1, dials)
        assertEquals("投屏中不去叫它", emptyList<Int>(), calls)
        Bluetooth.rejoin()
        settle()
        assertEquals("结束了连回来", listOf(4), calls)
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
        // 用户断开投屏以后电话连回来，不能又自己进投屏；真走开再回来才连
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
        daemon!!.phoneDown(4)
        daemon!!.phoneUp(4)
        assertEquals(2, dials)
    }

    /** 开关关着（默认）：投屏中手机自己连回来，不管它。 */
    @Test
    fun aPhoneThatComesBackMidCastStaysByDefault() {
        assertEquals(0, Prefs.STAY_CUT.def)
        casting(4)
        daemon!!.phoneUp(4)
        settle(5000)
        assertEquals(listOf(4), cuts)
    }

    /** 从蓝牙音乐回到投屏：开关关着也断开一次；之后自己连回来的不管，没连着、没在投屏的不断。 */
    @Test
    fun cutsOnceWhenComingBackFromBluetoothMusic() {
        Bluetooth.back()
        settle(5000)
        assertEquals("没在投屏", emptyList<Int>(), cuts)
        casting(4)
        assertEquals(listOf(4), cuts)
        daemon!!.phoneDown(4)
        Bluetooth.back()
        settle(5000)
        assertEquals("没连着", listOf(4), cuts)
        daemon!!.phoneUp(4)
        Bluetooth.back()
        settle(5000)
        assertEquals(listOf(4, 4), cuts)
        daemon!!.phoneDown(4)
        daemon!!.phoneUp(4)
        settle(5000)
        assertEquals("只断这一次", listOf(4, 4), cuts)
        daemon!!.phoneDown(4)
        Bluetooth.rejoin()
        settle()
        assertEquals("投屏结束照常连回来", -1, Undo.of(app).noted(Undo.PARTED))
    }

    /** 从蓝牙音乐回到投屏：刚才在放的，蓝牙真断开以后叫手机接着放一次；本来暂停着的、断得太晚的、投屏结束了的不叫。 */
    @Test
    fun playsOnAfterComingBackFromBluetoothMusic() {
        var plays = 0
        val real = Bluetooth.playOn
        Bluetooth.playOn = { plays++ }
        try {
            casting(4)
            fun back(status: Int, late: Long = 0) {
                daemon!!.phoneUp(4)
                daemon!!.tell(0x19a, 238, 148, status, 0, 0)
                val before = cuts.size
                Bluetooth.back()
                settle()
                daemon!!.tell(0x19a, 238, 148, 2, 0, 0)     // 换了音源，车机叫它暂停
                settle(1000)
                assertEquals(before + 1, cuts.size)
                assertEquals("还没断开", 0, plays)
                settle(late)
                daemon!!.phoneDown(4)
            }
            back(1)
            assertEquals("等手机转过来", 0, plays)
            settle(500)
            assertEquals(1, plays)
            daemon!!.phoneUp(4)
            daemon!!.phoneDown(4)
            settle(1000)
            assertEquals("以后再断开不叫", 1, plays)
            plays = 0
            back(2)
            settle(1000)
            assertEquals("本来就暂停着", 0, plays)
            back(1, late = 5000)
            settle(1000)
            assertEquals("断得太晚", 0, plays)
            back(1)
            Bluetooth.rejoin()
            settle(1000)
            assertEquals("投屏结束了", 0, plays)
        } finally {
            Bluetooth.playOn = real
        }
    }

    /** 开关开着：连回来几次就断几次，结束后不再断，照常连回来。 */
    @Test
    fun cutsThePhoneEveryTimeItComesBack() {
        Prefs[Prefs.STAY_CUT] = 1
        casting(4)
        for (i in 2..6) {
            daemon!!.phoneUp(4)
            daemon!!.tell(0xcf, 4, 0, 0, 0, 1)
            assertEquals("等几路都连完", i - 1, cuts.size)
            settle(1000)
            assertEquals("几条通知只断一次", i, cuts.size)
            daemon!!.phoneDown(4)
        }
        assertEquals("不当成新来的手机去连串口", 1, dials)
        daemon!!.phoneUp(4)
        Bluetooth.rejoin()
        settle(5000)
        assertEquals("刚连上投屏就结束了，不能再断", 6, cuts.size)
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
    }

    /** 出画面时蓝牙没连着，投屏中才连上：也断，结束时连回来。 */
    @Test
    fun cutsAPhoneThatArrivesAfterTheFirstFrame() {
        Prefs[Prefs.STAY_CUT] = 1
        Bluetooth.part()
        settle()
        daemon!!.phoneUp(4)
        settle(1000)
        assertEquals(listOf(4), cuts)
        assertEquals(0, dials)
        daemon!!.phoneDown(4)
        Bluetooth.rejoin()
        settle()
        assertEquals(listOf(4), calls)
    }

    /** 投屏中蓝牙服务死了又起来，不是断开弄的，手机自己连回来：照样断。 */
    @Test
    fun cutsAgainAfterTheDaemonRestarts() {
        Prefs[Prefs.STAY_CUT] = 1
        casting(4)
        settle(10_000)
        die(Daemon())
        assertEquals("投屏中不去叫它", emptyList<Int>(), calls)
        daemon!!.phoneUp(4)
        settle(1000)
        assertEquals(listOf(4, 4), cuts)
        assertEquals("不当成新来的手机去连串口", 1, dials)
    }

    /** 一断开手机蓝牙服务就死的车：这次投屏只断一次，也不去叫手机，结束了才连回来。下次投屏再试。 */
    @Test
    fun aCutThatKillsTheDaemonIsNotRepeated() {
        Prefs[Prefs.STAY_CUT] = 1
        casting(4)
        settle(1200)
        die(Daemon())
        settle(60_000)
        assertEquals("投屏中不去叫它", emptyList<Int>(), calls)
        for (i in 1..3) {
            daemon!!.phoneUp(4)
            settle(5000)
            daemon!!.phoneDown(4)
        }
        assertEquals("自己连回来也不再断", listOf(4), cuts)
        assertEquals(1, dials)
        Bluetooth.rejoin()
        settle()
        assertEquals("结束了连回来", listOf(4), calls)
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
        daemon!!.phoneUp(4)
        Bluetooth.part()
        settle()
        assertEquals("下次投屏照常断", listOf(4, 4), cuts)
    }

    /** 投屏中死的，重启后配对表晚一步才来：也不去叫手机，它自己连回来不当成新来的。 */
    @Test
    fun aDaemonThatComesBackEmptyMidCastCallsNobody() {
        casting(4)
        settle(1200)
        die(Daemon().apply { loaded = false })
        daemon!!.loaded = true
        daemon!!.tell(0x69, 0)
        settle(60_000)
        assertEquals(emptyList<Int>(), calls)
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
    }

    /** 蓝牙服务还没回来投屏就结束了：回来以后再连。 */
    @Test
    fun theCastEndsBeforeTheDaemonIsBack() {
        casting(4)
        daemon = null
        Bluetooth.binderDied()
        settle()
        Bluetooth.rejoin()
        settle()
        assertEquals(emptyList<Int>(), calls)
        daemon = Daemon()
        settle(5000)
        assertEquals(listOf(4), calls)
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
    }

    /** 投屏中才打开开关：正连着的马上断。不在投屏时拨它什么都不做。 */
    @Test
    fun turningItOnCutsOnlyWhileCasting() {
        Prefs[Prefs.STAY_CUT] = 1
        daemon!!.phoneUp(4)
        Bluetooth.recut()
        settle(5000)
        assertEquals(emptyList<Int>(), cuts)
        Prefs[Prefs.STAY_CUT] = 0
        casting(4)
        daemon!!.phoneUp(4)
        Prefs[Prefs.STAY_CUT] = 1
        Bluetooth.recut()
        settle()
        assertEquals(listOf(4, 4), cuts)
    }

    /** 0.1.7～0.1.22 投屏时没了、换成现在这版：串口还连着，设定只剩串口。要改回原来的，不然蓝牙电话再也连不上。 */
    private fun leftByAnOlderVersion(portOpen: Boolean) {
        settings[5] = 0x80
        Undo.of(app).note(Undo.PROFILES, 5 shl 8 or 3)
        open = portOpen
        die(Daemon())
        assertEquals("串口还连着就先断它，再改设定", if (portOpen) 1 else 0, hangups)
        assertEquals(3 to -1, settings[5] to undo)
        assertEquals(0, dials)
        if (portOpen) daemon!!.tell(0x1f7, 0, 0, 0)
        daemon!!.phoneUp(5)
        assertEquals("电话连回来了照常连", 1, dials)
    }

    @Test
    fun putsBackWhatOlderVersionsLeft() = leftByAnOlderVersion(portOpen = true)

    @Test
    fun putsBackWhatOlderVersionsLeftAfterAPowerCut() = leftByAnOlderVersion(portOpen = false)

    /** 车机里同一台手机有两个编号（实测 5 和 35），设定是同一份，不能当成另一台去清。 */
    @Test
    fun theSamePhoneUnderAnotherNumberIsLeftAlone() {
        settings[35] = 0x80
        daemon!!.phoneUp(5)
        assertEquals(5, dialed)
        assertEquals(0x80, settings[35])
    }

    /** 投屏时手机的蓝牙自己先断了，轮不到我们断：结束时一样要去连一次，连回来也不能又自己进投屏。 */
    @Test
    fun callsThePhoneBackEvenIfItLeftByItself() {
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        Bluetooth.joined()
        Bluetooth.release()
        settle()
        daemon!!.phoneDown(4)
        Bluetooth.part()
        settle()
        assertEquals(emptyList<Int>(), cuts)
        Bluetooth.rejoin()
        settle()
        assertEquals(listOf(4), calls)
        daemon!!.phoneUp(4)
        assertEquals(1, dials)
    }

    /** 没出画面就结束了，蓝牙一直连着：不用去连。 */
    @Test
    fun leavesAConnectedPhoneAloneWhenTheCastEnds() {
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        Bluetooth.joined()
        Bluetooth.release()
        Bluetooth.rejoin()
        settle()
        assertEquals(emptyList<Int>(), calls)
    }

    /** 结束时去连的那一次没连上：不反复叫，开回车机自己的定时重连。 */
    @Test
    fun triesOnlyOnceWhenTheCastEnds() {
        casting(4)
        Bluetooth.rejoin()
        settle()
        daemon!!.tell(0xcf, 4, -108, 0, 0, 1)
        settle()
        assertEquals(listOf(4), calls)
        assertEquals(1, resumed)
    }

    @Test
    fun theHotspotComingBackWaitsForThePhoneToRejoin() {
        casting(4)
        Bluetooth.rejoin()
        hotspotTurns(started = true, up = true)
        assertEquals(1, dials)
        daemon!!.phoneUp(4)
        assertEquals(2, dials)
    }

    @Test
    fun aPressWhileThePhoneRejoinsGoesOn() {
        casting(4)
        Bluetooth.rejoin()
        settle()
        press()
        daemon!!.phoneUp(4)
        assertEquals(2, dials)
    }

    @Test
    fun rejoinsAfterTheAppWasKilled() {
        Undo.of(app).note(Undo.PARTED, 5)
        die(Daemon())
        assertEquals(listOf(5), calls)
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
    }

    @Test
    fun keepsTheRecordWhenTheCarRefusesToCallThePhone() {
        Undo.of(app).note(Undo.PARTED, 5)
        refuses = -108
        die(Daemon())
        assertEquals(5, Undo.of(app).noted(Undo.PARTED))
        refuses = 0
        die(Daemon())
        assertEquals(-1, Undo.of(app).noted(Undo.PARTED))
    }

    // ---- 手机进不来热点

    private fun credentialsSent() {
        daemon!!.tell(0x1f6, 0, 0, 0)
        val io = field("io").get(null) as Iap2Session.Io
        for (s in 0..2) io.onStage(s)
        settle()
    }

    @Test
    fun callsThePhoneAgainUntilItComes() {
        daemon!!.phoneUp(4)
        credentialsSent()
        settle(2_900)
        assertEquals("正常一两秒就来，先别催", 0, field("called").getInt(null))
        settle(100)
        assertEquals(1, field("called").getInt(null))
        settle(6_000)
        assertEquals(3, field("called").getInt(null))
        Bluetooth.joined()
        settle(4_000)
        assertEquals("来了就不叫了，也不断开", 0, hangups)
        assertEquals(0, field("called").getInt(null))
    }

    private fun wired(name: String, on: Boolean) =
        Wired::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(null, on)

    /** 朋友 2026-12-26 的日志：有线正在连，蓝牙自己又连回来，把无线入口也发给了手机。 */
    @Test
    fun theSerialThatComesBackWhileWiredIsHungUp() {
        daemon!!.phoneUp(4)
        try {
            wired("running", true)
            daemon!!.tell(0x1f6, 0, 0, 0)
            assertEquals("不理它", -1, field("port").getInt(null))
            assertEquals(1, hangups)
            Session.begin("iPhone", 0, true)
            daemon!!.tell(0x1f7, 0, 0)
            assertEquals("也不能说有线失败", Session.CONNECTING, Session.state)
        } finally {
            wired("running", false)
        }
        assertEquals(1, dials)
        Bluetooth.takeOver(false)
        settle()
        assertEquals("是我们拨的，有线没用成就接着连", 2, dials)
    }

    /** 插上线：连着一半的无线停下，不把有线说成失败；有线没用成，再接着连。 */
    @Test
    fun theHalfConnectedWirelessGivesWay() {
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        Session.begin("iPhone", 0, true)
        Bluetooth.giveWay()
        settle()
        assertEquals(1, hangups)
        assertEquals(Session.CONNECTING, Session.state)
        Bluetooth.takeOver(false)
        settle()
        assertEquals(2, dials)
    }

    /** 有线连着时在列表里点另一台 iPhone：先停下有线，等 USB 口还原完再连它。 */
    @Test
    fun pickingAnotherPhoneStopsTheCable() {
        stop()
        calls.clear()
        Prefs[Prefs.AUTO_CONNECT] = 0
        powerOn()
        val other = Phone("phone5", "02:00:00:00:00:05", 0)
        Prefs.lastPhone = "02:00:00:00:00:06"
        try {
            wired("running", true)
            wired("stopped", false)
            Link.phones.clear()
            Link.phones.add(Phone("phone6", "02:00:00:00:00:06", 0))
            Link.phones.add(other)
            Session.begin("iPhone", 0, true)
            Link.connect(app, other)
            settle()
            assertFalse(Wired.active)
            daemon!!.phoneUp(5)
            settle()
            assertEquals("插着的可能就是它，先等", 0, dials)
        } finally {
            wired("running", false)
        }
        Bluetooth.takeOver(false)
        settle()
        assertEquals("关着自动连接也要连，是用户点的", 1, dials)
    }

    /** 入口发出去的时间记着：手机来了、用户取消了才清，串口断了不清。等着换有线的时候不再叫手机。 */
    @Test
    fun remembersWhenTheEntranceWentOut() {
        daemon!!.phoneUp(4)
        assertEquals(0, Bluetooth.offered)
        credentialsSent()
        assertTrue(Bluetooth.offered > 0)
        try {
            wired("waiting", true)
            settle(5_000)
            assertEquals("等着的时候不叫", 0, field("called").getInt(null))
        } finally {
            wired("waiting", false)
        }
        settle(1_200)
        assertEquals("不等了就接着叫", 1, field("called").getInt(null))
        daemon!!.tell(0x1f7, 0, 0)
        assertTrue("收不回来", Bluetooth.offered > 0)
        Bluetooth.joined()
        assertEquals(0, Bluetooth.offered)
    }

    @Test
    fun keepsTheHotspotWhileThePhoneIsElsewhere() {
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(2_900)
        assertEquals("", Session.hint)
        settle(100)
        assertEquals("请在手机 Wi-Fi 里选 ${Hotspot.ssid()}", Session.hint)
        settle(68_000)
        assertEquals("叫完三次还在等", Session.CONNECTING, Session.state)
        assertEquals("不断开、不重连", 0 to 1, hangups to dials)
        assertTrue("热点没动", Hotspot.up)
        settle(2_000)
        assertEquals(Session.FAILED, Session.state)
        assertEquals("手机没有连上车机热点", Session.error)
        assertEquals(1 to 1, hangups to dials)
        assertTrue("报错以后热点也还在", Hotspot.up)
        // 重试：先重起热点，好了再连
        press()
        assertEquals(1, dials)
        hotspotTurns(started = true, up = true)
        assertEquals(2, dials)
    }

    /** 朋友 2026-12-23 的日志：手机先连了记录仪的 Wi-Fi，用户过了一会儿才手动选车机热点。 */
    @Test
    fun aKnownPhoneThatIsPickedByHandGoesOn() {
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(40_000)
        inside = true
        Bluetooth.entered()
        settle()
        assertEquals("进来了就不用提示了", "", Session.hint)
        Bluetooth.joined()
        settle(80_000)
        assertEquals(0 to 1, hangups to dials)
        assertTrue(Hotspot.up)
    }

    /** 这里没有真手机应答，iAP2 链路十几秒就判断开。要等更久的测试把它拿掉，只看等待和重连。 */
    private fun phoneAnswers() = field("session").set(null, null)

    /** 朋友那台车机 2026-12-22 的日志：第一次连，手机过了 38 秒才入网，这之前热点被一遍遍重起。 */
    @Test
    fun waitsForAPhoneThatIsNew() {
        Prefs.met("02:00:00:00:00:04", false)
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(3_000)
        assertTrue(Session.hint.contains("使用 CarPlay"))
        settle(35_000)
        assertEquals("不催、不断开", 0 to 0, field("called").getInt(null) to hangups)
        inside = true
        Bluetooth.entered()
        settle()
        assertEquals("进来了就不用提示了", "", Session.hint)
        settle(3_000)
        assertEquals("进来了还没连投屏，再叫它", 1, field("called").getInt(null))
        Bluetooth.joined()
        settle(60_000)
        assertEquals(0 to 1, hangups to dials)
        assertTrue("以后按熟手机来", Prefs.met("02:00:00:00:00:04"))
    }

    /** 熟手机进了热点：1.2 秒没来连就再叫，不等满 3 秒；这之内来了就不多叫。 */
    @Test
    fun callsAgainSoonAfterThePhoneIsIn() {
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(900)
        inside = true
        Bluetooth.entered()
        settle(1_100)
        assertEquals("大多数这时已经来了", 0, field("called").getInt(null))
        settle(200)
        assertEquals("比原来的 3 秒早", 1, field("called").getInt(null))
        settle(2_800)
        assertEquals("以后还是隔 3 秒", 1, field("called").getInt(null))
        settle(200)
        assertEquals(2, field("called").getInt(null))
        Bluetooth.joined()
        settle(60_000)
        assertEquals(0 to 1, hangups to dials)
    }

    @Test
    fun givesUpOnANewPhoneWithoutRebuilding() {
        Prefs.met("02:00:00:00:00:04", false)
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(62_000)
        assertEquals(Session.CONNECTING, Session.state)
        settle(12_000)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(1 to 1, hangups to dials)
        assertTrue("热点没动", Hotspot.up)
    }

    @Test
    fun neverRebuildsTheHotspotUnderAPhone() {
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(11_000)
        // 刚要放弃时它进来了：重新数
        inside = true
        Bluetooth.entered()
        settle(4_000)
        assertEquals(0, hangups)
        settle(9_000)
        assertEquals("只重连串口", 1 to 2, hangups to dials)
        assertTrue(Hotspot.up)
        credentialsSent()
        phoneAnswers()
        settle(12_000)
        assertEquals("手机连上了热点，但没有开始投屏", Session.error)
        press()
        assertEquals("点重试也不重起", 3, dials)
        assertTrue(Hotspot.up)
    }

    @Test
    fun aPhoneThatJoinsIsLeftAlone() {
        daemon!!.phoneUp(4)
        credentialsSent()
        Bluetooth.joined()
        Bluetooth.release()
        settle(60_000)
        assertEquals(1, hangups)
        assertEquals(1, dials)
    }

    @Test
    fun cancellingStopsTheRebuild() {
        daemon!!.phoneUp(4)
        credentialsSent()
        phoneAnswers()
        settle(73_000)
        press()                                         // 重试会重起热点
        Link.cancel()
        settle()
        hotspotTurns(started = true, up = true)
        settle(60_000)
        assertEquals(Session.IDLE, Session.state)
        assertEquals("用户取消了，热点好了也不自己连", 1, dials)
        // 只管这一次：以后系统重开 Wi-Fi，热点再起来照样自动连
        hotspotTurns(started = true, up = true)
        assertEquals(2, dials)
    }

    @Test
    fun theTimerRunsFromThePress() {
        Prefs[Prefs.AUTO_CONNECT] = 0
        Prefs.lastPhone = "02:00:00:00:00:04"
        press()
        val began = Session.startedAt
        settle(3_000)
        daemon!!.phoneUp(4)
        daemon!!.tell(0x1f6, 0, 0, 0)
        assertEquals(began, Session.startedAt)
    }

    @Test
    fun readsTheResultBelowTheGuardLine() {
        val dir = File(app.filesDir, "run")
        fun result(s: String): String? = Bluetooth.register(dir, object : Bluetooth.Outside {
            override fun service(): IBinder? = null
            override fun root(cmd: String): String? { File(dir, "btreg.txt").writeText(s); return null }
        })
        assertEquals(null, result("guard 连串口：补上了\nguard 断开手机：补上了\nok 补登记了\n"))
        assertEquals(null, result("guard 断开手机：补不上，不认识这一版蓝牙库\nok 早就登记了\n"))
        assertEquals("蓝牙库还没初始化", result("guard 补上了\nno 蓝牙库还没初始化\n"))
        assertTrue(result("guard 补上了\n")!!.startsWith("补登记的程序没有跑起来"))
    }

    @Test
    fun skipsLookBinderCallsUnlessVerbose() {
        stop()
        Logs.verbose = false
        val quiet = Daemon()
        daemon = quiet
        Bluetooth.start(app)
        bt = (field("bt").get(null) as Handler).looper
        settle()
        assertEquals("关闭调试日志时不查配对表快照", 0, quiet.count(153))
        assertEquals("只剩 leftover 查一次串口状态", 1, quiet.count(134))
        assertEquals("只查占用槽位的设备名，不跑 look() 的 1..6 循环", 2, quiet.count(75))

        try {
            stop()
            Logs.clear()
            Logs.verbose = true
            val loud = Daemon()
            daemon = loud
            Bluetooth.start(app)
            bt = (field("bt").get(null) as Handler).looper
            settle()
            assertEquals("开启调试日志时查一次配对表", 1, loud.count(153))
            assertTrue("开启调试日志时跑完 0..8 串口状态查询", loud.count(134) >= 10)
            assertTrue("开启调试日志时跑完 1..6 设备名查询", loud.count(75) >= 6)
            val cursor = LogRing.Cursor(64)
            Logs.all.read(cursor)
            val lines = (0 until cursor.count).mapNotNull { cursor.text[it] }
            assertTrue(lines.any { it.startsWith("蓝牙：苹果串口开关") })
            assertTrue(lines.any { it.startsWith("蓝牙：串口 0 状态") })
            assertTrue(lines.any { it.startsWith("蓝牙：手机 4 ") })
        } finally {
            Logs.verbose = false
        }
    }

    @Test
    fun startupReusesSingleSlotSnapshotAndCutsTransactions() {
        stop()
        settings.clear()
        settings[14] = 3
        settings[25] = 3
        Prefs.lastPhone = "02:00:00:00:00:05"
        val d = Daemon().apply { phone = 25 }
        daemon = d
        Bluetooth.start(app)
        bt = (field("bt").get(null) as Handler).looper
        settle()

        assertEquals(1, dials)
        assertEquals(25, dialed)
        assertEquals(0x83, settings[25])
        assertEquals("join -> greet -> dialNow 最多扫一遍 1..35 地址", 35, d.count(74))
        assertEquals("不跑 look() 的 PAIRED", 0, d.count(153))
        assertTrue("here() 只查占用槽位的电话编号", d.count(76) <= 2)
        assertTrue("clearOthers() 只查占用槽位的服务设定", d.count(81) <= 2)
        // 优化前该流程（look 16 + device 25 + queue/greet/dialNow 3×here 81 + phones 41 + clearOthers 34 + 其余 10）共 207 次同步 Binder 调用
        val unoptimizedBaseline = 207
        assertTrue(
            "启动同步 Binder 调用应至少减少 60%（基线 $unoptimizedBaseline，实际 ${d.transactions}）",
            d.transactions * 100 <= unoptimizedBaseline * 40,
        )
    }

    @Test
    fun deviceUpAndDownReuseSlotSnapshotAndCutTransactions() {
        stop()
        settings.clear()
        settings[14] = 3
        settings[25] = 3
        val d = Daemon()
        daemon = d
        Bluetooth.start(app)
        bt = (field("bt").get(null) as Handler).looper
        settle()

        d.resetCounts()
        d.phoneUp(25)
        assertEquals(1, dials)
        assertEquals(25, dialed)
        assertEquals("DEVICE_UP 只扫一遍 1..35 地址", 35, d.count(74))
        assertTrue("here() 跳过空槽位", d.count(76) <= 2)
        assertTrue("clearOthers() 跳过空槽位", d.count(81) <= 2)
        // 优化前该 DEVICE_UP（2×here 54 + phones 41 + clearOthers 34 + 其余 8）共 137 次同步 Binder 调用
        val unoptimizedDeviceUp = 137
        assertTrue(
            "DEVICE_UP 同步 Binder 调用应至少减少 50%（基线 $unoptimizedDeviceUp，实际 ${d.transactions}）",
            d.transactions * 100 <= unoptimizedDeviceUp * 50,
        )

        // 拨号等待中手机断开：DEVICE_DOWN 复用单次快照完成 here()、phones() 与 giveBack()
        d.resetCounts()
        d.phoneDown(25)
        assertEquals("DEVICE_DOWN 只扫一遍 1..35 地址", 35, d.count(74))
        assertEquals("HANDSFREE 在单次 pass 内只查一次", 1, d.count(27))
        assertEquals(3, settings[25])
        assertEquals(-1, undo)
        // 若另一台仍在电话连接上，DEVICE_DOWN 的 here() + phones() 同样复用同一快照
        d.resetCounts()
        d.phone = 25
        d.tell(0xd1, 14, -108, 1, 0, 1)
        assertEquals(35, d.count(74))
        assertTrue("DEVICE_DOWN 的 here() 跳过空槽位", d.count(76) <= 2)
    }

    @Test
    fun dialNowReadsUpdatedSettingAfterProfileMutations() {
        // 1. giveBack() 修改了当前手机的 CONNECT_PROFILE：dialNow() 必须读到更新后的设定（0x03），再补上 0x80 才能连上串口
        settings[5] = 0x83
        Undo.of(app).note(Undo.PROFILES, 5 shl 8 or 3)
        daemon!!.phoneUp(5)
        assertEquals(1, dials)
        assertEquals(5, dialed)
        assertEquals(0x83, settings[5])
        assertEquals(5 shl 8 or 3, undo)

        // 2. clearOthers() 修改了另一台手机的 CONNECT_PROFILE：缓存失效后 dialNow() 重新读取当前手机设定
        daemon!!.tell(0x1f6, 0, -108, 0)
        daemon!!.phoneDown(5)
        settings[4] = 0x83
        settings[5] = 3
        daemon!!.resetCounts()
        daemon!!.phoneUp(5)
        assertEquals(2, dials)
        assertEquals(5, dialed)
        assertEquals(0, settings[4])
        assertEquals(0x83, settings[5])
        assertEquals(5 shl 8 or 3, undo)
        // 4 号被 strip 改写后，5 号的设定在 dialNow() 里被重新读取（初次读 5 + clearOthers 读 4 + strip 读 4 + 重读 5 = 4 次）
        assertTrue("clearOthers 改写后应重新读取目标手机设定", daemon!!.count(81) >= 4)
    }
}
