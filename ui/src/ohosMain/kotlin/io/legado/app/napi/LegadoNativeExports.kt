@file:Suppress("unused")
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.legado.app.napi

import io.legado.app.constant.DebugTrace
import io.legado.app.OhosDebugTrace
import io.legado.app.OhosLaunchRequests
import io.legado.app.data.AppDbProviders
import io.legado.app.data.dao.ChapterListEntry
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookStorageProviders
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.config.OhosPreferenceProvider
import io.legado.app.help.config.registerOhosProviders
import io.legado.app.help.crash.NativeCrashLogWriter
import io.legado.app.ui.association.LegadoDeepLinkHandler
import io.legado.app.ui.root.AppNavigatorProviders
import io.legado.app.ui.root.AppRoute
import io.legado.app.utils.ChineseUtils
import io.legado.app.utils.KS_JSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.formatPercentUs as formatPercentUsValue
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.value
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.set
import platform.posix.memcpy
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.pointed
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.KSerializer
import io.legado.app.utils.systemNanoTime
import kotlin.native.CName

/**
 * KP5 鸿蒙 napi 桥接层: Kotlin/Native 导出的 C ABI 函数。
 *
 * ## 设计目的
 * ArkTS 不能直接调用 Kotlin 类/对象, 只能通过 napi 调用 C 函数。
 * 本文件用 `@CName("xxx")` 注解把若干 KMP 函数导出为 C ABI 符号,
 * 编译后会在 `liblegado_shared.so` 中生成以下符号:
 *
 * ### 工具类 (KP4 已存在)
 * - `legado_chinese_t2s(const char* input) -> const char*`
 * - `legado_chinese_s2t(const char* input) -> const char*`
 * - `legado_md5_encode(const char* input) -> const char*`
 * - `legado_format_percent_us(double) -> const char*`
 * - `legado_providers_registered() -> int`
 * - `legado_register_providers()`
 *
 * ### 业务类 (KP5 新增, 接入真实 KMP 数据)
 * - `legado_bookshelf_list() -> const char*` (返回 JSON 数组)
 * - `legado_search_book(const char* query) -> const char*` (返回 JSON 数组, 书架内搜索)
 * - `legado_load_chapter(const char* bookUrl, int chapterIndex) -> const char*` (返回章节内容)
 * - `legado_chapter_list(const char* bookUrl) -> const char*` (返回章节目录 JSON 数组)
 * - `legado_import_booksource(const char* json) -> int` (返回导入数量)
 *
 * ## 调用链
 * `ArkTS` → `napi (legado_napi.cpp 包装)` → `dlsym("legado_xxx")` →
 * `Kotlin/Native @CName 函数` → KMP 业务代码 (AppDbProviders/BookStorageProviders/ChineseUtils)
 *   → 返回字符串/整数
 *
 * ## 内存模型
 * - 入参 `const char*` 由 napi 层从 ArkTS 字符串拷贝构造 (CString)
 * - 字符串出参由 nativeHeap 分配，调用方复制后必须调用 legado_free_string 一次。
 * - 详细内存约定见 ohosApp/INTEROP.md
 *
 * ## 线程约定
 * Promise 接口统一由 NAPI 工作线程调用 legado_execute_async。
 * 兼容同步接口使用 [runBlocking]，只应在 Worker 中调用。
 *
 * ## 编译要求
 * - Kotlin/Native ohosArm64 target 启用 (`-PenableOhosTarget=true`)
 * - `binaries.sharedLib` 配置输出名为 `legado_shared` 的 .so
 *   (见 ui/build.gradle.kts sharedLib 段落注释)
 * - DevEco Studio 编译 entry 模块时把 .so 一起打包到 HAP
 */
// @CName 必须用于顶层函数。对象成员会在 C ABI 中增加 C++ 调用方未传入的 thiz 参数。
private fun allocateCString(value: String): CPointer<ByteVar> =
    allocateCString(value.encodeToByteArray())

// 直接写入最终 C 缓冲，避免为结尾的 NUL 再复制一份完整 ByteArray。
private fun allocateCString(bytes: ByteArray): CPointer<ByteVar> {
    val output = nativeHeap.allocArray<ByteVar>(bytes.size.toLong() + 1)
    if (bytes.isNotEmpty()) {
        bytes.usePinned { memcpy(output, it.addressOf(0), bytes.size.toULong()) }
    }
    output[bytes.size] = 0
    return output
}

@CName("legado_preferences_foreground")
fun preferencesForeground(active: Int): Int = try {
    val prefs = PreferenceProviders.get() as? OhosPreferenceProvider
    if (prefs?.setForeground(active != 0) == true) 1 else 0
} catch (_: Throwable) {
    0
}

@CName("legado_free_string")
fun freeLegadoString(value: CPointer<ByteVar>) {
    nativeHeap.free(value.rawValue)
}

/**
 * 二进制混合协议 dispatch 公共包装 (Image/PDF 桥): 控制面 JSON + 数据面裸字节 → C++。
 *
 * 字节用 [usePinned] 零拷贝直传 (pinned 期间调用 [dispatch], C++ 侧同步 malloc 深拷贝后返回,
 * 故 pinned 块内安全); 无字节面时传 null 指针 + 长度 0。
 *
 * @param dispatch C++ tsfn dispatch 入口 `void(*)(const char*, const void*, size_t)`
 * @param json 控制面 JSON 字符串
 * @param bytes 数据面裸字节 (null/空数组 = 无字节面)
 */
private fun dispatchBinary(
    dispatch: CPointer<CFunction<(CPointer<ByteVar>, COpaquePointer?, ULong) -> Unit>>,
    json: String,
    bytes: ByteArray?,
) {
    if (bytes == null || bytes.isEmpty()) {
        memScoped {
            dispatch(json.cstr.getPointer(this), null, 0uL)
        }
    } else {
        bytes.usePinned { pinned ->
            memScoped {
                dispatch(json.cstr.getPointer(this), pinned.addressOf(0), bytes.size.toULong())
            }
        }
    }
}

/**
 * 把 ArkTS → Kotlin 回调传来的数据面裸字节指针拷成 [ByteArray]。
 * null 指针 / 长度 0 / 长度超 Int 上限时返回 null (调用方按"无字节面"处理)。
 */
private fun COpaquePointer?.toByteArrayOrNull(len: ULong): ByteArray? {
    if (this == null || len == 0uL || len > Int.MAX_VALUE.toULong()) return null
    return reinterpret<ByteVar>().readBytes(len.toInt())
}

// ===== 工具类函数 (KP4 已存在) =====

/**
 * 繁体 → 简体。
 *
 * 入参 [input] 为 UTF-8 C 字符串 (napi 层拷贝构造); 出参为 UTF-8 C 字符串。
 * 返回值生命周期由 napi 层负责 (napi_create_string_utf8 会拷贝)。
 */
@CName("legado_chinese_t2s")
fun chineseT2S(input: CPointer<ByteVar>): CPointer<ByteVar> {
    val inputStr = input.toKString()
    val result = ChineseUtils.t2s(inputStr)
    return allocateCString(result)
}

/**
 * 简体 → 繁体。
 */
