package com.camry.play

import android.graphics.SurfaceTexture
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class HomeBridgeTest {
    @After
    fun tearDown() {
        ArtworkServer.stop()
    }

    @Test
    fun surfaceArbiterPrioritizesPrimaryOverSecondary() {
        val events = ArrayList<String>()
        val primary = Surface(SurfaceTexture(0))
        val secondary = Surface(SurfaceTexture(1))
        val secondary2 = Surface(SurfaceTexture(2))
        val arb = HomeBridge.SurfaceArbiter { target, toSec, waitMs ->
            val name = when {
                target == null -> "null"
                target === primary -> "primary"
                target === secondary -> "secondary"
                else -> "secondary2"
            }
            events.add("$name:$toSec:$waitMs")
        }

        // Not streaming: secondary must stay idle
        arb.setSecondary(secondary)
        assertNull(arb.active())

        // Start streaming without primary -> secondary takes over (800ms wait)
        arb.setStreaming(true)
        assertTrue(arb.active() === secondary && arb.usingSecondary())

        // Primary appears -> wins immediately (300ms wait)
        arb.setPrimary(primary)
        assertTrue(arb.active() === primary && !arb.usingSecondary())

        // Primary leaves while streaming -> falls back to secondary (300ms wait)
        arb.setPrimary(null)
        assertTrue(arb.active() === secondary && arb.usingSecondary())

        // Replacing secondary while active swaps to secondary2 (800ms wait) and releases old secondary
        arb.setSecondary(secondary2)
        assertTrue(arb.active() === secondary2 && arb.usingSecondary())

        // Secondary cleared -> null (800ms wait)
        arb.setSecondary(null)
        assertNull(arb.active())

        assertEquals(
            listOf(
                "secondary:true:800",
                "primary:false:300",
                "secondary:true:300",
                "secondary2:true:800",
                "null:false:800",
            ),
            events,
        )
    }

    @Test
    fun mapNavActionMapsIap2ManeuversToDashboardCodes() {
        assertEquals(2, HomeBridge.mapNavActionForDashboard(1))
        assertEquals(2, HomeBridge.mapNavActionForDashboard(47))
        assertEquals(4, HomeBridge.mapNavActionForDashboard(2))
        assertEquals(4, HomeBridge.mapNavActionForDashboard(53))
        assertEquals(6, HomeBridge.mapNavActionForDashboard(4))
        assertEquals(6, HomeBridge.mapNavActionForDashboard(28))
        assertEquals(6, HomeBridge.mapNavActionForDashboard(46))
        assertEquals(1, HomeBridge.mapNavActionForDashboard(0))
        assertEquals(1, HomeBridge.mapNavActionForDashboard(99))
    }

    @Test
    fun fengYunScoreSanitizerAndRingModes() {
        assertEquals("", HomeBridge.sanitizeScoreForPioneerHome("10:42"))
        assertEquals("", HomeBridge.sanitizeScoreForPioneerHome("NaN"))
        assertEquals("", HomeBridge.sanitizeScoreForPioneerHome("abc"))
        assertEquals("10.42", HomeBridge.sanitizeScoreForPioneerHome("10.42"))
        assertEquals("68", HomeBridge.sanitizeScoreForPioneerHome("68"))

        for (m in listOf("smart", "clock", "date_time", "speed")) {
            val parked = HomeBridge.resolveScoreAndUnit(m, 0, 1, 2, 7, 19, 15)
            val driving = HomeBridge.resolveScoreAndUnit(m, 72, 1, 2, 7, 19, 15)
            parked.first.toFloat()
            driving.first.toFloat()
        }
        assertEquals("72" to "km/h", HomeBridge.resolveScoreAndUnit("smart", 72, 1, 2, 7, 19, 15))
        assertEquals("19.15" to "1/2 周六", HomeBridge.resolveScoreAndUnit("smart", 0, 1, 2, 7, 19, 15))
        assertEquals("1.02" to "19:15", HomeBridge.resolveScoreAndUnit("date_time", 0, 1, 2, 7, 19, 15))

        val msg = HomeBridge.formatMessageJson("无线 CarPlay 已连接", "温度 26")
        assertFalse(msg.contains("温度"))
        assertTrue(msg.contains("\"tag\":\"line1\"") && msg.contains("\"tag\":\"line2\""))
    }

    @Test
    fun artworkServerServesJpegPngAnd404() {
        ArtworkServer.start(0)
        assertTrue(ArtworkServer.port > 0)

        // Initially 404
        val c0 = URL("http://127.0.0.1:${ArtworkServer.port}/artwork.jpg").openConnection() as HttpURLConnection
        assertEquals(404, c0.responseCode)
        c0.disconnect()

        // JPEG update
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        assertTrue(ArtworkServer.update(jpeg))
        val url1 = ArtworkServer.url
        assertTrue(url1.startsWith("http://127.0.0.1:${ArtworkServer.port}/artwork.jpg?seq="))
        assertFalse(ArtworkServer.update(jpeg)) // unchanged

        val c1 = URL(url1).openConnection() as HttpURLConnection
        assertEquals(200, c1.responseCode)
        assertEquals("image/jpeg", c1.contentType)
        assertArrayEquals(jpeg, c1.inputStream.readBytes())
        c1.disconnect()

        // PNG update
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(ArtworkServer.update(png))
        val c2 = URL(ArtworkServer.url).openConnection() as HttpURLConnection
        assertEquals(200, c2.responseCode)
        assertEquals("image/png", c2.contentType)
        assertArrayEquals(png, c2.inputStream.readBytes())
        c2.disconnect()

        // Clear -> 404
        assertTrue(ArtworkServer.update(null))
        assertEquals("", ArtworkServer.url)
    }
}
