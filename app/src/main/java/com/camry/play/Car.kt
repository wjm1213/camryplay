package com.camry.play

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * 车辆侧：昼夜、车速、HUD、仪表、方控。
 *
 * 用的都是车机自带的东西，我们只有薄薄一层调用：
 * - 仪表和 HUD：先锋的仪表类库（[Pioneer]）。
 * - 昼夜：先锋的类库跟车灯；用不了就问适配层服务（[Pal]）。
 * - 车速：适配层服务，有变化才通知；它不支持就收先锋的车速脉冲；都没有就是 -1，由设置里的默认车速顶上。
 * - 方控：适配层服务。
 * - 仪表指南针：手机导航期间收系统的 GPS 和陀螺仪（[Heading]）。
 * - 音源和麦克风：先锋的类库，怎么用在 [Route] 里。
 *
 * 所有对车机的调用都在一个专门的线程（"car"）上做，主线程不等它。没有事件时这个线程不醒。
 * 实机上还没有验证过：每一项现在走的是哪条路、为什么不行，调试页「车机状态」里看得到。
 */
@SuppressLint("ApplySharedPref")   // 「正在加载」那一笔必须先落盘再动手，见 attempt
object Car : HudFeed.Out {
    /** 车灯是否开着（黑夜）。只在主线程读写。 */
    var night = false
        set(v) {
            if (field == v) return
            field = v
            onNight?.run()
        }
    var onNight: Runnable? = null

    /** 当前车速（km/h）；取不到是 -1。哪个线程都能读。 */
    @Volatile var speed = -1

    /** 最近一次方向盘按键：0 上一首、1 下一首、2 播放暂停；没有是 -1。只在主线程读写。 */
    var key = -1
    var keyAt = 0L
    var onKey: Runnable? = null

    /**
     * 车型：燃油是 819B，混动是 813B。原厂的 sysd 开机时按车写进系统属性，开着不会变，只读一次。
     * 读不到就是「Camry」，不猜是哪一种。
     */
    val model: String by lazy { property("ProductType").ifBlank { "Camry" } }