@CName("legado_chinese_s2t")
fun chineseS2T(input: CPointer<ByteVar>): CPointer<ByteVar> {
    val inputStr = input.toKString()
    val result = ChineseUtils.s2t(inputStr)
    return allocateCString(result)
}

/**
 * MD5 摘要 (返回 32 字符 hex 字符串)。
 */
@CName("legado_md5_encode")
fun md5Encode(input: CPointer<ByteVar>): CPointer<ByteVar> {
    val inputStr = input.toKString()
    val result = MD5Utils.md5Encode(inputStr)
    return allocateCString(result)
}

/**
 * 百分比格式化 (US locale, "12.3%")。
 */
@CName("legado_format_percent_us")
fun formatPercentUs(value: Double): CPointer<ByteVar> {
    val result = formatPercentUsValue(value)
    return allocateCString(result)
}

/**
 * 检查 KMP provider 是否已注册。
 *
 * @return 1 = 已注册, 0 = 未注册
 */
@CName("legado_providers_registered")
fun providersRegistered(): Int {
    return try {
        AppConfigProviders.get()
        PreferenceProviders.get()
        1
    } catch (e: Throwable) {
        0
    }
}

/**
 * 触发 provider 注册 (ArkTS EntryAbility.onCreate 调用, 须在 filesDir/cacheDir 注入之后:
 * OhosDatabaseDriver 等消费方在注册时就取真实沙盒路径)。
 */
@CName("legado_register_providers")
fun registerProviders() {
    registerOhosProviders()
}

// 同步兼容接口和异步任务共用查询。仅同步接口将异常折叠为空结果。
private suspend fun shelfJson(query: String? = null): String {
    val started = DebugTrace.start()
    val dao = AppDbProviders.get().bookDao
    // flowByGroup 对特殊分组 IdAll 正确包含未分组书。
    val books = if (query == null) {
        dao.flowByGroup(BookGroup.IdAll).first()
    } else {
        dao.searchShelfBooks(query).first()
    }
    return encodeBridgeList(if (query == null) "shelf" else "search", started, books, Book.serializer())
}

private suspend fun cachedChapter(url: String, index: Int): String {
    val db = AppDbProviders.get()
    val book = db.bookDao.getBook(url) ?: return ""
    val chapter = db.bookChapterDao.getChapter(url, index) ?: return ""
    currentCoroutineContext().ensureActive()
    return BookStorageProviders.get().getContent(book, chapter) ?: ""
}

private suspend fun chaptersJson(url: String): String {
    val started = DebugTrace.start()
    val chapters = AppDbProviders.get().bookChapterDao.getChapterEntries(url)
    return encodeBridgeList("chapters", started, chapters, ChapterListEntry.serializer())
}

// 直接编码查询行，逐行检查取消，无需中间 JSON 树或第二份列表。
private suspend fun <T> encodeBridgeList(
    kind: String, started: Long, rows: List<T>, serializer: KSerializer<T>,
): String {
    val context = currentCoroutineContext()
    context.ensureActive()
    val encoding = DebugTrace.start()
    val checked = object : AbstractList<T>() {
        override val size get() = rows.size
        override fun get(index: Int): T {
            context.ensureActive()
            return rows[index]
        }
    }
    val result = KS_JSON.encodeToString(ListSerializer(serializer), checked)
    if (started != 0L) DebugTrace.event("PERF") {
        val queryUs = (encoding - started) / 1000
        val encodeUs = (systemNanoTime() - encoding) / 1000
        "bridge list=$kind rows=${rows.size} queryUs=$queryUs encodeUs=$encodeUs chars=${result.length}"
    }
    return result
}

private class InvalidSourceJson : Exception()

private suspend fun importSources(json: String): Int {
    val sources = try {
        KS_JSON.decodeFromString(ListSerializer(BookSource.serializer()), json)
    } catch (_: IllegalArgumentException) {
        throw InvalidSourceJson()
    }
    val valid = sources.filter { it.bookSourceName.isNotBlank() && it.bookSourceUrl.isNotBlank() }
    if (valid.isNotEmpty()) AppDbProviders.get().bookSourceDao.insert(*valid.toTypedArray())
    return valid.size
}

private fun syncText(fallback: String, block: suspend () -> String): CPointer<ByteVar> =
    allocateCString(runCatching { runBlocking { block() } }.getOrDefault(fallback))

@CName("legado_bookshelf_list")
fun bookshelfList(): CPointer<ByteVar> = syncText("[]") { shelfJson() }

@CName("legado_search_book")
fun searchBook(query: CPointer<ByteVar>): CPointer<ByteVar> =
    syncText("[]") { shelfJson(query.toKString()) }

@CName("legado_load_chapter")
fun loadChapter(bookUrl: CPointer<ByteVar>, chapterIndex: Int): CPointer<ByteVar> =
    syncText("") { cachedChapter(bookUrl.toKString(), chapterIndex) }

@CName("legado_chapter_list")
fun chapterList(bookUrl: CPointer<ByteVar>): CPointer<ByteVar> =
    syncText("[]") { chaptersJson(bookUrl.toKString()) }

@CName("legado_import_booksource")
fun importBookSource(json: CPointer<ByteVar>): Int =
    runCatching { runBlocking { importSources(json.toKString()) } }.getOrDefault(0)

// 仅已提交的只读任务持有 Job。C++ 在工作项完成后释放引用，取消不会提前释放。
@CName("legado_async_job_create")
fun createAsyncJob(): COpaquePointer? = runCatching {
    StableRef.create<Job>(Job()).asCPointer()
}.getOrNull()

@CName("legado_async_job_cancel")
fun cancelAsyncJob(handle: COpaquePointer) {
    runCatching { handle.asStableRef<Job>().get().cancel() }
}

@CName("legado_async_job_release")
fun releaseAsyncJob(handle: COpaquePointer) {
    handle.asStableRef<Job>().dispose()
}

/**
 * 仅供 NAPI execute 工作线程调用。size 为 UTF-8 字节数（保留正文中的 NUL），
 * 导入时为记录数。负数表示失败，返回值为稳定错误码，避免传出书源、正文或堆栈。
 * 所有非空指针均由 complete 回调调用 legado_free_string 释放。
 */
@CName("legado_execute_async")
fun executeAsync(
    method: CPointer<ByteVar>,
    input: CPointer<ByteVar>,
    index: Int,
    size: CPointer<IntVar>,
    handle: COpaquePointer?,
): CPointer<ByteVar>? {
    size.pointed.value = -1
    return try {
        val name = method.toKString()
        if (name == "importBookSourceAsync") {
            size.pointed.value = runBlocking { importSources(input.toKString()) }
            return null
        }
        val job = checkNotNull(handle).asStableRef<Job>().get()
        job.ensureActive()
        val arg = input.toKString()
        val result = runBlocking(job) {
            currentCoroutineContext().ensureActive()
            when (name) {
                "bookshelfListAsync" -> shelfJson()
                "searchBookAsync" -> shelfJson(arg)
                "loadChapterAsync" -> cachedChapter(arg, index)
                "chapterListAsync" -> chaptersJson(arg)
                "buildMarkdownViewerHtmlAsync" -> OhosMarkdownViewer.buildHtmlSuspending()
                else -> null
            }
        } ?: return allocateCString("E_METHOD")
        job.ensureActive()
        if (name == "buildMarkdownViewerHtmlAsync" && result.isEmpty()) return allocateCString("E_MARKDOWN")
        val bytes = result.encodeToByteArray()
        job.ensureActive()
        val output = allocateCString(bytes)
        size.pointed.value = bytes.size
        output
    } catch (error: Throwable) {
        val code = when (error) {
            is InvalidSourceJson -> "E_SOURCE_JSON"
            is kotlinx.coroutines.CancellationException -> "E_CANCELLED"
            else -> "E_KOTLIN"
        }
        runCatching { allocateCString(code) }.getOrNull()
    }
}

