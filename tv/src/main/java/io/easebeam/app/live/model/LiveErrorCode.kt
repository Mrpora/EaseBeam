package io.easebeam.app.live.model

/**
 * 直播模块稳定错误码（spec §2.1/§2.2/§6/§7）：纯枚举，不做文案映射（文案由 UI 层承接）。
 */
enum class LiveErrorCode {
    INVALID_URL,
    CONNECT_TIMEOUT,
    HTTP_STATUS,
    TOO_LARGE,
    SINGLE_STREAM,
    UNSUPPORTED_FORMAT,
    NO_CHANNELS,
    CACHE_TOO_LARGE,
    EPG_PARSE_FAILED,
    NO_CATCHUP,
    DTD_FORBIDDEN
}
