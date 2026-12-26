package io.easebeam.airplay

import io.easebeam.app.session.ReceiverSessionConfig

/**
 * AirPlay 引擎注入缝隙（主 spec §1.2 T8 ②席 I-4 / plan T-B3）。
 *
 * AirPlaySession（W6-E）只依赖本接口——A10「不经 JNI」注入缝隙即指向
 * [FakeAirPlayEngine]（instrumented 测试经 ReceiverSession 直调 AirPlaySession，
 * C 引擎/C 引擎所在的 libairplay.so 不参与）。
 *
 * 下行契约（spec §2.2 下行表）：start/stop 两项；attachSurface 经 Kotlin 管线
 * 不透传 C（surface 只进 MediaCodec，C 层不解码不渲染）；setClientVolume 不实现
 * （DACP 回控不做，spec §9）。
 *
 * **取舍披露（引擎级回调形态）**：上行回调以 [EngineEvents] 监听器接口注册
 * （[setListener]），而非 ReceiverSession 的 onEvent 推入形态——spec I-4 字面
 * 「start/stop/listener 注册」，两包契约（session 侧推入/引擎侧注册）各自对齐
 * 各自的字面，载荷经 [FakeAirPlayEngine.emit] 的映射保持逐字同源（§2.2）。
 */
interface AirPlayEngine {

    /**
     * 引擎启动：传入接收端配置后开始监听（spec §2.2 下行表 start 行——
     * 端口组+设备名+features 位+MAC+Ed25519 公钥）。
     */
    fun start(config: ReceiverSessionConfig)

    /**
     * 引擎停止：全通道 teardown + 端口释放（服务停止/网络切换时，spec §2.2 下行表 stop 行）。
     */
    fun stop()

    /**
     * 引擎级回调注册（上行 12 方法，见 [EngineEvents]）。
     * 传 null 即撤销监听；实现须容忍 start 前注册（Fake/Jni 同契约）。
     */
    fun setListener(l: EngineEvents?)
}
