package com.camry.play

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.view.Surface

/**
 * 导出给 com.tencent.wecarnavi（首页左侧 715×510 地图/看板桥）的跨进程 Surface 移交服务。
 * 同步执行 setSecondarySurface，确保返回 null 后 Video/MediaCodec 已断开 BufferQueue 生产者。
 */
class CarPlaySurfaceService : Service() {
    companion object {
        private const val DESCRIPTOR = "com.opencamry.carplay.ICarPlaySurfaceBridge"
        private const val TX_SET_EXTERNAL_SURFACE = 1
        private const val TX_REQUEST_STATE = 2
        private const val PKG_WECARNAVI = "com.tencent.wecarnavi"
        private const val PKG_SETTINGS = "com.tencent.mm"
    }

    private fun isCallerAllowed(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == 0) return true
        val pkgs = packageManager?.getPackagesForUid(uid) ?: return false
        return pkgs.any { it == PKG_WECARNAVI || it == PKG_SETTINGS }
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESCRIPTOR)
                return true
            }
            if (!isCallerAllowed()) {
                reply?.writeException(SecurityException("Unauthorized caller"))
                return true
            }
            when (code) {
                TX_SET_EXTERNAL_SURFACE -> {
                    data.enforceInterface(DESCRIPTOR)
                    val s = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                    val ok = HomeBridge.setSecondarySurface(s)
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    return true
                }
                TX_REQUEST_STATE -> {
                    data.enforceInterface(DESCRIPTOR)
                    HomeBridge.pushAllNow()
                    reply?.writeNoException()
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
