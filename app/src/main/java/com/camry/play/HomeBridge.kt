package com.camry.play

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.Locale

/**
 * 原厂桌面三卡统一联动桥接：
 * - 右上方「爱趣听」媒体桥 (com.tencent.wecarflow)：歌名/歌手/专辑/播放状态/本地封面 URL + 切歌控制；
 * - 左侧 715×510 地图/看板桥 (com.tencent.wecarnavi)：双槽 Surface 仲裁 + 实时状态/车速/TBT 导航/封面 URL；
 * - 右下方「丰云悦享」动态仪表卡片 (com.gtmc.app.fengyunyx.widget.*)：2 行状态 + 4 档圆环（Float.parseFloat 安全）。
 */
object HomeBridge {
    const val ACTION_MEDIA_STATE = "com.opencamry.carplay.ACTION_MEDIA_STATE"
    const val ACTION_MEDIA_CONTROL = "com.opencamry.carplay.ACTION_MEDIA_CONTROL"
    const val WECARFLOW_PKG = "com.tencent.wecarflow"

    const val ACTION_DASHBOARD_STATE = "com.opencamry.carplay.ACTION_DASHBOARD_STATE"
    const val WECARNAVI_PKG = "com.tencent.wecarnavi"

    const val ACTION_GET_LOGIN = "com.gtmc.app.fengyunyx.widget.get.login"
    const val ACTION_GET_MESSAGE = "com.gtmc.app.fengyunyx.widget.get.message"
    const val ACTION_GET_SCORE = "com.gtmc.app.fengyunyx.widget.get.score"
    const val ACTION_SEND_LOGIN = "com.gtmc.app.fengyunyx.widget.send.login"
    const val ACTION_SEND_MESSAGE = "com.gtmc.app.fengyunyx.widget.send.message"
    const val ACTION_SEND_SCORE = "com.gtmc.app.fengyunyx.widget.send.score"
    const val ACTION_SET_WIDGET_CONFIG = "com.opencamry.carplay.ACTION_SET_WIDGET_CONFIG"

    const val RING_SMART = "smart"
    const val RING_CLOCK = "clock"
    const val RING_DATE_TIME = "date_time"
    const val RING_SPEED = "speed"

    private const val PREF_NAME = "home_bridge"
    private const val KEY_RING_MODE = "ring_mode"
    private const val CLOCK_TICK_MS = 15_000L
    private val SHORT_WEEKDAYS = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    /** 纯状态机双槽 Surface 仲裁器：主屏全屏 > 投屏中的首页 715×510 小窗 > null。 */
    class SurfaceArbiter(private val sink: (Surface?, Boolean, Long) -> Unit) {
        companion object {
            const val PRIMARY_WAIT_MS = 300L
            const val SECONDARY_WAIT_MS = 800L
        }

        private var primary: Surface? = null
        private var secondary: Surface? = null
        private var streaming = false
        private var activeTarget: Surface? = null

        @Synchronized
        fun setPrimary(s: Surface?) {
            primary = s
            val next = computeTarget()
            if (s != null || next !== activeTarget) {
                activeTarget = next
                val toSec = next != null && next === secondary && primary == null
                sink(next, toSec, PRIMARY_WAIT_MS)
            }
        }

        @Synchronized
        fun setSecondary(s: Surface?) {
            val old = secondary
            secondary = s
            val next = computeTarget()
            if (next !== activeTarget) {
                activeTarget = next
                val toSec = next != null && next === secondary && primary == null
                sink(next, toSec, SECONDARY_WAIT_MS)
            }
            if (old != null && old !== s) {
                try {
                    old.release()
                } catch (_: Throwable) {
                }
            }
        }

        @Synchronized
        fun setStreaming(on: Boolean) {
            streaming = on
            val next = computeTarget()
            if (next !== activeTarget) {
                activeTarget = next
                val toSec = next != null && next === secondary && primary == null
                sink(next, toSec, SECONDARY_WAIT_MS)
            }
        }

