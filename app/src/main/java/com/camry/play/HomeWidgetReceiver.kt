package com.camry.play

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 接收原厂桌面丰云悦享查询、车机设置圆环模式变更，以及爱趣听媒体桥的播放控制指令。
 */
class HomeWidgetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            HomeBridge.ACTION_MEDIA_CONTROL -> HomeBridge.handleMediaControl(intent.getStringExtra("cmd"))
            HomeBridge.ACTION_SET_WIDGET_CONFIG -> intent.getStringExtra("ring_mode")?.let(HomeBridge::setRingMode)
            HomeBridge.ACTION_GET_LOGIN -> context.sendBroadcast(
                Intent(HomeBridge.ACTION_SEND_LOGIN).putExtra("login", "{\"isLogin\":true,\"loginStatus\":\"1\"}"),
            )
            HomeBridge.ACTION_GET_MESSAGE -> HomeBridge.pushFengYun(sendMsg = true, sendScore = false, force = true)
            HomeBridge.ACTION_GET_SCORE -> HomeBridge.pushFengYun(sendMsg = false, sendScore = true, force = true)
        }
    }
}
