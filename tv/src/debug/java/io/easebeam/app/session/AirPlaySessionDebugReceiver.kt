package io.easebeam.app.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.easebeam.airplay.AirPlayService
import io.easebeam.airplay.session.AirPlaySession

/**
 * E-5 debug 变体专用 AirPlay 会话事件注入门（仅注册于 app/src/debug/AndroidManifest.xml
 * ——release 变体零此类、零攻击面；CastUiDebugReceiver 同款 debug 源集形态）。T-E5
 * 拉起冒烟通道（修正案自测扩项「fake 引擎注入 Starting→dumpsys 断言 M3CastActivity
 * resumed」）：W4 的 CastUiDebugReceiver 只打 CastUiBus（绕过会话——E-5 拉起钩子装在
 * AirPlayService uiStatePoster 桥，UI 态注入不触发拉起），本门直入会话公共入口
 * [AirPlaySession.onEvent] 走真链（Starting→acceptClaim→uiStatePoster→拉起判别），
 * 即 plan E-7「debug broadcast+Fake 事件双通道」的 Fake 事件通道先期落点。
 *
 * ```
 * adb shell am broadcast -a io.easebeam.debug.AIRPLAY_SESSION --ei event N \
 *   [-es reason "客户端断开"] -n io.easebeam/io.easebeam.app.session.AirPlaySessionDebugReceiver
 * ```
 *
 * event 序号：0=Starting（镜像）/1=Starting（纯音频）/2=StreamParams（1280x720@30）/
 * 3=Metadata（调试曲名）/4=Ended（reason extra，默认「客户端断开」）。
 *
 * 前置：主页拉起（ReceiverService 装配→AirPlayService 建会话）——本门只对槽内
 * [AirPlaySession] 注入（`CastBus.session as? AirPlaySession`），槽空/非 AirPlay 记日志
 * 静默忽略（DebugConfigReceiver 同纪律，不崩溃）。合成载荷=测试数据（调试名/debug
 * deviceId，非 UI 文案键——CastUiDebugReceiver 锚位惯例）；注入语义=调用会话既有
 * 公共入口，状态机零改动（G5 自守——同 FakeAirPlayEngine 测试驱动面）。
 */
class AirPlaySessionDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // 会话实例取服务缝（CastBus.session 仅 Starting claim 后才有值——静止期为空，
        // 见 AirPlayService.debugSession KDoc；teardown 清槽后此缝同步为空）
        val session = AirPlayService.debugSession
        if (session == null) {
            Log.w(TAG, "会话注入跳过：服务会话空（需主页拉起自启服务且未收敛）")
            return
        }
        val index = intent.getIntExtra(EXTRA_EVENT, -1)
        when (index) {
            EVENT_STARTING_MIRROR -> session.onEvent(
                ReceiverSessionEvent.Starting(DEBUG_PEER, DEBUG_DEVICE_ID, SessionStreamType.MIRRORING),
            )
            EVENT_STARTING_AUDIO -> session.onEvent(
                ReceiverSessionEvent.Starting(DEBUG_PEER, DEBUG_DEVICE_ID, SessionStreamType.AUDIO_ONLY),
            )
            EVENT_STREAM_PARAMS -> session.onEvent(ReceiverSessionEvent.StreamParams(1280, 720, 30))
            EVENT_METADATA -> session.onEvent(
                ReceiverSessionEvent.Metadata(DEBUG_TITLE, DEBUG_ARTIST, null, null),
            )
            EVENT_ENDED -> session.onEvent(
                ReceiverSessionEvent.Ended(intent.getStringExtra(EXTRA_REASON) ?: "客户端断开"),
            )
            else -> Log.w(TAG, "会话注入 event 序号缺失或越界：$index，忽略")
        }
        Log.i(TAG, "会话事件注入完成：#$index")
    }

    companion object {
        private const val TAG = "AirPlaySessionDebugReceiver"

        /** 注入广播 action（与 app/src/debug/AndroidManifest.xml 的 intent-filter 一致）。 */
        const val ACTION_AIRPLAY_SESSION = "io.easebeam.debug.AIRPLAY_SESSION"

        /** event 序号 extra 名。 */
        const val EXTRA_EVENT = "event"

        /** Ended reason extra 名（可省，默认「客户端断开」——门卫②兜底同文）。 */
        const val EXTRA_REASON = "reason"

        private const val EVENT_STARTING_MIRROR = 0
        private const val EVENT_STARTING_AUDIO = 1
        private const val EVENT_STREAM_PARAMS = 2
        private const val EVENT_METADATA = 3
        private const val EVENT_ENDED = 4

        /** 走查合成数据（测试锚位非 UI 文案键——CastUiDebugReceiver 同款披露）。 */
        private const val DEBUG_PEER = "调试连接方"
        private const val DEBUG_DEVICE_ID = "debug-device-id"
        private const val DEBUG_TITLE = "调试曲目"
        private const val DEBUG_ARTIST = "调试歌手"
    }
}