        @Synchronized
        fun active(): Surface? = activeTarget

        @Synchronized
        fun usingSecondary(): Boolean = activeTarget != null && activeTarget === secondary && activeTarget !== primary

        private fun computeTarget(): Surface? = when {
            primary != null -> primary
            streaming && secondary != null -> secondary
            else -> null
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var sp: SharedPreferences? = null

    private val arbiter = SurfaceArbiter { target, _, waitMs ->
        Video.surface(target, waitMs)
    }

    @Volatile private var streaming = false
    @Volatile private var primaryVisible = false
    @Volatile private var mediaTitle = ""
    @Volatile private var mediaArtist = ""
    @Volatile private var mediaAlbum = ""
    @Volatile private var mediaDurationMs = 0L
    @Volatile private var mediaElapsedMs = 0L
    @Volatile private var mediaPlaying = false
    @Volatile private var callState = 0
    @Volatile private var navActive = false
    @Volatile private var navAction = 0
    @Volatile private var navDistance = 0
    @Volatile private var navRoad = ""

    private var lastMediaKey = ""
    private var lastDashKey = ""
    private var lastFyMsgKey = ""
    private var lastFyScoreKey = -1

    private val clockTick = object : Runnable {
        override fun run() {
            pushFengYun(sendMsg = false, sendScore = true, force = false)
            main.postDelayed(this, CLOCK_TICK_MS)
        }
    }

    private val sessionListener = Runnable {
        broadcastDashboardState(false)
        pushFengYun(sendMsg = true, sendScore = true, force = false)
    }

    fun start(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        ArtworkServer.start()
        updateStreamingFlag(streaming)
        Session.listen(sessionListener)
        main.removeCallbacks(clockTick)
        main.postDelayed(clockTick, 3000L)
        main.post { pushAllNow() }
    }

    fun setPrimarySurface(surface: Surface?) {
        arbiter.setPrimary(surface)
    }

    fun setSecondarySurface(surface: Surface?): Boolean {
        arbiter.setSecondary(surface)
        return true
    }

    fun setPrimaryVisible(visible: Boolean) {
        primaryVisible = visible
        broadcastDashboardState(true)
    }

    fun setStreaming(on: Boolean) {
        streaming = on
        updateStreamingFlag(on)
        arbiter.setStreaming(on)
        if (!on) {
            mediaTitle = ""
            mediaArtist = ""
            mediaAlbum = ""
            mediaDurationMs = 0L
            mediaElapsedMs = 0L
            mediaPlaying = false
            callState = 0
            navActive = false
            ArtworkServer.update(null)
        }
        broadcastMediaState(true)
        broadcastDashboardState(true)
        pushFengYun(sendMsg = true, sendScore = true, force = true)
    }

    fun onTrack(title: String, artist: String, album: String, durationMs: Long, elapsedMs: Long, playing: Boolean) {
        mediaTitle = title
        mediaArtist = artist
        mediaAlbum = album
        if (durationMs > 0L) mediaDurationMs = durationMs
        if (elapsedMs >= 0L) mediaElapsedMs = elapsedMs
        mediaPlaying = playing
        broadcastMediaState(false)
        broadcastDashboardState(false)
    }

    fun onArtwork(id: Int, data: ByteArray) {
        if (data.isEmpty()) return
        if (ArtworkServer.update(data)) {
            Logs.v { "收到专辑封面 #$id (${data.size} B) -> ${ArtworkServer.url}" }
            broadcastMediaState(true)
            broadcastDashboardState(true)
        }
    }

    fun onCall(state: Int) {
        callState = state
        broadcastDashboardState(false)
        pushFengYun(sendMsg = true, sendScore = false, force = true)
    }

    fun onRoute(active: Boolean, action: Int, distance: Int, road: String) {
        navActive = active
        navAction = if (active) mapNavActionForDashboard(action) else 0
        navDistance = distance
        navRoad = road
        broadcastDashboardState(false)
    }

    private fun updateStreamingFlag(on: Boolean) {
        val ctx = appCtx ?: return
        try {
            val dir = File(ctx.filesDir, "run")
            val flag = File(dir, "streaming.flag")
            if (on) {
                if (!dir.exists()) dir.mkdirs()
                FileOutputStream(flag).use {
                    it.write("${Process.myPid()}\n".toByteArray(Charsets.UTF_8))
                }
            } else if (flag.exists()) {
                flag.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun onCarChanged() {
        broadcastDashboardState(false)
        pushFengYun(sendMsg = true, sendScore = true, force = false)
    }

    fun setRingMode(mode: String) {
        val norm = normalizeRingMode(mode)
        sp?.edit()?.putString(KEY_RING_MODE, norm)?.apply()
        lastFyScoreKey = -1
        pushFengYun(sendMsg = false, sendScore = true, force = true)
    }

    private fun getRingMode(): String = normalizeRingMode(sp?.getString(KEY_RING_MODE, RING_SMART))

    fun handleMediaControl(cmd: String?) {
        if (cmd == null) return
        if (cmd == "query") {
            broadcastMediaState(true)
            return
        }
        Cast.bridgeMediaCmd(cmd)
    }

    fun pushAllNow() {
        broadcastMediaState(true)
        broadcastDashboardState(true)
        pushFengYun(sendMsg = true, sendScore = true, force = true)
    }

    fun broadcastMediaState(force: Boolean) {
        val ctx = appCtx ?: return
        val conn = streaming
        val playing = conn && mediaPlaying
        val t = if (conn) mediaTitle else ""
        val a = if (conn) mediaArtist else ""
        val al = if (conn) mediaAlbum else ""
        val dur = if (conn) mediaDurationMs else 0L
        val el = if (conn) mediaElapsedMs else 0L
        val img = if (conn) ArtworkServer.url else ""
        val key = "$conn|$playing|$t|$a|$al|$dur|$img"
        if (!force && key == lastMediaKey) return
        lastMediaKey = key
        try {
            val i = Intent(ACTION_MEDIA_STATE)
            i.setPackage(WECARFLOW_PKG)
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            i.putExtra("connected", conn)
            i.putExtra("playing", playing)
            i.putExtra("title", t)
            i.putExtra("artist", a)
            i.putExtra("album", al)
            i.putExtra("duration_ms", dur)
            i.putExtra("elapsed_ms", el)
            i.putExtra("image_url", img)
            i.putExtra("force_push", force)
            ctx.sendBroadcast(i)
        } catch (_: Throwable) {
        }
    }

    fun broadcastDashboardState(force: Boolean) {
        val ctx = appCtx ?: return
        val conn = streaming
        val stage = currentStageName()
        val stageLabel = currentStageLabel()
        val dev = Session.phone
        val speed = Car.speed
        val night = Car.night
        val hsReady = Hotspot.up
        val band5 = try {
            Prefs[Prefs.BAND] == 0
        } catch (_: Throwable) {
            true
        }
        val playing = conn && mediaPlaying
        val t = if (conn) mediaTitle else ""
        val a = if (conn) mediaArtist else ""
        val al = if (conn) mediaAlbum else ""
        val img = if (conn) ArtworkServer.url else ""
        val key = "$stage|$conn|$primaryVisible|$speed|$night|$playing|$t|$a|$img|$callState|$navActive|$navAction|$navDistance|$navRoad|$dev|$hsReady"
        if (!force && key == lastDashKey) return
        lastDashKey = key
        try {
            val i = Intent(ACTION_DASHBOARD_STATE)
            i.setPackage(WECARNAVI_PKG)
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            i.putExtra("stage", stage)
            i.putExtra("stage_label", stageLabel)
            i.putExtra("device_name", dev)
            i.putExtra("streaming", conn)
            i.putExtra("primary_visible", primaryVisible)
            i.putExtra("band_5ghz", band5)
            i.putExtra("hotspot_ready", hsReady)
            i.putExtra("speed_kmh", speed)
            i.putExtra("night_mode", night)
            i.putExtra("playing", playing)
            i.putExtra("title", t)
            i.putExtra("artist", a)
            i.putExtra("album", al)
            i.putExtra("image_url", img)
            i.putExtra("call_state", callState)
            i.putExtra("nav_active", navActive)
            i.putExtra("nav_action", navAction)
            i.putExtra("nav_distance", navDistance)
            i.putExtra("nav_road", navRoad)
            ctx.sendBroadcast(i)
        } catch (_: Throwable) {
        }
    }

    fun pushFengYun(sendMsg: Boolean, sendScore: Boolean, force: Boolean) {
        val ctx = appCtx ?: return
        val conn = streaming
        val speed = Car.speed
        val hsReady = Hotspot.up
        val band5 = try {
            Prefs[Prefs.BAND] == 0
        } catch (_: Throwable) {
            true
        }
        val dev = if (conn) Session.phone else ""
        if (sendMsg) {
            val line1 = currentStageLabel()
            val line2 = buildLine2(conn, callState, speed, dev, hsReady, band5)
            val key = "$line1|$line2"
            if (force || key != lastFyMsgKey) {
                lastFyMsgKey = key
                try {
                    ctx.sendBroadcast(Intent(ACTION_SEND_LOGIN).putExtra("login", "{\"isLogin\":true,\"loginStatus\":\"1\"}"))
                    ctx.sendBroadcast(Intent(ACTION_SEND_MESSAGE).putExtra("message", formatMessageJson(line1, line2)))
                } catch (_: Throwable) {
                }
            }
        }
        if (sendScore) {
            val mode = getRingMode()
            val cal = Calendar.getInstance()
            val minKey = cal.get(Calendar.YEAR) * 1_000_000 +
                (cal.get(Calendar.MONTH) + 1) * 10_000 +
                cal.get(Calendar.DAY_OF_MONTH) * 100 +
                cal.get(Calendar.HOUR_OF_DAY) * 60 +
                cal.get(Calendar.MINUTE)
            val combined = (minKey * 31) xor (maxOf(-1, speed) * 131) xor mode.hashCode()
            if (force || combined != lastFyScoreKey) {
                lastFyScoreKey = combined
                try {
                    ctx.sendBroadcast(Intent(ACTION_SEND_SCORE).putExtra("score", formatScoreJson(mode, speed, cal)))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun currentStageName(): String = when {
        streaming -> "STREAMING"
        Session.state == Session.CONNECTING -> "CONNECTING"
        Session.state == Session.FAILED -> "FAILED"
        else -> "WAIT_BT"
    }

    private fun currentStageLabel(): String = when {
        streaming -> if (Session.wired) "有线 CarPlay 已连接" else "无线 CarPlay 已连接"
        Session.state == Session.CONNECTING -> when (Session.stage) {
            0 -> "等待 iPhone 蓝牙连接"
            1 -> "蓝牙 iAP2 / MFi 鉴权中..."
            2 -> "等待 iPhone 入网..."
            else -> "正在建立 CarPlay 画面..."
        }
        Session.state == Session.FAILED -> "等待重连 iPhone"
        else -> "等待 iPhone 蓝牙连接"
    }

    // ---------------------------------------------------------------- 纯函数（便于单元测试）

    /**
     * 将苹果 iAP2 转向动作号（0–53）映射为 `wecarnavi-bridge` 的 `DashboardDrawer.navArrow` 编码：
     * 2=左转(`↰`), 4=右转(`↱`), 6=掉头/环岛(`↶`), 1=直行/其他(`↑`)。
     */
    fun mapNavActionForDashboard(maneuver: Int): Int = when (maneuver) {
        1, 13, 20, 22, 47, 49, 52 -> 2
        2, 8, 14, 21, 23, 48, 50, 53 -> 4
        4, 6, 7, 18, 19, 26, in 28..46 -> 6
        else -> 1
    }

    fun normalizeRingMode(mode: String?): String = when (mode) {
        RING_CLOCK, RING_DATE_TIME, RING_SPEED -> mode
        else -> RING_SMART
    }

    fun sanitizeScoreForPioneerHome(raw: String?): String {
        if (raw == null) return ""
        val t = raw.trim()
        if (t.isEmpty()) return ""
        var seenDot = false
        var seenDigit = false
        for (ch in t) {
            when {
                ch in '0'..'9' -> seenDigit = true
                ch == '.' && !seenDot -> seenDot = true
                else -> return ""
            }
        }
        if (!seenDigit) return ""
        val v = t.toFloatOrNull() ?: return ""
        return if (v.isNaN() || v.isInfinite()) "" else t
    }

    fun sanitizeMessageText(text: String?): String = (text ?: "").replace("温度", "温.").trim()

    fun buildLine2(streaming: Boolean, callState: Int, speedKmh: Int, deviceName: String?, hotspotReady: Boolean, band5Ghz: Boolean): String = when {
        callState == 1 -> "iPhone 来电中..."
        callState == 2 -> "正在通话中"
        speedKmh > 0 -> if (streaming) "车速 $speedKmh km/h · CarPlay" else "实时车速 $speedKmh km/h"
        !deviceName.isNullOrBlank() -> if (streaming) "已连 ${deviceName.trim()}" else "设备 ${deviceName.trim()}"
        hotspotReady -> if (band5Ghz) "5GHz 热点就绪" else "2.4GHz 热点就绪"
        else -> "等待连接 iPhone"
    }

    fun formatMessageJson(line1: String?, line2: String?): String {
        val s1 = escapeJson(sanitizeMessageText(if (line1.isNullOrEmpty()) "等待 iPhone 蓝牙" else line1))
        val s2 = escapeJson(sanitizeMessageText(if (line2.isNullOrEmpty()) "5GHz 热点就绪" else line2))
        return "[{\"data\":{\"icon\":\"00\",\"text\":\"$s1\"},\"tag\":\"line1\"}," +
            "{\"data\":{\"icon\":\"00\",\"text\":\"$s2\"},\"tag\":\"line2\"}]"
    }

    fun resolveScoreAndUnit(mode: String?, speedKmh: Int, month1to12: Int, day1to31: Int, dayOfWeek1to7: Int, hour24: Int, minute: Int): Pair<String, String> {
        val norm = normalizeRingMode(mode)
        val wk = SHORT_WEEKDAYS[(dayOfWeek1to7 - 1).coerceIn(0, 6)]
        val score: String
        val unit: String
        if (norm == RING_SPEED || (norm == RING_SMART && speedKmh > 0)) {
            score = maxOf(0, speedKmh).toString()
            unit = "km/h"
        } else if (norm == RING_DATE_TIME) {
            score = String.format(Locale.US, "%d.%02d", maxOf(1, month1to12), maxOf(1, day1to31))
            unit = String.format(Locale.US, "%02d:%02d", hour24, minute)
        } else {
            score = String.format(Locale.US, "%02d.%02d", hour24, minute)
            unit = "$month1to12/$day1to31 $wk"
        }
        return sanitizeScoreForPioneerHome(score) to unit
    }

    fun formatScoreJson(mode: String?, speedKmh: Int, cal: Calendar): String {
        val (score, unit) = resolveScoreAndUnit(
            mode, speedKmh,
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.DAY_OF_WEEK),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
        return "{\"score\":\"${escapeJson(score)}\",\"unit\":\"${escapeJson(unit)}\",\"tag\":\"carplay_gauge\"}"
    }

    private fun escapeJson(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n', '\t' -> sb.append(' ')
                '\r' -> Unit
                else -> if (ch.code >= 0x20) sb.append(ch)
            }
        }
        return sb.toString()
    }
}
