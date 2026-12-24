package io.legado.app.help.config

import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.help.coroutine.IoDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.legado.app.help.file.AppFilesDirs
import io.legado.app.help.writeTextAtomically
import io.legado.app.utils.File
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 鸿蒙偏好保存在沙箱 legado_config.json，沿用现有格式。
 * 读者使用不可变快照，写者串行更新快照并原子替换文件，避免并发写丢失其他键。
 * 未注入 filesDir 时仅保存在内存中。
 */
class OhosPreferenceProvider(
    private val fileName: String = "legado_config.json",
) : PreferenceProvider {

    // kotlinx-serialization Json 配置: 容忍未知键 (向前兼容), 不输出类名
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val writeLock = SynchronizedObject()
    private val writer = CoroutineScope(SupervisorJob() + IoDispatcher)
    private var dirty = false
    private var foreground = false
    private var scheduled = false

    // 仅合并可重复覆盖的滑动设置。账号、权限、删除等仍立即写盘。
    private val sliderKeys = setOf(
        PreferKey.autoReadSpeed, PreferKey.mangaAutoPageSpeed, PreferKey.ttsSpeechRate,
        PreferKey.audioLyricOverlayFontSize, PreferKey.audioLyricOverlayBackgroundAlpha,
        PreferKey.bottomBarIconSize, PreferKey.bottomBarHeight, PreferKey.batchChangeSourceDelay,
    )

    fun setForeground(active: Boolean): Boolean = synchronized(writeLock) {
        foreground = active
        if (!active && dirty) persist()
        !dirty
    }

    // 固定窗口从首次更新开始，持续拖动也会定期落盘。任务只读取最新快照。
    private fun scheduleWrite() {
        if (scheduled) return
        scheduled = true
        writer.launch {
            delay(200)
            synchronized(writeLock) {
                scheduled = false
                if (dirty) persist()
            }
        }
    }

    @Volatile
    private var cache: JsonObject = loadFromFile()

    private fun resolveFile(): File? {
        val dir = AppFilesDirs.get().filesDir
        // 空串 (OhosAppFilesDir stub 默认值) 退化为内存模式, 避免抛异常
        if (dir.isEmpty()) return null
        return File(dir, fileName)
    }

    private fun loadFromFile(): JsonObject {
        val file = resolveFile() ?: return JsonObject(emptyMap())
        if (!file.exists()) return JsonObject(emptyMap())
        return runCatching {
            json.parseToJsonElement(file.readText()) as? JsonObject ?: JsonObject(emptyMap())
        }.getOrElse { JsonObject(emptyMap()) }
    }

    private fun persist() {
        val file = resolveFile() ?: return  // 内存模式, 不持久化
        runCatching {
            dirty = !writeTextAtomically(
                file.path,
                json.encodeToString(JsonObject.serializer(), cache),
            )
        }.onFailure { AppLog.put("鸿蒙偏好配置写入失败", it) }
    }

    private fun getPrim(key: String): JsonPrimitive? =
        (cache[key] as? JsonPrimitive)

    override fun getString(key: String, default: String): String =
        getPrim(key)?.content ?: default

    override fun getStringOrNull(key: String): String? =
        getPrim(key)?.content

    override fun getInt(key: String, default: Int): Int =
        getPrim(key)?.content?.toIntOrNull() ?: default

    override fun getBoolean(key: String, default: Boolean): Boolean =
        getPrim(key)?.content?.toBooleanStrictOrNull() ?: default

    override fun getLong(key: String, default: Long): Long =
        getPrim(key)?.content?.toLongOrNull() ?: default

    override fun getFloat(key: String, default: Float): Float =
        getPrim(key)?.content?.toFloatOrNull() ?: default

    private fun update(key: String, value: JsonPrimitive?) {
        synchronized(writeLock) {
            val previous = cache
            if (previous[key] != value) {
                val next = previous.toMutableMap()
                if (value == null) next.remove(key) else next[key] = value
                cache = JsonObject(next)
                dirty = true
            }
            // 上一次落盘失败时，即使写入相同值也要重试。
            if (dirty) {
                if (foreground && value != null && key in sliderKeys) scheduleWrite() else persist()
            }
        }
        // 遵守 PreferenceProvider 的逐次通知约定，避免在写锁内运行监听器。
        notifier.notifyChanged(key)
    }

    override fun putString(key: String, value: String?) = update(key, value?.let { JsonPrimitive(it) })
    override fun putInt(key: String, value: Int) = update(key, JsonPrimitive(value))
    override fun putBoolean(key: String, value: Boolean) = update(key, JsonPrimitive(value))
    override fun putLong(key: String, value: Long) = update(key, JsonPrimitive(value))
    override fun putFloat(key: String, value: Float) = update(key, JsonPrimitive(value))
    override fun remove(key: String) = update(key, null)

    override fun contains(key: String): Boolean = cache.containsKey(key)

    override fun getAll(): Map<String, *> = cache

    // 变更监听: 鸿蒙端所有写入都经本实例 (设置界面等 UI 层统一取 PreferenceProviders 单例即本实例),
    // 写入自通知即可覆盖, 无平台异步通道 (见 [PreferenceChangeNotifier])。
    private val notifier = PreferenceChangeNotifier()

    override fun addPreferenceChangeListener(listener: (key: String) -> Unit): () -> Unit {
        notifier.add(listener)
        return { notifier.remove(listener) }
    }
}

/**
 * 鸿蒙宿主启动早期注册 [PreferenceProvider] 的文件持久化实现。
 *
 * 调用时机: 鸿蒙 app 启动早期, 在任何 commonMain 代码访问 `PreferenceProviders.get()` 之前。
 *
 * 模式参考 `registerOhosAppFilesDir`。
 */
fun registerOhosPreferenceProvider() {
    PreferenceProviders.register(OhosPreferenceProvider())
}