// ===== FileDir / CacheDir 路径注入 (ArkTS → Kotlin, KP7+) =====

/**
 * 注入鸿蒙应用沙盒 filesDir 路径 (ArkTS EntryAbility.onCreate 调用)。
 *
 * 调用链: `ArkTS EntryAbility` → `legado.registerFileDir(context.filesDir)` →
 * napi (legado_napi.cpp RegisterFileDir) → dlsym("legado_register_file_dir") →
 * 本函数 → [OhosNativeBridge.registerFileDirFn]。
 *
 * # 时机
 * 必须在 `legado.registerOhosProviders()` 之前调用, 使 OhosDatabaseDriver.defaultDbPath /
 * BookStorage 等读到的 [io.legado.app.help.file.AppFilesDirs.filesDir] 为真实沙盒路径
 * (而非 POSIX user.dir 回退路径)。即便迟到, AppFilesDirs 用计算 getter +
 * registerOhosProviders 重注册机制可自愈 (见 [OhosNativeBridge.registerFileDirFn])。
 *
 * # 跨语言传递
 * 单一路径字符串直接传 (无需 JSON 包装: payload 仅一字段, JSON 化徒增 ArkTS 侧 parse 开销;
 * 与 toast/notification 多字段 payload 用 KS_JSON 不同)。
 *
 * @param path filesDir 绝对路径 (UTF-8 C 字符串, 如 `/data/storage/el2/base/haps/entry/files`)
 */
@CName("legado_register_file_dir")
fun registerFileDir(path: CPointer<ByteVar>) {
    OhosNativeBridge.registerFileDirFn(path.toKString())
}

/**
 * 注入鸿蒙应用沙盒 cacheDir 路径 (ArkTS EntryAbility.onCreate 调用)。
 *
 * @param path cacheDir 绝对路径 (UTF-8 C 字符串, 如 `/data/storage/el2/base/haps/entry/cache`)
 */
@CName("legado_register_cache_dir")
fun registerCacheDir(path: CPointer<ByteVar>) {
    OhosNativeBridge.registerCacheDirFn(path.toKString())
}

/**
 * 注入应用版本名 (ArkTS EntryAbility.onCreate 调用)。
 *
 * 调用链: `ArkTS EntryAbility` → `legado.registerAppVersion(name)` →
 * napi (legado_napi.cpp RegisterAppVersion) → dlsym("legado_register_app_version") →
 * 本函数 → [OhosNativeBridge.registerAppVersionFn]。
 *
 * # 为何由 ArkTS 侧读
 * 版本号在 app.json5 且构建阶段被 hvigorfile.ts 覆写, Kotlin/Native 无读取应用包信息的
 * API, 只能由 ArkTS 读 [bundleManager.getBundleInfoForSelfSync] 后注入 (同 FileDir 模式)。
 *
 * # 跨语言传递
 * 单一版本名字符串直接传 (同 registerFileDir, 无需 JSON 包装)。
 *
 * @param versionName 应用版本名 (如 `3.26.092614`, 与安卓端 versionName 同源)
 */
@CName("legado_register_app_version")
fun registerAppVersion(versionName: CPointer<ByteVar>) {
    OhosNativeBridge.registerAppVersionFn(versionName.toKString())
}

@CName("legado_enable_debug_trace")
fun enableDebugTrace() {
    if (DebugTrace.store != null) return
    val dir = OhosNativeBridge.getFilesDir() ?: return
    DebugTrace.install(OhosDebugTrace(dir))
    DebugTrace.event("APP") { "start version=${OhosNativeBridge.getAppVersionName()}" }
}

/**
 * 宿主层 (ArkTS) 崩溃现场落盘 (系统崩溃事件订阅回调调用)。
 *
 * 调用链: `ArkTS hiAppEvent watcher (APP_CRASH)` → `legado.reportHostException(kind, detail)`
 * → napi (legado_napi.cpp ReportHostException) → legado_report_host_exception → 本函数。
 *
 * # 为何需要这条通道
 * 崩溃在下次启动由系统补报给 watcher, 而 ArkTS 与 Kotlin 是两个运行时, 现场要落到
 * 同一个崩溃日志目录只能过桥。落盘走 [NativeCrashLogWriter.writeException],
 * 与 K/N 崩溃日志同目录同文件名口径, 用户在"关于 → 崩溃日志"里能一并看到。
 *
 * # 跨语言传递
 * 两个字符串直接传 (无需 JSON 包装, 与 registerFileDir 同思路)。
 *
 * @param kind 崩溃来源描述 (如 `ohos-system-crash`)
 * @param detail 系统给的现场文本 (含全量线程栈与故障日志内容)
 */
@CName("legado_report_host_exception")
fun reportHostException(kind: CPointer<ByteVar>, detail: CPointer<ByteVar>): Int = try {
    val name = NativeCrashLogWriter.writeException(kind.toKString(), detail.toKString(), verify = true)
    if (name != null) 1 else 0
} catch (_: Throwable) {
    0
}

/**
 * 注入显示物理像素尺寸 (ArkTS EntryAbility.onWindowStageCreate 调用)。
 *
 * 调用链: `ArkTS EntryAbility` → `legado.registerScreenSize(w, h)` →
 * napi (legado_napi.cpp RegisterScreenSize) → dlsym("legado_register_screen_size") →
 * 本函数 → [OhosNativeBridge.registerScreenSizeFn]。
 *
 * # 时机
 * EntryAbility.onWindowStageCreate 中 loadContent 之前调用 (任何 shared 对话框尺寸计算之前;
 * sharedUiMain AppDialogSizes 未注册 ScreenInfoProviders 时 get() 直接 error 导致对话框崩溃)。
 *
 * # 跨语言传递
 * 两个 int 直接传 (无需 JSON 包装: payload 仅两字段, 与 registerFileDir 同思路)。
 *
 * @param widthPx 显示物理像素宽度 (vp × densityPixels, 与 iOS nativeBounds / Android displayMetrics 语义一致)
 * @param heightPx 显示物理像素高度
 */
@CName("legado_register_screen_size")
fun registerScreenSize(widthPx: Int, heightPx: Int) {
    OhosNativeBridge.registerScreenSizeFn(widthPx, heightPx)
}

// ===== legado:// deep link 投递 (ArkTS → Kotlin, 被动接收无回调) =====

