package io.legado.app.constant

import io.legado.app.utils.systemNanoTime
import kotlin.concurrent.Volatile

/** 只允许固定事件名和非敏感统计字段。禁止传入书名、URL、请求内容或异常消息。 */
object DebugTrace {
    interface Store {
        fun append(event: String)
        suspend fun recent(clear: Boolean): List<String>
    }

    @Volatile
    var store: Store? = null
        private set

    fun install(value: Store) {
        store = value
    }

    inline fun event(category: String, message: () -> String) {
        store?.append("[$category] ${message()}")
    }

    fun start(): Long = if (store != null) systemNanoTime() else 0L

    inline fun elapsed(start: Long, category: String = "PERF", message: () -> String) {
        if (start != 0L) event(category) {
            "${message()} ms=${(systemNanoTime() - start) / 1_000_000}"
        }
    }
}
