package io.easebeam.app.live.port

/**
 * ExoPlayerPort 事件面（spec D5.2 / §2.6）：纯事件类型，携带入口捕获的 `playGeneration`
 * 与 `uri`，由控制器按 generation 过滤迟到事件。
 */
sealed class PortEvent {
    abstract val playGeneration: Long
    abstract val uri: String

    data class Ready(
        override val playGeneration: Long,
        override val uri: String,
    ) : PortEvent()

    data class Error(
        override val playGeneration: Long,
        val errorCode: Int,
        val errorCodeName: String,
        val httpStatus: Int?,
        override val uri: String,
        val message: String?,
    ) : PortEvent()

    data class Ended(
        override val playGeneration: Long,
        override val uri: String,
    ) : PortEvent()
}