/**
 * 投递 legado:// / yuedu:// deep link (ArkTS EntryAbility.onCreate/onNewWant 调用)。
 *
 * 调用链: `ArkTS EntryAbility.handleDeepLink(want)` → `legado.handleDeepLink(want.uri)` →
 * napi (legado_napi.cpp HandleDeepLink) → dlsym("legado_handle_deep_link") →
 * 本函数 → [LegadoDeepLinkHandler.handle] → 解析后写入 `pending` (StateFlow)。
 *
 * 消费侧是 [io.legado.app.MainOhos] 尾部的
 * [io.legado.app.ui.association.DeepLinkImportHost], 弹勾选对话框后入库。
 *
 * # 时机
 * pending 是 StateFlow, 冷启动 (onCreate) 早于 Compose 组合投递也不丢, 组合起来即消费。
 *
 * # 跨语言传递
 * 单一 URL 字符串直接传 (同 [registerFileDir], 无需 JSON 包装)。
 * 无回调: ArkTS 只需知道是否已识别, 同步返回即可。
 *
 * @param url deep link URL (UTF-8 C 字符串, 如 `legado://import/bookSource?src=https://...`)
 * @return 1=已识别并记录待导入; 0=非 legado/yuedu scheme 或缺 src 参数 (ArkTS 可透传其他处理)
 */
@CName("legado_handle_deep_link")
fun handleDeepLink(url: CPointer<ByteVar>): Int =
    if (LegadoDeepLinkHandler.handle(url.toKString())) 1 else 0

// ===== Toast/Notification tsfn 注入 (KP7+, C++ → Kotlin dispatch 函数指针注入) =====

/**
 * 注入 toast dispatch 函数指针 (由 legado_napi.cpp RegisterToastCallback 调用)。
 *
 * 调用链: `ArkTS registerToastCallback(cb)` → C++ 创建 napi_threadsafe_function 包装 cb →
 * C++ dlsym("legado_register_toast_fn") → 本函数 → 把 [dispatch] 包成 (String) -> Unit lambda →
 * [OhosNativeBridge.registerToastFn]。
 *
 * 之后 KMP 业务调用 [OhosNativeBridge.showToast] 时, 调用链:
 * `OhosNativeBridge.showToast` → `toastTsfn?.invoke(json)` → 本 lambda → `dispatch(json.cstr)` →
 * C++ ohos_toast_dispatch → napi_call_threadsafe_function → ToastCallJs (ArkTS 主线程) → ArkTS cb(json)。
 *
 * # 跨语言传递
 * [dispatch] 是 C++ 函数 `ohos_toast_dispatch(const char*)` 的地址, 接收 JSON 字符串,
 * 内部 napi_call_threadsafe_function 跨线程 dispatch 到 ArkTS。
 * Kotlin 侧用 [memScoped] 分配临时 C 字符串 (调用结束即回收); C++ 侧 ohos_toast_dispatch
 * 内部会 malloc 拷贝一份 (napi_call_threadsafe_function 异步, 原指针生命周期不可控), 故临时指针安全。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_toast_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_toast_fn")
fun registerToastFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerToastFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * 注入 notification dispatch 函数指针 (由 legado_napi.cpp RegisterNotificationCallback 调用)。
 *
 * 同 [registerToastFn], 注入到 [OhosNativeBridge.notificationTsfn],
 * 使 KMP [OhosNativeBridge.showNotification] / [OhosNativeBridge.cancelNotification]
 * 能跨线程 dispatch 到 ArkTS。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_notification_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_notification_fn")
fun registerNotificationFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerNotificationFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

// ===== Image tsfn 注入 + ArkTS → Kotlin 结果回调 (KP8+) =====

/**
 * 注入 image dispatch 函数指针 (由 legado_napi.cpp RegisterImageCallback 调用)。
 *
 * 同 [registerToastFn], 注入到 [OhosNativeBridge.imageTsfn],
 * 使 KMP [OhosNativeBridge.invokeImageSync] 能跨线程 dispatch 图片操作请求到 ArkTS。
 * ArkTS 处理完成后通过 [imageCallback] (@CName legado_image_callback) 回送结果。
 *
 * # 混合协议 (JSON + 裸字节, 同 WebView 桥思路)
 * [dispatch] 接收控制面 JSON (requestId/action/payload) + 数据面裸字节 (decode 的图片字节)。
 * 字节经 usePinned 零拷贝直传 C++ (ohos_image_dispatch 内 malloc 深拷贝, 因 tsfn 异步投递
 * 原指针生命周期不可控), C++ 用 napi_create_external_arraybuffer 包成 ArrayBuffer 传给 ArkTS,
 * 不经 base64 (避免 33% 体积膨胀 + 双端编解码拷贝), 二进制保真。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_image_dispatch`),
 *   类型 `void(*)(const char*, const void*, size_t)` (JSON + 裸字节 + 长度)
 */
@CName("legado_register_image_fn")
fun registerImageFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, COpaquePointer?, ULong) -> Unit>>) {
    OhosNativeBridge.registerImageFn { json, bytes ->
        dispatchBinary(dispatch, json, bytes)
    }
}

/**
 * ArkTS → Kotlin 图片操作结果回调 (由 legado_napi.cpp ImageCallback 调用, 混合协议)。
 *
 * 调用链: `ArkTS imageCallback(requestId, resultJson, body?)` → napi (legado_napi.cpp ImageCallback) →
 * dlsym("legado_image_callback") → 本函数 → [OhosNativeBridge.onImageResult] →
 * 唤醒 [OhosNativeBridge.invokeImageSync] 中阻塞的 CompletableDeferred。
 *
 * # 跨语言传递
 * - [requestId]: 64 位整数, 与 [OhosNativeBridge.invokeImageSync] 生成的 requestId 一致
 * - [result]: 控制面结果 JSON (不含字节):
 *   - decode/crop/stitch 成功: `{ ok: true, pixelMapId: <number> }`
 *   - split 成功: `{ ok: true, pixelMapIds: [...] }`
 *   - size 成功: `{ ok: true, width, height }`
 *   - encode 成功: `{ ok: true }` (packed 字节走 [bytes] 裸参)
 *   - 失败: `{ ok: false, error: "..." }`
 * - [bytes]: 数据面裸字节 (C++ 用 napi_get_arraybuffer_info 零拷贝取 ArrayBuffer 数据指针;
 *   仅 encode 回传 packed 图片, 其余操作/失败为 null)
 * - [bytesLen]: [bytes] 长度 (无字节面时为 0)
 *
 * # 线程语义
 * ArkTS 主线程调用 napi → C++ dlsym → 本函数, 运行在 ArkTS 主线程;
 * CompletableDeferred.complete 线程安全, 可安全唤醒 JS 引擎线程的 runBlocking。
 *
 * @param requestId 请求 ID (与 invokeImageSync 生成的 requestId 对应)
 * @param result ArkTS 返回的控制面结果 JSON 字符串 (UTF-8 C 字符串)
 * @param bytes ArkTS 返回的数据面裸字节指针 (ArrayBuffer data, 无字节面时为 null)
 * @param bytesLen 数据面字节长度 (无字节面时为 0)
 */
