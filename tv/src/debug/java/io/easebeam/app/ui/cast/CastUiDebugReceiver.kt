package io.easebeam.app.ui.cast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * W4 debug 变体专用接收页四态注入门（仅注册于 app/src/debug/AndroidManifest.xml——
 * release 变体零此类、零攻击面；DebugConfigReceiver 同款 debug 源集形态，M3-W4
 * Task 1 Step 3）。W4 出口控制者四态走查驱动：
 *
 * ```
 * adb shell am broadcast -a io.easebeam.debug.CAST_UI --ei state N
 * ```
 *
 * state 序号=CastUiState 密封序（0=Idle / 1=Connecting / 2=Mirroring / 3=AudioOnly）；
 * Connecting/Mirroring/AudioOnly 的 peer/addr/title 系**测试数据合成**（调试名/调试
 * 地址，非 UI 文案键——E2E 走查锚位），W6+ 真实会话数据由 ReceiverSession 直接
 * [CastUiBus.post]。缺 extra/越界序号记日志后静默忽略，不崩溃（DebugConfigReceiver
 * 同纪律）。注入仅改 [CastUiBus] 状态——页面拉起由控制者 `am start` 单独驱动（粘性
 * 补发承接），本门不抢导航。
 */
class CastUiDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val index = intent.getIntExtra(EXTRA_STATE, -1)
        val state = when (index) {
            STATE_IDLE -> CastUiState.Idle
            STATE_CONNECTING -> CastUiState.Connecting(
                peer = DEBUG_PEER,
                addr = DEBUG_ADDR,
            )
            STATE_MIRRORING -> CastUiState.Mirroring(peer = DEBUG_PEER)
            STATE_AUDIO_ONLY -> CastUiState.AudioOnly(
                peer = DEBUG_PEER,
                title = DEBUG_TITLE,
                artist = DEBUG_ARTIST,
                art = null, // 走查恒走无封面残影分支（解码回填已 Task 2 落地——广播通道无字节载面）
            )
            else -> {
                Log.w(TAG, "注入广播 state 序号缺失或越界：$index，忽略")
                null
            }
        }
        if (state != null) {
            CastUiBus.post(state)
            Log.i(TAG, "四态注入完成：${state.javaClass.simpleName}（#$index）")
        }
    }

    companion object {
        private const val TAG = "CastUiDebugReceiver"

        /** 注入广播 action（与 app/src/debug/AndroidManifest.xml 的 intent-filter 一致）。 */
        const val ACTION_CAST_UI = "io.easebeam.debug.CAST_UI"

        /** 态序号 extra 名（0-3=Idle/Connecting/Mirroring/AudioOnly）。 */
        const val EXTRA_STATE = "state"

        private const val STATE_IDLE = 0
        private const val STATE_CONNECTING = 1
        private const val STATE_MIRRORING = 2
        private const val STATE_AUDIO_ONLY = 3

        /** 走查合成数据（测试锚位非 UI 文案键——类 KDoc 披露）。 */
        private const val DEBUG_PEER = "调试连接方"
        private const val DEBUG_ADDR = "192.0.2.20"
        private const val DEBUG_TITLE = "调试曲目"
        private const val DEBUG_ARTIST = "调试歌手"
    }
}