    /** 原厂 sysd 写的系统属性，读不到是空的。 */
    private fun property(name: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "sysdconf.com.$name") as? String
    } catch (e: Exception) {
        null
    }.orEmpty()

    /** 正在播放的曲目；没有时歌名是空的。只在主线程读写。 */
    var title = ""
    var artist = ""
    var album = ""

    /** 调试页能发的几种转向，和它们对应的手机动作编号。 */
    val TURNS = arrayOf("左转", "右转", "直行", "掉头", "环岛", "到达")
    val MANEUVERS = intArrayOf(1, 2, 3, 4, 6, 12)

    /** 各项的状态，给调试页看：第一个字符 + 正常、- 异常、? 还没接上，后面是说明。 */
    @Volatile var meterState = "?未接入"; private set
    @Volatile var nightState = "?未接入"; private set
    @Volatile var speedState = "?未接入"; private set
    @Volatile var sourceState = "?未接入"; private set
    @Volatile var voiceState = "?未接入"; private set
    val keyState: String get() = pal?.keys ?: "?未接入"

    /** 仪表要求重发后等多久补发。原厂服务和我们同时收到通知，要排在它后面。 */
    private const val RESEND_MS = 500L

    private val main = Handler(Looper.getMainLooper())
    private var car: Handler? = null
    private var pioneer: Pioneer? = null
    private var meter = false
    private var meterAsks = false
    @Volatile private var pal: Pal? = null
    private var guard: SharedPreferences? = null
    // 上一次发转向失败的原因：同一个原因只记一次日志，免得导航时每秒一行
    private var turnProblem: String? = null
    // HUD 上现在是哪个转向，没有是 -1。HudFeed 的线程写，车机线程补发时读
    @Volatile private var shownTurn = -1
    @Volatile private var shownDistance = 0
    @Volatile private var shownRoad = ""
    // 仪表指南针。[heading]、[locations] 只在车机线程用
    private val heading = Heading()
    private var locations: LocationManager? = null
    @Volatile private var following = false
    // 四个回调都要写全：车机的系统里后三个没有默认实现，叫到没写的会崩
    private val onFix = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (!following) return            // 退订之前已经排上队的
            val first = heading.dir < 0
            val scale = heading.scale
            val moved = heading.fix(l, speed)
            if (heading.scale != scale) Logs.core("指南针：转弯比例校到 ${heading.scale}")
            if (!moved) return
            if (first) Logs.core("指南针：拿到方向 ${heading.dir.toInt()} 度（${if (l.hasBearing()) "GPS 给的" else "按两点位置算的"}）")
            sendNavi()
        }

        @Deprecated("系统老接口")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) = Logs.warn("指南针：车机的 GPS 没开")
    }

    /** 仪表要求重发时，等原厂那一次写完了，再把我们的箭头写回去。 */
    private val resend = Runnable {
        val m = shownTurn
        if (m >= 0) {
            Logs.core("HUD 补发：动作 $m，$shownDistance 米，$shownRoad")
            sendTurn(m, shownDistance, shownRoad, ::turnResult)
        } else if (heading.dir >= 0) {
            clearTurn(::turnResult)
        }
    }

    /** 仪表来要曲目或音源时，也等原厂应答完了再发。两个通知挨着来只发一次。 */
    private val resendTrack = Runnable { Cast.trackAgain() }

    /** 用户切到爱趣听时做的事，[start] 时填好。 */
    private var flow: Runnable? = null

    private val fromCar = object : Pioneer.Events, Pal.Events {
        override fun night(night: Boolean) {
            main.post {
                Car.night = night
                HomeBridge.onCarChanged()
            }
        }

        override fun gyro(rate: Float, ms: Int) {
            if (following && heading.gyro(rate, ms, speed)) sendNavi()
        }

        override fun speed(kmh: Int) {
            speed = kmh
            HomeBridge.onCarChanged()
        }

        override fun key(key: Int) {
            main.post { pressed(key) }
        }

        override fun meterAsks() {
            Logs.core("仪表要求重发导航信息，原厂导航可能会盖掉 HUD 箭头")
            val h = car ?: return
            h.removeCallbacks(resend)
            h.postDelayed(resend, RESEND_MS)
        }

        override fun meterAsksTrack(source: Boolean) {
            Logs.v { if (source) "仪表来要音源" else "仪表来要曲目" }
            main.removeCallbacks(resendTrack)
            main.postDelayed(resendTrack, RESEND_MS)
        }

        override fun source() = Route.refresh(pioneer)

        override fun voice(down: Boolean) = Cast.siriKey(down)

        override fun flowPicked() {
            flow?.run()
        }

        override fun mode() = Cast.modeKey()

        override fun phone(down: Boolean) = Cast.phoneKey(down)

        override fun otherKey(code: Int) = Cast.otherKey(code)

        // 适配层握完手了：它不给车速的话，改收车速脉冲
        override fun attached() {
            val p = pioneer ?: return
            val looper = Looper.myLooper() ?: return
            if (pal?.speed?.get(0) == '-' && speedState[0] != '+') speedState = attempt("speed", "车速类库") {
                p.openSpeed(this, looper)
                "+车速脉冲"
            }
        }
    }

    /** app 启动时在主线程调一次。 */
    fun start(context: Context) {
        if (car != null) return
        val app = context.applicationContext
        flow = Runnable { Boot.flow(app) }
        val t = HandlerThread("car")
        t.start()
        val h = Handler(t.looper)
        car = h
        h.post { connect(app, t.looper) }
    }

    /** 调试页点「重新检测」：上次加载时把进程弄死、因此被跳过的类库，再试一次。 */
    fun retry(context: Context) {
        val h = car ?: return
        val app = context.applicationContext
        h.post {
            val g = guard ?: return@post
            if (g.all.isEmpty()) return@post
            g.edit().clear().commit()
            connect(app, h.looper)
            fromCar.attached()
        }
    }

    private fun connect(app: Context, looper: Looper) {
        guard = app.getSharedPreferences("car", Context.MODE_PRIVATE)
        val p = pioneer ?: Pioneer().also { pioneer = it }
        locations = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager?

        if (!meter) meterState = attempt("meter", "仪表类库") {
            p.openMeter()
            meter = true
            "+已接上，地图是${if (p.amap()) "高德" else "腾讯"}"
        }
        // 接不上不影响别的，只是箭头被原厂盖掉时不会补发
        if (meter && !meterAsks) attempt("meterAsks", "仪表回调") {
            p.openMeterAsks(fromCar)
            meterAsks = true
            "+已接上"
        }
        if (nightState[0] != '+') nightState = attempt("night", "昼夜类库") {
            val now = p.openNight(fromCar)
            fromCar.night(now)
            "+跟车灯"
        }

        if (sourceState[0] != '+') sourceState = attempt("source", "音源类库") {
            p.openSource(fromCar)
            p.giveMic(app.packageName)        // 上次在录音时进程死了的话，麦克风还记在我们名下
            "+已接上"
        }

        if (voiceState[0] != '+') voiceState = attempt("voice", "按键类库") {
            p.openKeys(app, fromCar)
            "+已接上"
        }

        // 适配层服务：切歌只有它；车速先问它；昼夜在上面不行时问它
        if (pal == null) {
            val l = Pal(Handler(looper), fromCar)
            l.wantSpeed = true
            l.wantNight = nightState[0] != '+'
            if (l.bind(app)) pal = l else Logs.warn("车机上没有适配层服务，方控收不到")
        }
        if (pal == null && speedState[0] != '+') speedState = attempt("speed", "车速类库") {
            p.openSpeed(fromCar, looper)
            "+车速脉冲"
        }
    }

    /**
     * 试着接上一项先锋类库，返回它的状态。
     *
     * 类不在、本地库加载不了会抛错，接住记下原因。本地库要是直接把进程弄死，我们接不住，而 app 又是开机自启的，
     * 会变成反复启动反复死。所以动手之前先落盘记一笔，成功或者抛错之后擦掉；下次启动看到这一笔还在，
     * 就知道上次死在这里，这一项跳过，等用户在调试页点「重新检测」再试。
     */
    private fun attempt(name: String, what: String, open: () -> String): String {
        val g = guard ?: return "?未接入"
        if (g.getBoolean(name, false)) {
            Logs.warn("上次加载${what}时进程死了，这次跳过（调试页「重新检测」会再试）")
            return "-上次加载时崩了"
        }
        g.edit().putBoolean(name, true).commit()
        val state = try {
            open()
        } catch (e: Throwable) {
            Logs.warn("${what}用不了：${e.javaClass.simpleName} ${e.message ?: ""}")
            "-" + when (e) {
                is NoClassDefFoundError, is ClassNotFoundException -> "车机上没有这个类库"
                is UnsatisfiedLinkError -> "本地库加载不了"
                else -> e.message ?: e.javaClass.simpleName
            }
        }
        g.edit().remove(name).commit()
        return state
    }

    /** 在车机线程上做一件和音源有关的事。音源类库用不了时给 null。 */
    internal fun onSource(delay: Long = 0, what: (Pioneer?) -> Unit) {
        car?.postDelayed({ what(pioneer?.takeIf { it.hasSource() }) }, delay)
    }

    /** 车速那一行的说明：适配层给的优先，其次车速脉冲。 */
    fun speedText(): String {
        val p = pal?.speed
        val state = if (p != null && p[0] == '+') "+适配层服务" else if (speedState[0] == '+') speedState else p ?: speedState
        return if (state[0] == '+' && speed >= 0) "$state，现在 $speed km/h" else state
    }

    /** 昼夜那一行的说明。 */
    fun nightText(): String {
        if (nightState[0] == '+') return nightState
        val p = pal?.night ?: return nightState
        return if (p[0] == '+') "+适配层服务" else nightState
    }

    private fun pressed(k: Int) {
        key = k
        keyAt = System.currentTimeMillis()
        onKey?.run()
        Cast.mediaKey(k)
    }

    // ---------------------------------------------------------------- 发到仪表、HUD

    /**
     * 把一个转向显示到 HUD 和仪表。[maneuver] 是手机的动作编号；图标编号按车机当前选的地图换算。
     * 哪个线程都能调；[done] 在主线程上被叫到，成功给 null，失败给原因。
     */
    fun sendTurn(maneuver: Int, distance: Int, road: String, done: ((String?) -> Unit)?) {
        onCar(done) { p ->
            val amap = p.amap()
            val code = Turns.code(maneuver, amap)
            val ok = p.turn(amap, code, distance, road, heading.dir)
            Logs.v { "HUD 发送：图标 $code，$distance 米，${if (ok) "已接收" else "没有接收"}" }
            if (ok) null else "仪表没有接收"
        }
    }

    fun clearTurn(done: ((String?) -> Unit)?) {
        onCar(done) { p ->
            val ok = p.clear(p.amap(), heading.dir)
            Logs.v { "HUD 发送：收回，${if (ok) "已接收" else "没有接收"}" }
            if (ok) null else "仪表没有接收"
        }
    }

    /**
     * 手机导航期间（而且指南针开关开着）让仪表的指南针跟着车头转。每次导航信息变了都会叫，没变化就立刻返回。
     * 只在这期间收 GPS 和陀螺仪。结束时把方向作废：不再更新的指针会指错，不如交还原厂。
     */
    fun compass(on: Boolean) {
        val h = car ?: return
        if (on == following) return
        following = on
        h.post { if (on) follow() else unfollow() }
    }

    @SuppressLint("MissingPermission")        // 目标版本 22，安装时就给了
    private fun follow() {
        try {
            locations?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, onFix, Looper.myLooper())
        } catch (e: Exception) {
            Logs.warn("指南针用不了：${e.message ?: e.javaClass.simpleName}")
            return
        }
        // 接不上不影响别的，只是指针 1 秒才动一次
        val looper = Looper.myLooper() ?: return
        attempt("gyro", "陀螺仪类库") {
            pioneer?.openGyro(fromCar, looper)
            "+已接上"
        }
    }

    private fun unfollow() {
        locations?.removeUpdates(onFix)
        pioneer?.closeGyro()
        val sent = heading.dir >= 0
        heading.reset()
        if (sent) clearTurn(::turnResult)
    }

    /** 把现在该有的重发一遍：有箭头就连箭头带方向，没有就只发方向，仪表上别人留下的箭头会清掉。 */
    fun sendNavi() {
        val m = shownTurn
        if (m >= 0) sendTurn(m, shownDistance, shownRoad, ::turnResult) else clearTurn(::turnResult)
    }

    /** 把曲目显示到仪表。三个都给空串是清掉。 */
    fun sendTrack(title: String, artist: String, album: String, done: ((String?) -> Unit)?) {
        onCar(done) { p -> if (p.track(title, artist, album)) null else "仪表没有接收" }
    }

    /** 仪表里爱趣听的名字刚改过：补发音源列表，「选择音源」里才会跟着变。哪个线程都能调。 */
    fun sendSources() {
        onCar({ if (it != null) Logs.warn("仪表音源列表没有补发：$it") }) { p ->
            if (!p.hasSource()) "音源类库用不了"
            else if (p.sources(property("hasAUX").toBoolean())) null
            else "仪表没有接收"
        }
    }

    /** 让「播报降音」开关跟车机的「导航混音」一致，变了才叫 [changed]。都在主线程上。 */
    fun readDuck(changed: () -> Unit) = onCar(null) { p ->
        val now = p.duck()
        main.post {
            if ((now == 0 || now == 1) && Prefs[Prefs.DUCK] != now) {
                Prefs[Prefs.DUCK] = now
                changed()
            }
        }
        null
    }

    /** 开关动了，改车机的「导航混音」。没改成就照实际情况拨回去，叫 [failed]。 */
    fun writeDuck(failed: () -> Unit) {
        val on = Prefs.on(Prefs.DUCK)
        onCar({
            if (it == null) Logs.core("车机的导航混音：${if (on) "音乐衰减输出" else "直混"}")
            else {
                Logs.warn("车机的导航混音没有改成：$it")
                readDuck(failed)
            }
        }) { p -> if (p.duck(on)) null else "车机没有接收" }
    }

    private fun onCar(done: ((String?) -> Unit)?, what: (Pioneer) -> String?) {
        val h = car
        if (h == null) {
            if (done != null) main.post { done("车辆侧还没有启动") }
            return
        }
        h.post {
            val p = pioneer
            val problem = if (p == null || !meter) meterState.substring(1) else try {
                what(p)
            } catch (e: Throwable) {
                e.message ?: e.javaClass.simpleName
            }
            if (done != null) main.post { done(problem) }
        }
    }

    // 导航时的转向（HudFeed 调，每秒最多一次）：出现、换转向、收回记核心日志，只是距离变了不记；失败的原因变了才记
    override fun turn(maneuver: Int, distance: Int, road: String) {
        if (maneuver != shownTurn || road != shownRoad) {
            Logs.core("HUD ${if (shownTurn < 0) "显示" else "换成"}：动作 $maneuver，$distance 米，$road（车速 $speed）")
        }
        shownDistance = distance
        shownRoad = road
        shownTurn = maneuver
        sendTurn(maneuver, distance, road, ::turnResult)
    }

    override fun clear(why: String) {
        Logs.core("HUD 收回：$why")
        shownTurn = -1
        clearTurn(::turnResult)
    }

    private fun turnResult(problem: String?) {
        if (problem == turnProblem) return
        turnProblem = problem
        if (problem != null) Logs.warn("HUD 没发出去：$problem") else Logs.v { "HUD 恢复正常" }
    }
}