@CName("legado_image_callback")
fun imageCallback(
    requestId: Long,
    result: CPointer<ByteVar>,
    bytes: COpaquePointer?,
    bytesLen: ULong
) {
    OhosNativeBridge.onImageResult(
        requestId,
        result.toKString(),
        bytes.toByteArrayOrNull(bytesLen)
    )
}

/**
 * 注入 PDF gen 版 dispatch (由 legado_napi.cpp RegisterPdfCallback 经 RegisterTsfnWithGen 调用)。
 *
 * 与 filePicker gen 版同型: dispatch 三参 `(json, gen, requestId)`, 请求面纯 JSON;
 * ArkTS 处理完成后经 [pdfCallback] (@CName legado_pdf_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_pdf_dispatch_gen`),
 *   类型 `void(*)(const char*, int64_t gen, int64_t request_id)`
 */
@CName("legado_register_pdf_gen_fn")
fun registerPdfGenFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long, Long) -> Unit>>) {
    OhosNativeBridge.registerPdfDispatchGen { json, gen, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), gen, requestId)
        }
    }
}

/** 注入 PDF 通道本次注册的代次 (C++ 每次重绑 +1): 旧代次在途请求按通道结算。 */
@CName("legado_set_pdf_epoch")
fun setPdfChannelEpoch(epoch: Long) {
    OhosNativeBridge.setPdfChannelEpoch(epoch)
}

/**
 * ArkTS → Kotlin PDF 操作结果回调 (由 legado_napi.cpp PdfCallback 调用, 混合协议)。
 *
 * 调用链: `ArkTS pdfCallback(requestId, resultJson, body?)` → napi →
 * dlsym("legado_pdf_callback") → 本函数 → [OhosNativeBridge.onPdfResult] →
 * 唤醒 [OhosNativeBridge.invokePdfSync] 中阻塞的 CompletableDeferred。
 *
 * @param requestId 请求 ID (与 invokePdfSync 生成的 requestId 对应)
 * @param result 控制面结果 JSON ({ok,pageCount}/{ok,width,height}/{ok:false,error}, 不含字节)
 * @param bytes 数据面裸字节 (仅 renderPage 回传 JPEG; 其余操作/失败为 null)
 * @param bytesLen [bytes] 长度 (无字节面时为 0)
 */
@CName("legado_pdf_callback")
fun pdfCallback(
    requestId: Long,
    result: CPointer<ByteVar>,
    bytes: COpaquePointer?,
    bytesLen: ULong
) {
    OhosNativeBridge.onPdfResult(
        requestId,
        result.toKString(),
        bytes.toByteArrayOrNull(bytesLen)
    )
}

// ===== Media tsfn 注入 + ArkTS → Kotlin 事件回调 (KP8+) =====

/**
 * 注入 media dispatch 函数指针 (由 legado_napi.cpp RegisterMediaCallback 调用)。
 *
 * 同 [registerToastFn], 注入到 [OhosNativeBridge.mediaTsfn],
 * 使 KMP [OhosNativeBridge.sendMediaCommand] 能跨线程 dispatch 播放器命令到 ArkTS。
 * ArkTS AVPlayer 事件通过 [mediaEvent] (@CName legado_media_event) 回送。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_media_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_media_fn")
fun registerMediaFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerMediaFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin media 事件回调 (由 legado_napi.cpp MediaEvent 调用)。
 *
 * 调用链: `ArkTS mediaEvent(eventJson)` → napi (legado_napi.cpp MediaEvent) →
 * dlsym("legado_media_event") → 本函数 → [OhosNativeBridge.onMediaEvent] →
 * 转发给 [OhosNativeBridge.MediaEventListener] (即 OhosHttpTtsPlayer)。
 *
 * # 事件类型
 * - onReady: AVPlayer 准备完成 (对应 [HttpTtsPlayerListener.onReady])
 * - onEndOfMedia: 播放结束 (对应 [HttpTtsPlayerListener.onEndOfMedia])
 * - onError: 播放错误 (对应 [HttpTtsPlayerListener.onError])
 * - onBufferingUpdate: 缓冲进度 (对应 [HttpTtsPlayerListener.onBufferingUpdate])
 * - onDuration: 总时长更新 (Kotlin 缓存 duration getter 返回值)
 * - onPosition: 播放位置更新 (Kotlin 缓存 currentPosition getter 返回值)
 * - onPlaying/onPaused: 播放/暂停状态 (Kotlin 缓存 isPlaying getter 返回值)
 *
 * @param event 事件 JSON 字符串 (UTF-8 C 字符串, 如 `{"event":"onReady"}`)
 */
@CName("legado_media_event")
fun mediaEvent(event: CPointer<ByteVar>) {
    OhosNativeBridge.onMediaEvent(event.toKString())
}

// ===== TTS tsfn 注入 + ArkTS → Kotlin 事件回调 (同 Media 模式) =====

/**
 * 注入 tts dispatch 函数指针 (由 legado_napi.cpp RegisterTtsCallback 调用)。
 *
 * 同 [registerMediaFn], 注入到 [OhosNativeBridge.ttsTsfn],
 * 使 KMP [OhosNativeBridge.sendTtsCommand] 能跨线程 dispatch TTS 命令到 ArkTS。
 * ArkTS @ohos.textToSpeech 事件通过 [ttsEvent] (@CName legado_tts_event) 回送。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_tts_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_tts_fn")
fun registerTtsFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerTtsFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin TTS 事件回调 (由 legado_napi.cpp TtsEvent 调用)。
 *
 * 调用链: `ArkTS ttsEvent(eventJson)` → napi (legado_napi.cpp TtsEvent) →
 * dlsym("legado_tts_event") → 本函数 → [OhosNativeBridge.onTtsEvent] →
 * 转发给 [OhosNativeBridge.TtsEventListener] (即 OhosSystemTtsEngine)。
 *
 * # 事件类型
 * - onStart: TTS 开始播报 (对应 [TtsProgressListener.onStart])
 * - onComplete: TTS 播报完成 (对应 [TtsProgressListener.onDone])
 * - onStop: TTS 停止播报 (对应 [TtsProgressListener.onDone])
 * - onError: TTS 错误 (对应 [TtsProgressListener.onError])
 *
 * @param event 事件 JSON 字符串 (UTF-8 C 字符串, 如 `{"event":"onStart","utteranceId":"xxx"}`)
 */
@CName("legado_tts_event")
fun ttsEvent(event: CPointer<ByteVar>) {
    OhosNativeBridge.onTtsEvent(event.toKString())
}

// ===== Crypto tsfn 注入 + ArkTS → Kotlin 结果回调 (KP8+, 同 Image 模式) =====

