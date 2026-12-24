package io.legado.app.help.image

import io.legado.app.ui.book.read.page.ReaderBackgroundImageCache
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** 只淘汰可重建的内存条目。当前页面仍持有的位图由渲染方决定生命周期。 */
internal object OhosImageMemory {
    private const val MIB = 1024 * 1024

    @Volatile
    private var resumeAt: TimeMark? = null

    fun configure() = ImageBytesCache.configureMemoryBudget(32 * MIB)

    fun preloadPaused(): Boolean = resumeAt?.hasNotPassedNow() == true

    /** AbilityConstant.MemoryLevel：3 仅表示 UI 隐藏，4～6 为对应的后台内存告警。 */
    fun onMemoryLevel(level: Int) {
        val remaining = when (level) {
            0, 4 -> 50
            1, 5 -> 16
            2, 6 -> 0
            else -> return
        }
        if (remaining < 50) resumeAt = TimeSource.Monotonic.markNow() + 30.seconds
        ImageBytesCache.trimMemory()
        DecodedBitmapCache.trimToSize((decodedBitmapCacheMaxBytes * remaining / 100).toInt())
        InMemoryBodyImageStore.trimToSize((bodyImageCacheMaxBytes * remaining / 100).toInt())
        if (remaining == 0) ReaderBackgroundImageCache.clear()
    }
}
