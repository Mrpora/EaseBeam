package io.easebeam.app.live.port

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.util.Collections
import java.util.IdentityHashMap

/**
 * PortEvent 字段映射（spec D5.2）：
 * 错误码名取自 Media3 `PlaybackException.getErrorCodeName`；HTTP 状态码沿 cause 链
 * 查找 `HttpDataSource.InvalidResponseCodeException.responseCode`，缺失返回 null。
 */
object PortEventMapper {

    fun errorCodeName(code: Int): String = PlaybackException.getErrorCodeName(code)

    fun httpStatus(cause: Throwable?): Int? {
        var current = cause
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        while (current != null) {
            if (!seen.add(current)) return null
            val cur = current
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
            current = cur.cause
        }
        return null
    }
}