/**
 * 注入 crypto dispatch 函数指针 (由 legado_napi.cpp RegisterCryptoCallback 调用)。
 *
 * 同 [registerImageFn], 注入到 [OhosNativeBridge.cryptoTsfn],
 * 使 KMP [OhosNativeBridge.invokeCryptoSync] 能跨线程 dispatch crypto 操作请求到 ArkTS。
 * ArkTS CryptoBridgeHandler 处理完成后通过 [cryptoCallback] (@CName legado_crypto_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_crypto_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_crypto_fn")
fun registerCryptoFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerCryptoFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin crypto 操作结果回调 (由 legado_napi.cpp CryptoCallback 调用)。
 *
 * 调用链: `ArkTS cryptoCallback(requestId, resultJson)` → napi (legado_napi.cpp CryptoCallback) →
 * dlsym("legado_crypto_callback") → 本函数 → [OhosNativeBridge.onCryptoResult] →
 * 唤醒 [OhosNativeBridge.invokeCryptoSync] 中阻塞的 CompletableDeferred。
 *
 * # 跨语言传递
 * - [requestId]: 64 位整数, 与 [OhosNativeBridge.invokeCryptoSync] 生成的 requestId 一致
 * - [result]: UTF-8 C 字符串, JSON 格式:
 *   - encrypt/decrypt/sign 成功: `{ ok: true, data: "<base64>" }`
 *   - verify 成功: `{ ok: true, result: true/false }`
 *   - 失败: `{ ok: false, error: "<string>" }`
 *
 * @param requestId 请求 ID (与 invokeCryptoSync 生成的 requestId 对应)
 * @param result ArkTS 返回的结果 JSON 字符串 (UTF-8 C 字符串)
 */
@CName("legado_crypto_callback")
fun cryptoCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onCryptoResult(requestId, result.toKString())
}

// ===== WebView tsfn 注入 + ArkTS → Kotlin 结果回调 (同 Image/Crypto 模式) =====

/**
 * 注入 webView dispatch 函数指针 (由 legado_napi.cpp RegisterWebViewCallback 调用)。
 *
 * 同 [registerImageFn], 注入到 [OhosNativeBridge.webViewTsfn],
 * 使 KMP [OhosNativeBridge.invokeWebView] 能跨线程 dispatch 后台 WebView 请求到 ArkTS。
 * ArkTS WebViewBridgeHandler 用隐藏 Web 组件加载页面 + 执行 JS 取源码,
 * 完成后通过 [webViewCallback] (@CName legado_webview_callback) 回送结果。
 *
 * # 混合协议 (双字符串参数)
 * [dispatch] 接收两个 C 字符串: 控制面 JSON (requestId/action/payload) + 数据面裸 html。
 * html 不经 JSON 转义, 避免大段 HTML 的转义膨胀与双端编解码拷贝 (见 OhosNativeBridge
 * [OhosNativeBridge.OhosWebViewTsfnCallback] 注释)。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_webview_dispatch`), 类型 `void(*)(const char*, const char*)`
 */
