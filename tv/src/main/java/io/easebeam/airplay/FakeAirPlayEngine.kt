package io.easebeam.airplay

import io.easebeam.app.session.Channel
import io.easebeam.app.session.ReceiverSessionConfig
import io.easebeam.app.session.ReceiverSessionEvent
import java.util.concurrent.Executor

/**
 * 可编程假引擎（主 spec I-4 / plan T-B3 步骤 2——JVM 单测与 A10/A14 instrumented 注入用）。
 *
 * 红线自守：除 java.util.concurrent 外零框架依赖（连 android.jar 都不 import——
 * JVM 单测与 instrumented 双面可跑）。线程 marshal 同真实现契约：事件经
 * [eventExecutor] 投递（真实现=主线程 Handler；默认直通 Executor=同步模式，
 * 单测确定性；Android 侧注入面在 W6-E 接线时传主线程 Handler Executor）。
 *
 * 驱动面：测试/注入侧经 [emit]（session 事件形态，§2.2 载荷同源）推事件，
 * 内部按 [EngineEvents] 方法集映射投递；[calls] 记录 start/stop 调用序。
 *
 * 生命周期契约（plan T-B3 步骤 5）：start 前 emit 不投递；**stop 后 emit 不再投递**
 * （丢弃、不缓存不重放；①席挂账④ T-D5 终裁：真实现 JniAirPlayEngine 同语义——
 * 投递时点二次核门+C 侧上抛门双关，双实现对齐披露）；重新 start 恢复投递
 * （真实现 stop=全通道 teardown，再 start 即新引擎会话，Fake 语义对齐）。
 */
class FakeAirPlayEngine(private val eventExecutor: Executor = Executor { it.run() }) : AirPlayEngine {

    /** start/stop 调用序记录（"start"/"stop" 字面量，收序断言用）。 */
    val calls = mutableListOf<String>()

    /** 启动后投递的事件（投递面断言用；未投递的 emit 不入列）。 */
    val delivered = mutableListOf<String>()

    /** stop 后被丢弃的 emit 计数（生命周期契约断言用）。 */
    var droppedAfterStop = 0
        private set

    @Volatile
    private var listener: EngineEvents? = null

    @Volatile
    private var running = false

    override fun start(config: ReceiverSessionConfig) {
        calls.add("start")
        running = true
    }

    override fun stop() {
        calls.add("stop")
        running = false
    }

    override fun setListener(l: EngineEvents?) {
        calls.add("setListener")
        listener = l
    }

    /**
     * 可编程驱动入口：session 事件 → 引擎回调映射（spec §2.2 上行表逐字，
     * Flush(AUDIO)→onAudioFlush / Flush(VIDEO)→onVideoFlush 分路——I-终1）。
     * 投递经 [eventExecutor]（marshal 模拟）；生命周期契约见类 KDoc。
     */
    fun emit(event: ReceiverSessionEvent) {
        val l = listener ?: return
        if (!running) {
            droppedAfterStop++
            return
        }
        eventExecutor.execute { dispatch(event, l) }
    }

    /** 映射与投递本体（包内可见——单测断言映射穷举性用）。 */
    internal fun dispatch(event: ReceiverSessionEvent, l: EngineEvents) {
        when (event) {
            is ReceiverSessionEvent.Starting ->
                l.onSessionStarting(event.peerName, event.deviceId, event.streamType, event.peerAddr)
            is ReceiverSessionEvent.StreamReady -> l.onMirrorStreamReady()
            is ReceiverSessionEvent.StreamParams -> l.onStreamParams(event.width, event.height, event.fps)
            is ReceiverSessionEvent.VideoPacket -> l.onVideoPacket(event.type, event.data, event.ptsNtp)
            is ReceiverSessionEvent.AudioPacket -> l.onAudioPacket(event.codec, event.data, event.rtpTs)
            is ReceiverSessionEvent.Metadata -> l.onMetadata(event.title, event.artist, event.album, event.art)
            is ReceiverSessionEvent.Flush -> when (event.channel) {
                Channel.AUDIO -> l.onAudioFlush()
                Channel.VIDEO -> l.onVideoFlush()
            }
            is ReceiverSessionEvent.VideoReset -> l.onVideoReset()
            is ReceiverSessionEvent.FeedbackTimeout -> l.onFeedbackTimeout()
            is ReceiverSessionEvent.FormatQuery -> l.onAudioFormatQuery()
            is ReceiverSessionEvent.Ended -> l.onSessionEnded(event.reason)
        }
        delivered.add(event::class.simpleName ?: event.toString())
    }
}
