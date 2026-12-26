package io.easebeam.app.lan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.easebeam.app.ExoPlayerPort
import io.easebeam.domain.lan.LanServerConfigCodec

/**
 * W1 debug 变体专用配置注入入口（仅注册于 app/src/debug/AndroidManifest.xml——
 * release 变体零此类、零攻击面）。W1 UI-less 全链路驱动：
 *
 * ```
 * adb shell am broadcast -a io.easebeam.DEBUG_INJECT_SERVER --es payload '<codec JSON>'
 * ```
 *
 * payload = [LanServerConfigCodec.toJson] 序列化的配置数组（可含多台；坏 JSON/缺 extra
 * 记日志后静默忽略，不崩溃）。
 *
 * exported 披露（W2 T2）：exported=true 为 E2E 注入必要条件；仅 debug 变体存在
 * （release dex 零命中实证），对本机任意应用开放的攻击面不进 release——signature
 * permission 评估留 M2.5。
 *
 * 存储为"ServerStore 占位"（brief Step 1）：[LanDebugStore.replaceAll]（内存 map +
 * prefs 备份）；W2 ServerStore 实体化时改为正式存储调用。
 *
 * T6 接线：注入成功后置入 [ExoPlayerPort.lanFactoryProvider] 进程级静态钩子——
 * buildDataSourceFactory 每次 play 时经钩子取 [LanDebugStore.dataSourceFactory]。
 * 静态钩子使服务重装配（新 ExoPlayerPort 实例）无需重新注入；进程死亡即随进程
 * 消散（重启后需重新注入一次——debug 工具语义）。W2 正式接线后本钩子**不退役**：
 * 与 M3BrowseActivity 的 production 工厂构成 last-writer-wins 互覆（见下），仍是
 * E2E/UI-less 调试的唯一注入通道。
 *
 * 与 release 正式装配的互覆关系（T10 fix r2 I-2 对称披露）：M3BrowseActivity 首次
 * 进入页面会把本钩子覆盖为 production 工厂（LanRuntime.resolve 链——注入 map 不在其上，
 * lan:// 播放 miss）。「仅注入→UI-less 播放」的 W1 流程不经该页零回归；**进过浏览
 * 页之后调试播放，需重新发送一次注入广播夺回钩子**。
 */
class DebugConfigReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val json = intent.getStringExtra(EXTRA_PAYLOAD)
        if (json.isNullOrBlank()) {
            Log.w(TAG, "注入广播缺少 payload extra，忽略")
            return
        }
        val configs = try {
            LanServerConfigCodec.fromJson(json)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "payload 非法，忽略：${e.message}")
            return
        }
        LanDebugStore.ensureInit(context)
        LanDebugStore.replaceAll(configs)
        ExoPlayerPort.lanFactoryProvider = { LanDebugStore.dataSourceFactory() }
        Log.i(TAG, "注入完成：${configs.size} 台；lan 数据源工厂已挂接 ExoPlayerPort.lanFactoryProvider")
    }

    companion object {
        private const val TAG = "DebugConfigReceiver"

        /** 注入广播 action（与 app/src/debug/AndroidManifest.xml 的 intent-filter 一致）。 */
        const val ACTION_DEBUG_INJECT_SERVER = "io.easebeam.DEBUG_INJECT_SERVER"

        /** codec JSON 载荷 extra 名。 */
        const val EXTRA_PAYLOAD = "payload"
    }
}