@CName("legado_register_webview_fn")
fun registerWebViewFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerWebViewFn { json, html ->
        memScoped {
            dispatch(json.cstr.getPointer(this), html.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin webView 后台抓取结果回调 (由 legado_napi.cpp WebViewCallback 调用, 混合协议)。
 *
 * 调用链: `ArkTS webViewCallback(requestId, resultJson, bodyRaw)` → napi (legado_napi.cpp WebViewCallback) →
 * dlsym("legado_webview_callback") → 本函数 → [OhosNativeBridge.onWebViewResult] →
 * 唤醒 [OhosNativeBridge.invokeWebView] 中阻塞的 CompletableDeferred。
 *
 * # 跨语言传递
 * - [requestId]: 64 位整数, 与 [OhosNativeBridge.invokeWebView] 生成的 requestId 一致
 * - [result]: 控制面结果 JSON (WebViewResult 格式, 不含 body):
 *   - 成功: `{ ok: true, url, cookie? }`
 *   - 失败: `{ ok: false, error }`
 * - [body]: 数据面裸源码/命中 URL (不经 JSON 转义, UTF-8 C 字符串, 失败时为空串)
 *
 * @param requestId 请求 ID (与 invokeWebView 生成的 requestId 对应)
 * @param result ArkTS 返回的控制面结果 JSON 字符串 (UTF-8 C 字符串)
 * @param body ArkTS 返回的数据面裸源码字符串 (UTF-8 C 字符串)
 */
@CName("legado_webview_callback")
fun webViewCallback(requestId: Long, result: CPointer<ByteVar>, body: CPointer<ByteVar>) {
    OhosNativeBridge.onWebViewResult(requestId, result.toKString(), body.toKString())
}

// ===== Markdown 查看器 tsfn 注入 + ArkTS → Kotlin 事件回调 (同 Toast/Media 模式) =====

/**
 * 注入 markdown dispatch 函数指针 (由 legado_napi.cpp RegisterMarkdownCallback 调用)。
 *
 * 同 [registerToastFn], 注入到 [OhosNativeBridge.markdownTsfn],
 * 使 KMP [OhosNativeBridge.sendMarkdown] 能跨线程 dispatch 渲染请求到 ArkTS。
 * ArkTS MarkdownBridgeHandler 经 Index.ets 挂载的 Web 组件 runJavaScript 注入
 * renderMarkdown (marked.parse + hljs.highlightAll + github-markdown 亮/暗主题) 渲染。
 *
 * 调用链: `ArkTS registerMarkdownCallback(cb)` → C++ 创建 napi_threadsafe_function 包装 cb →
 * C++ dlsym("legado_register_markdown_fn") → 本函数 → 把 [dispatch] 包成 (String) -> Unit lambda →
 * [OhosNativeBridge.registerMarkdownFn]。之后 KMP MarkdownContent 组合时,
 * `markdownTsfn?.invoke(json)` → 本 lambda → `dispatch(json.cstr)` →
 * C++ ohos_markdown_dispatch → napi_call_threadsafe_function → MarkdownCallJs (ArkTS 主线程) → ArkTS cb(json)。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_markdown_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_markdown_fn")
fun registerMarkdownFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerMarkdownFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * ArkTS → Kotlin markdown 查看器事件回调 (由 legado_napi.cpp MarkdownEvent 调用)。
 *
 * 调用链: `ArkTS markdownEvent(eventJson)` → napi (legado_napi.cpp MarkdownEvent) →
 * dlsym("legado_markdown_event") → 本函数 → [OhosNativeBridge.onMarkdownEvent] →
 * 转发给 [OhosNativeBridge.MarkdownEventListener] (ohosMain 启动期注册, 走系统浏览器)。
 *
 * # 事件类型
 * - openLink: viewer 页面内 <a> 链接点击 (url 字段携带链接), 系统浏览器打开
 *
 * @param event 事件 JSON 字符串 (UTF-8 C 字符串, 如 `{"action":"openLink","url":"https://..."}`)
 */
@CName("legado_markdown_event")
fun markdownEvent(event: CPointer<ByteVar>) {
    OhosNativeBridge.onMarkdownEvent(event.toKString())
}

// ===== 统一平台事件 ArkTS → Kotlin 回调 (HTTP 下载进度 + 应用生命周期, 同 mediaEvent 模式) =====

/**
 * ArkTS → Kotlin 统一平台事件回调 (由 legado_napi.cpp PlatformEvent 调用)。
 *
 * 调用链: `ArkTS platformEvent(eventJson)` → napi (legado_napi.cpp PlatformEvent) →
 * dlsym("legado_platform_event") → 本函数 → [OhosNativeBridge.onPlatformEvent] →
 * OhosPlatformEventChannel 按 type 分发到 [OhosAppLifecycle] 等各事件消费方。
 *
 * 各事件源共用一个通道与一个 @CName 符号, 避免每个功能各建一套 C++ tsfn / napi 入口。
 *
 * @param event 事件 JSON (UTF-8 C 字符串):
 *   - 应用生命周期: `{"type":"lifecycle","event":"onForeground"|"onBackground"}`
 */
@CName("legado_platform_event")
fun platformEvent(event: CPointer<ByteVar>) {
    OhosNativeBridge.onPlatformEvent(event.toKString())
}

/**
 * 构建 Markdown 查看器完整 HTML (ArkTS → Kotlin 同步调用, 无参返回字符串)。
 *
 * 鸿蒙端 composeResources 打包进 liblegado_shared.so 内嵌资源, Web 组件无法直接按路径访问;
 * 本函数运行时从 composeResources 直读模板 + marked/highlight/github-markdown 亮暗 css,
 * 内联拼成完整 HTML (见 [OhosMarkdownViewer]), 供 ArkTS 侧 `WebviewController.loadData` 加载。
 * 单一数据源 (composeResources), 不产生任何平台端资源副本。
 *
 * # 线程
 * 内部纯内存读取 (不涉及 tsfn 回调), ArkTS 主线程同步调用安全; 结果进程内缓存。
 *
 * @return UTF-8 C 字符串, 完整 viewer HTML; 读取失败时为空串 (ArkTS 侧跳过 loadData)
 */
@CName("legado_build_markdown_viewer")
fun buildMarkdownViewerHtml(): CPointer<ByteVar> =
    allocateCString(OhosMarkdownViewer.buildHtml())

// ===== OpenUrl tsfn 注入 (KP8+, 同 Toast 模式, fire-and-forget dispatch) =====

/**
 * 注入 openUrl dispatch 函数指针 (由 legado_napi.cpp RegisterOpenUrlCallback 调用)。
 *
 * 同 [registerToastFn], 注入到 [OhosNativeBridge.openUrlTsfn],
 * 使 KMP [OhosNativeBridge.openUrl] 能跨线程 dispatch URL 打开请求到 ArkTS。
 * ArkTS 侧 SystemBridgeHandler.handleOpenUrl 调 `context.startAbility(Want.uri=url)` 打开 URL
 * (KMP 无 ArkTS API 访问能力, 需 tsfn 桥接; 与 showToast 走相同 fire-and-forget 模式)。
 *
 * 调用链: `ArkTS registerOpenUrlCallback(cb)` → C++ 创建 napi_threadsafe_function 包装 cb →
 * C++ dlsym("legado_register_open_url_fn") → 本函数 → 把 [dispatch] 包成 (String) -> Unit lambda →
 * [OhosNativeBridge.registerOpenUrlFn]。之后 KMP [OhosNativeBridge.openUrl] 调用时,
 * `openUrlTsfn?.invoke(json)` → 本 lambda → `dispatch(json.cstr)` →
 * C++ ohos_open_url_dispatch → napi_call_threadsafe_function → OpenUrlCallJs (ArkTS 主线程) → ArkTS cb(json)。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_open_url_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_open_url_fn")
fun registerOpenUrlFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerOpenUrlFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

// ===== FilePicker tsfn 注入 + ArkTS → Kotlin 结果回调 (KP8+, 同 Image/Crypto 模式) =====

/**
 * 注入 filePicker dispatch 函数指针 (由 legado_napi.cpp RegisterFilePickerCallback 调用)。
 *
 * 同 [registerImageFn]/[registerCryptoFn], 注入到 [OhosNativeBridge.filePickerTsfn],
 * 使 KMP [OhosNativeBridge.invokeFilePickerSync] 能跨线程 dispatch 文件选择请求到 ArkTS。
 * ArkTS FilePickerBridgeHandler 处理完成后通过 [filePickerCallback] (@CName legado_file_picker_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_file_picker_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_file_picker_fn")
fun registerFilePickerFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerFilePickerFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

@CName("legado_register_file_picker_gen_fn")
fun registerFilePickerGenFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long, Long) -> Unit>>) {
    OhosNativeBridge.registerFilePickerDispatchGen { json, gen, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), gen, requestId)
        }
    }
}

/** 注入该通道本次注册的代次 (C++ 每次重绑 +1): 关闭回执按来源代次结算。 */
@CName("legado_set_file_picker_epoch")
fun setFilePickerChannelEpoch(epoch: Long) {
    OhosNativeBridge.setFilePickerChannelEpoch(epoch)
}

/**
 * ArkTS → Kotlin filePicker 操作结果回调 (由 legado_napi.cpp FilePickerCallback 调用)。
 *
 * 调用链: `ArkTS filePickerCallback(requestId, resultJson)` → napi (legado_napi.cpp FilePickerCallback) →
 * dlsym("legado_file_picker_callback") → 本函数 → [OhosNativeBridge.onFilePickerResult] →
 * 唤醒 [OhosNativeBridge.invokeFilePickerSync] 中阻塞的 CompletableDeferred。
 *
 * # 跨语言传递
 * - [requestId]: 64 位整数, 与 [OhosNativeBridge.invokeFilePickerSync] 生成的 requestId 一致
 * - [result]: UTF-8 C 字符串, JSON 格式:
 *   - pickDocuments 成功: `{ ok: true, uris: ["<uri1>", "<uri2>", ...] }`
 *   - pickDocuments 用户取消: `{ ok: true, cancelled: true }`
 *   - copyDocumentTo / saveImageToAlbum 成功: `{ ok: true }`
 *   - 失败: `{ ok: false, error: "<string>" }`
 *
 * @param requestId 请求 ID (与 invokeFilePickerSync 生成的 requestId 对应)
 * @param result ArkTS 返回的结果 JSON 字符串 (UTF-8 C 字符串)
 */
@CName("legado_file_picker_callback")
fun filePickerCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onFilePickerResult(requestId, result.toKString())
}

// ===== Pasteboard tsfn 注入 + ArkTS → Kotlin 结果回调 (同 FilePicker 模式) =====

/**
 * 注入 pasteboard dispatch 函数指针 (由 legado_napi.cpp RegisterPasteboardCallback 调用)。
 *
 * 注入到 [OhosNativeBridge.pasteboardTsfn], 使 KMP [OhosNativeBridge.invokePasteboardSync]
 * 能跨线程 dispatch 剪贴板读写请求到 ArkTS。ArkTS PasteboardBridgeHandler 处理完成后
 * 通过 [pasteboardCallback] (@CName legado_pasteboard_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_pasteboard_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_pasteboard_fn")
fun registerPasteboardFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long) -> Unit>>) {
    OhosNativeBridge.registerPasteboardFn { json, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), requestId)
        }
    }
}

/**
 * ArkTS → Kotlin pasteboard 操作结果回调 (由 legado_napi.cpp PasteboardCallback 调用)。
 *
 * @param requestId 请求 ID (与 invokePasteboardSync 生成的 requestId 对应)
 * @param result 结果 JSON: read 成功 `{ ok: true, text: "..." }`, write 成功 `{ ok: true }`,
 *   失败 `{ ok: false, error: "..." }`
 */
@CName("legado_pasteboard_callback")
fun pasteboardCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onPasteboardResult(requestId, result.toKString())
}

// ===== Network tsfn 注入 + ArkTS → Kotlin 结果回调 (同 Pasteboard 模式) =====

/**
 * 注入 network dispatch 函数指针 (由 legado_napi.cpp RegisterNetworkCallback 调用)。
 *
 * 注入到 [OhosNativeBridge.networkTsfn], 使 KMP [OhosNativeBridge.invokeNetworkSync]
 * 能跨线程 dispatch 网络状态查询到 ArkTS。ArkTS NetworkBridgeHandler
 * (@ohos.net.connection getDefaultNetSync + getConnectionPropertiesSync) 查询完成后
 * 通过 [networkCallback] (@CName legado_network_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_network_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_network_fn")
fun registerNetworkFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long) -> Unit>>) {
    OhosNativeBridge.registerNetworkFn { json, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), requestId)
        }
    }
}

/**
 * ArkTS → Kotlin network 查询结果回调 (由 legado_napi.cpp NetworkCallback 调用)。
 *
 * @param requestId 请求 ID (与 invokeNetworkSync 生成的 requestId 对应)
 * @param result 结果 JSON: 成功 `{ ok: true, network: boolean, wifi: boolean }`,
 *   失败 `{ ok: false, error: "..." }`
 */
@CName("legado_network_callback")
fun networkCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onNetworkResult(requestId, result.toKString())
}

// ===== Window / Battery tsfn 注入 (此前 OhosNativeBridge 已备桥, 缺 C ABI 入口) =====

/**
 * 注入 window dispatch 函数指针 (由 legado_napi.cpp RegisterWindowCallback 调用)。
 *
 * 未注入时 [OhosNativeBridge.sendWindowCommand] 恒丢弃命令, 全屏/常亮/方向/系统栏全部失效。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_window_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_window_fn")
fun registerWindowFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerWindowFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

@CName("legado_register_window_gen_fn")
fun registerWindowGenFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long, Long) -> Unit>>) {
    OhosNativeBridge.registerWindowDispatchGen { json, gen, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), gen, requestId)
        }
    }
}

/** 注入该通道本次注册的代次 (C++ 每次重绑 +1): 关闭回执按来源代次结算。 */
@CName("legado_set_window_epoch")
fun setDialogChannelEpoch(epoch: Long) {
    OhosNativeBridge.setDialogChannelEpoch(epoch)
}

/**
 * 注入 battery dispatch 函数指针 (由 legado_napi.cpp RegisterBatteryCallback 调用)。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_battery_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_battery_fn")
fun registerBatteryFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long) -> Unit>>) {
    OhosNativeBridge.registerBatteryFn { json, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), requestId)
        }
    }
}

/**
 * ArkTS → Kotlin 电量查询结果回调 (由 legado_napi.cpp BatteryCallback 调用)。
 *
 * @param result `{ ok: true, level: 85 }` 或 `{ ok: false, error: "..." }`
 */
@CName("legado_battery_callback")
fun batteryCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onBatteryResult(requestId, result.toKString())
}

// ===== Share / Keyboard / Permission tsfn 注入 (PlatformServices 能力补齐) =====

/**
 * 注入 share dispatch 函数指针 (由 legado_napi.cpp RegisterShareCallback 调用)。
 *
 * 未注入时 [io.legado.app.OhosPlatformServices] 的分享降级为写剪贴板 + toast。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_share_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_share_fn")
fun registerShareFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerShareFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * 注入 keyboard dispatch 函数指针 (由 legado_napi.cpp RegisterKeyboardCallback 调用)。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_keyboard_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_keyboard_fn")
fun registerKeyboardFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerKeyboardFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

/**
 * 注入 permission dispatch 函数指针 (由 legado_napi.cpp RegisterPermissionCallback 调用)。
 *
 * ArkTS 处理完成后通过 [permissionCallback] (@CName legado_permission_callback) 回送结果。
 *
 * @param dispatch C++ tsfn dispatch 入口 (`ohos_permission_dispatch`), 类型 `void(*)(const char*)`
 */
@CName("legado_register_permission_fn")
fun registerPermissionFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>) -> Unit>>) {
    OhosNativeBridge.registerPermissionFn { json ->
        memScoped {
            dispatch(json.cstr.getPointer(this))
        }
    }
}

@CName("legado_register_permission_gen_fn")
fun registerPermissionGenFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Long, Long) -> Unit>>) {
    OhosNativeBridge.registerPermissionDispatchGen { json, gen, requestId ->
        memScoped {
            dispatch(json.cstr.getPointer(this), gen, requestId)
        }
    }
}

/** 注入该通道本次注册的代次 (C++ 每次重绑 +1): 关闭回执按来源代次结算。 */
@CName("legado_set_permission_epoch")
fun setPermissionChannelEpoch(epoch: Long) {
    OhosNativeBridge.setPermissionChannelEpoch(epoch)
}

/**
 * ArkTS → Kotlin 权限查询/申请结果回调 (由 legado_napi.cpp PermissionCallback 调用)。
 *
 * @param result `{ ok: true, granted: true }` 或 `{ ok: false, error: "..." }`
 */
@CName("legado_permission_callback")
fun permissionCallback(requestId: Long, result: CPointer<ByteVar>) {
    OhosNativeBridge.onPermissionResult(requestId, result.toKString())
}

// ===== 外部启动请求投递 (ArkTS → Kotlin, 同 legado_handle_deep_link 模式) =====

/**
 * 投递外部启动 Want (ArkTS EntryAbility.onCreate/onNewWant 调用)。
 *
 * 与 [handleDeepLink] 的分工: 前者只认 legado:// / yuedu:// 导入链接并弹勾选对话框;
 * 本函数覆盖完整的 Want → [io.legado.app.ui.root.LaunchRequest] 映射 (文件关联 / 通知
 * route / 处理文本 / 其他 scheme deep link), 对齐 app 端 `Intent.toLaunchRequest`。
 *
 * @param uri Want.uri (UTF-8 C 字符串); 通知点击可传 `route:<AppRoute 序列化串>`
 * @return 1=已识别并投递到 LaunchRequestBus; 0=无法识别 (ArkTS 可自行处理)
 */
@CName("legado_handle_launch_request")
fun handleLaunchRequest(uri: CPointer<ByteVar>): Int {
    val request = OhosLaunchRequests.parse(uri.toKString()) ?: return 0
    return if (OhosLaunchRequests.post(request)) 1 else 0
}

@CName("legado_register_main_ui_fn")
fun registerMainUiFn(dispatch: CPointer<CFunction<(CPointer<ByteVar>, Int) -> Int>>) {
    io.legado.app.OhosMainUi.send = { json, slot ->
        memScoped { dispatch(json.cstr.getPointer(this), slot) != 0 }
    }
}

@CName("legado_main_ui_event")
fun mainUiEvent(event: CPointer<ByteVar>) {
    io.legado.app.OhosMainUi.event(event.toKString())
}
