# Legado KMP × 鸿蒙 ArkTS 互操作方案

[鸿蒙端优化跟踪](OPTIMIZATION.md) · 各轮进度、图片缓存参数、真机验收和后续清单。

## 1. 背景与目标

Legado 项目的 KMP 全平台化任务需要让 CPF `ohosArm64` target 复用共享模块中的共享业务代码 (
ChineseUtils / MD5Utils / HTTP / 数据库等)，并由 ArkUI 融合渲染承载 Compose UI。

ArkTS 通过 NAPI 获取 `liblegado_shared.so` 导出的 Compose 控制器和业务 C ABI；`@cpf-kmp-cmp/compose`
再按 backend id 将控制器接入 Fusion Renderer 的 ArkUI RenderNode。

本文档说明完整的桥接方案与各层职责。

## 2. 整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│  ArkTS 层 (ohosApp/entry/src/main/ets)                          │
│  EntryAbility.ets / Index.ets (Compose 渲染宿主)                │
│                                                                  │
│    ↓ import legado from 'liblegado_napi.so'                      │
│    ↓ legado.chineseT2S('简体')                                  │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             │ napi 调用 (node-addon-api)
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  napi 桥接层 (ohosApp/entry/src/main/cpp/legado_napi.cpp)       │
│  把 ArkTS 字符串拷贝为 C 字符串, 调用 dlsym 解析的符号,         │
│  把返回的 C 字符串包装回 napi_value (ArkTS string)              │
│                                                                  │
│    ↓ dlsym("legado_chinese_t2s")                                 │
│    ↓ g_chinese_t2s(input_cstr)                                  │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             │ C ABI 函数调用
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  Kotlin/Native 层 (ui/src/ohosMain/.../napi/)       │
│  LegadoNativeExports.kt                                         │
│                                                                  │
│    @CName("legado_chinese_t2s")                                  │
│    fun chineseT2S(input: CPointer<ByteVar>): CPointer<ByteVar>  │
│      ↓                                                           │
│    ChineseUtils.t2s(input.toKString()).cstr.getPointer(...)     │
└────────────────────────────┬────────────────────────────────────┘
                             │
                             ↓
┌─────────────────────────────────────────────────────────────────┐
│  共享业务层 (foundation/data/core/ui 的 commonMain)                     │
│  ChineseUtils / MD5Utils / Ktor / Room / ...                    │
│  (Android/JVM/iOS/鸿蒙 各端共用同一份实现)                    │
└─────────────────────────────────────────────────────────────────┘
```

## 3. 关键文件清单

### 3.1 Kotlin/Native 导出层 (:ui ohosMain)

- **`ui/src/ohosMain/kotlin/io/legado/app/napi/LegadoNativeExports.kt`**
  - 用 `@CName("legado_xxx")` 注解导出 C ABI 函数
  - 提供工具、书架、章节、书源导入和平台回调等接口，字符串释放约定见第 5 节。

### 3.2 napi 桥接层 (ohosApp/entry/src/main/cpp)

- **`legado_napi.cpp`** - NAPI 模块入口，注册同步和异步方法。
- **`legado_async.h`** - Promise 接口，使用生成的 C 头直接调用 `legado_execute_async` 和 `legado_free_string`。
- **`CMakeLists.txt`** - 链接 `libace_napi.z.so` + `liblegado_shared.so` 编译为 `liblegado_napi.so`
- **`types/liblegado_napi/Index.d.ts`** - ArkTS 侧 TypeScript 类型声明

### 3.3 ArkTS 调用方 (ohosApp/entry/src/main/ets)

- **`pages/Index.ets`** - Compose 渲染宿主入口, 调用 legado.MainArkUIViewController() 接入 shared
  LegadoApp
- **`entryability/EntryAbility.ets`** - UIAbility 入口, onCreate 中调用 `registerOhosProviders()`

### 3.4 ohosMain 配置服务

- **`core/src/ohosMain/.../config/OhosPreferenceProvider.kt`** - 基于沙箱 JSON 文件的 PreferenceProvider
- **`core/src/nativeMain/.../config/NativeAppConfigAccessor.native.kt`** - AppConfigAccessor 实现 (iOS/鸿蒙共用, 委托 PreferenceProvider, 由 OhosProviderRegistry 注册)
- **`ui/src/ohosMain/.../config/OhosProviderRegistry.kt`** - 集中注册入口 `registerOhosProviders()`

## 4. 编译与运行流程

### 4.1 准备鸿蒙原生产物

```bash
# 使用 CPF-KMP-CMP 融合渲染构建 KMP 共享库，并复制 .so 与生成的 API 头到鸿蒙 entry：
./gradlew stageOhosNativeLibraries -PenableOhosTarget=true -PrendererBackend=fusion-renderer

# 可选：显式校验共享库和生成头均存在
./gradlew verifyOhosNativeLibraries -PenableOhosTarget=true -PrendererBackend=fusion-renderer
```

Gradle staging 契约包含：

- `liblegado_shared.so`：`:ui:linkDebugSharedOhosArm64` 的 CPF 融合渲染产物。
- K/N 自动生成的 API 头：供 entry NAPI 直接调用 `MainArkUIViewController` 与 Compose 初始化符号。
- Compose ArkTS/native 运行时：由 `@cpf-kmp-cmp/compose:1.9.2-0.4.0` 提供，不再维护 AntUI XComponent
  桥接库。

### 4.2 编译鸿蒙 HAP

```
1. DevEco Studio 单独打开 ohosApp/（不要打开仓库根目录）
2. Sync Project (hvigor 同步)
3. Build → Build Hap(s)/APP(s) → Build Hap(s)
4. 产物: ohosApp/entry/build/default/outputs/default/entry-default-unsigned.hap
```

`entry/hvigorfile.ts` 已把 `stageOhosNativeLibraries` 接到 CMake 配置前，DevEco Studio 点击构建时会自动调用根
Gradle 构建并准备 KMP 共享库与 API 头，无需预先手工运行 Gradle。CMake 在原生产物构建失败或缺失时会直接失败，不再静默生成
mock 版本。

### 4.3 部署运行

```
1. DevEco Studio 连接鸿蒙模拟器或真机
2. Run → Run 'entry'
3. 应用启动后, EntryAbility.onCreate 调用 legado_register_providers()
4. Index.ets 加载 shared LegadoApp Compose UI, 业务 UI 由共享模块统一渲染
```

## 5. 内存与生命周期约定

### 5.0 应用图标

分层图标 (`AppScope/resources/base/media/app_icon_layered.json` 引用的
`app_icon_background.png` / `app_icon_foreground.png`, 288x288) 由
`scripts/GenerateOhosIcons.kt` 从 `app/src/main/res/drawable/` 的 Android 矢量图渲染,
矢量→SVG 的公共实现在 `scripts/VectorIconCommon.kt` (与 iOS 脚本共用)。

图标资源基本不改: 只有换 launcher 图标或改 `drawable/ic_launcher*.xml` 里的矢量时,
才需要按脚本头部注释的命令手工重跑一次, 重跑后把两张 PNG 一并提交。脚本是备用工具,
没有 Gradle/hvigor 调用点, 不会随构建自动跑。

注: `module.json5` 的 `startWindowIcon` 也指向 `app_icon_foreground.png`, 但启动窗口图
不做分层图那中央 2/3 裁切而是整图显示, 前景层内容只占层空间中央一小块 —— 启动图要改
观感须另出一张内容铺满的图, 不是改脚本缩放。

### 5.1 桌面快捷方式 (静态声明)

`entry/src/main/resources/base/profile/shortcuts_config.json` 三项对应 Android
`app/src/main/java/io/legado/app/api/ShortCuts.kt` 的三项 (最近阅读 / 直接朗读 / 书架);
Android 走 `ShortcutManagerCompat.setDynamicShortcuts` 动态注册, 鸿蒙只支持这份静态配置。

**该文件必须是纯 JSON, 不能写注释**: 资源目录下的 JSON 由 restool 按严格 JSON 解析,
行注释会让 `CompileResource` 直接失败 (Error 11203002)。同样约束适用于
`resources/*/element/string.json` (要备注请用官方支持的 `comment` 字段)。

字段依据: OpenHarmony docs `module-configuration-file.md`「表10 shortcuts标签说明」
(`shortcutId` 不可缺省; `label`/`icon`/`visible`/`wants` 可缺省; icon 官方建议透明图层 450x450px)
与「表11 wants标签说明」(`bundleName`/`moduleName`/`abilityName` 均可缺省)。

- `label` 用 `$string` 资源索引 (schema 的 label pattern: `^[$]string:[0-9a-zA-Z_.]+`),
  文案定义在 `entry/src/main/resources/*/element/string.json`。
- `icon` 复用 AppScope 既有的 `app_icon_foreground` (`$media` 资源跨模块可见); 它是 288x288
  的前景图层, 未达官方推荐的 450x450 (未新增图片资源, 如后续要按规范补齐再换)。
- `bundleName` 缺省: 本工程实际包名由 `ohosApp/hvigorfile.ts` 的 appOpt 在构建期按 buildMode
  覆盖 (debug → `shutiao.reader.debug`, release → `shutiao.reader.release`), 而这份 profile
  里的字符串不参与该覆盖 —— 写死任一变体都会在另一个变体上指向不存在的包 (快捷方式失效)。
  故缺省后由系统按当前应用包名解析。本机 SDK 与官方文档中未查证到 profile 文件里可用的
  包名占位符 (搜 `${application.` 无命中)。**待真机验证**: 缺省 `bundleName` 后桌面快捷方式
  在 debug 与 release 两个包上是否都能拉起。

`wants.parameters` 由系统放进被拉起 Ability 的 `want.parameters` (本机 SDK 的 shortcut
配置 schema 逐字: "parameters: Indicates the parameters for the target ability", 值只允许
string), **不会**变成 `want.uri`。所以 route 值必须是**裸路由名** (与 Android 快捷方式 intent
的 `route` extra、iOS 的 `UIApplicationShortcutItemUserInfo["route"]` 同一形制), 由
`EntryAbility` 的 handleDeepLink 补上 `route:` 前缀投给 `legado.handleLaunchRequest`
(前缀约定见 `ui/src/ohosMain` 的 `OhosLaunchRequests.ROUTE_PREFIX`, 与通知点击同一条链)。

三项语义 (逐项对照原版):

- `lastRead`: 原版 = 打开最近阅读书籍 (`ShortCuts.buildReadBookShortCutInfo` → MainActivity
  路由 extra "last_read" → 共享 NavigateTo 表), 故这里带裸路由名 `last_read`。
- `bookshelf`: 原版 = **不带任何 extra** 拉起主界面 (`buildBookShelfShortCutInfo` 的 intent
  没有任何 extra) —— 故这里**不带 route**, 单纯拉起 EntryAbility 即落在主界面/书架。
  与 iOS 端同款做法 (`iosApp/project.yml` 的 bookshelf 项刻意不带 route)。
- `readAloud`: 原版 = **直接开始朗读** (`ShortCuts` 给 AssociationActivity 塞
  `action=readAloud` → `AssociationActivity.initIntent` → `MediaButtonReceiver.readAloud`
  (appCtx, false))。故这里带裸路由名 `read_aloud` —— 由共享层补出的
  `HeadlessReadAloud.startFromShortcut()` 承接 (分支顺序逐条对照原版 readAloud 那份:
  朗读在跑→暂停继续 / 有声书在跑→暂停继续 / 音频页在→交页面 / 阅读页在→交页面 /
  都没有→从最近阅读的书无头准备正文并起朗读, **不打开阅读页**; 见 LegadoApp 的
  NavigateTo "read_aloud" 分支)。

### 5.2 字符串传递 (ArkTS ↔ Kotlin)

- **ArkTS → C**: napi_get_value_string_utf8 拷贝到 napi 层 buf, 由 napi 层管理生命周期
- **C → Kotlin**: Kotlin 端用 `input.toKString()` 拷贝为 Kotlin String (C 指针仍由 napi 层管理)
- **Kotlin → C**：返回的字符串由 Kotlin 在 `nativeHeap` 上分配。调用方取得所有权，复制完成后调用一次 `legado_free_string`。函数返回后 C++ 才开始复制，因此返回值不能使用函数内的 `memScoped`。
- **同步 C → ArkTS**：`CopyKotlinString` 统一创建 ArkTS 字符串，成功和失败路径均释放 Kotlin 返回的指针。没有解析到释放函数时跳过分配并使用静态兜底值。

### 5.3 字符串接口维护

新增同步字符串接口时，Kotlin 端使用 `allocateCString`，C++ 端使用 `CopyKotlinString`。静态兜底值只传入第三个参数。仅在同步回调期间借用的字符串仍可使用 `memScoped`。

### 5.4 异步调用与错误回传

ArkTS 页面优先使用下表中的 Promise 方法。原同步接口保持原有返回类型和失败兜底，数据库同步调用仅供 Worker 使用。

| 接口 | 成功结果 |
| --- | --- |
| `bookshelfListAsync()` | 书架 JSON 数组字符串 |
| `searchBookAsync(query)` | 书架内搜索结果 JSON 数组字符串 |
| `chapterListAsync(bookUrl)` | 目录 JSON 数组字符串 |
| `loadChapterAsync(bookUrl, chapterIndex)` | 本地正文，书籍、章节或缓存未命中返回空字符串 |
| `importBookSourceAsync(json)` | 有效条目数。空数组或全部条目缺少名称或地址时返回 0 |
| `buildMarkdownViewerHtmlAsync()` | 可直接传给 Web 组件的 HTML |

`Queue` 在 ArkTS 调用线程校验、复制参数。每个请求独立持有输入、结果和 Promise。
`Execute` 在 NAPI 工作线程调用 Kotlin，无需访问 ArkTS 对象。Kotlin 通过 `size` 返回 UTF-8 字节数或导入数量，负值表示返回的是错误码。
`Complete` 回到调用线程完成 Promise，释放工作项和 Kotlin 返回的内存。
每个 NAPI 环境的六个接口共用 FIFO 队列，初始上限为 2 个已提交的工作项和 8 个等待项。满载时在复制输入前拒绝新请求，返回 `E_BUSY`。如用户仍需要结果，可在先前请求完成后重试。该限制不覆盖同步接口、其他 TSFN 通道或其他环境。

取消时将接口返回的原始 Promise 传给 `legado.cancelAsync(task)`。必须继续处理该 Promise 的拒绝。由 then 或 async 包装生成的新 Promise 不能代替原对象。

- 返回 true 表示接受取消，原 Promise 以 `E_CANCELLED` 拒绝。等待项立即移出。已提交项目先尝试 `napi_cancel_async_work`，运行中的只读操作取消对应 Kotlin Job，等到 Complete 才释放工作项、Job 和执行名额。已结束但尚未交付的只读结果可丢弃。
- 返回 false 表示未接受本次取消，可能已结束、已取消、对象不属于本环境，或书源导入已经起跑。写库开始后保留实际执行结果。
- Markdown 页面销毁会取消当前请求。重开页面不复用已取消的任务。对同一页面的重复加载仍复用请求，旧回调不得覆盖新页面缓存。
- `legado_execute_async` 新增第五个参数 handle。只读任务使用 `legado_async_job_create/cancel/release` 管理 StableRef，导入传空指针。重新生成 C 头，配套发布 Kotlin、C++ 和 ArkTS。

捕获 Promise 拒绝时读取 `(e as LegadoBridgeError).code`。Kotlin 只传稳定错误码，避免在 ArkTS 日志暴露书源、查询词或正文。

| 错误码 | 含义 |
| --- | --- |
| `E_ARGUMENT` | 参数数量、类型或范围错误。字符串入参不允许 NUL，章节索引为 0 到 2147483647 的整数 |
| `E_SOURCE_JSON` | 书源数据不能解码为书源数组 |
| `E_MARKDOWN` | 模板或内联资源读取失败，可再次打开重试 |
| `E_KOTLIN` | 其他 Kotlin 执行异常，包括数据库访问失败 |
| `E_BUSY` | 异步队列已满，请求未提交 |
| `E_CANCELLED` | 工作项或 Kotlin 协程被取消 |
| `E_ASYNC` / `E_RESULT` | 异步调度或结果转换失败 |
| `E_METHOD` | C++ 与 Kotlin 的方法名不匹配 |

在 macOS 执行 `stageOhosNativeLibraries` 生成头文件后，从仓库根目录运行 `node ohosApp/tests/async-bridge.cjs`。
该测试用 Node-API 运行实际 C++ 异步桥，模拟 Kotlin 导出，检查并发、参数校验、错误码和返回值释放。真机仍需验证实际数据库、资源读取和 Web 组件生命周期。

### 5.5 文件与前台 WebView

- 文件桥请求仍带 requestId 和 gen。导入用 `copyDocumentTo { uri, destDir, destPath }`，相册用 `saveImageToAlbum { extension, srcPath, size }`，size 为字节数。移除旧的 pickDocumentContent 消息和相册 Base64 数据字段，Kotlin 与 ArkTS 需配套发布。
- 复制类调用在工作线程等待真实回执。正常回执前由 ArkTS 关闭文件，Kotlin 最终清除相册源缓存。通道断开时，导入目标交给 ArkTS 在复制结束后清理。
- 前台 WebView 的页面完成、历史变化和标题事件回传 instanceId、可用的 url 和 canGoBack。同步查询只读快照，脚本和 Cookie 按 requestId 挂起等待，释放只结算对应实例。详见[第四轮验收](OPTIMIZATION.md#第四轮实现与验收)。

### 5.6 系统崩溃现场归档

`reportHostException(kind, detail): boolean` 通过生成的 C 头调用 `legado_report_host_exception`。仅当 Kotlin 写入成功且读回的文本与原文一致时返回 1，NAPI 转为 true。参数缺失、NUL 截断风险、写入或校验失败均不得确认归档。

[系统崩溃桥](entry/src/main/ets/bridge/SystemCrashBridge.ets) 仅在明确收到 true 后清理完整读取且文件标识、大小和时间未变化的系统日志。异常、短读、编码损失或超限时保留原件。详见[第五轮验收](OPTIMIZATION.md#第五轮实现与验收)。

### 5.7 TSFN 与偏好

[线程安全函数队列](entry/src/main/cpp/legado_tsfn.h) 按通道和注册代次隔离。Window、FilePicker、Permission、Pdf 各允许 32 个正 ID 请求等待 JS 回调，开始回调即释放名额。该上限不含 ArkTS 已启动的异步操作，也不限制字节数。窗口普通指令用 0，保持顺序且不占业务名额。亮度用内部标记 -1，只覆盖连续排队的亮度，不跨其他指令合并。

单次投递失败用原正 ID 回传 `ok=false`、`code`、`error`、`requestGen`。队满为 `E_BUSY`，代次失效为 `E_CHANNEL_CLOSED`，参数转换或投递失败为 `E_DISPATCH`，同步回调抛错为 `E_CALLBACK`。ArkTS 异步结果仍由各处理器回送。通道重绑沿用 ID 0 通知。文件清理失败保留补发登记。

`setPreferencesForeground(active: boolean): boolean` 对接 `legado_preferences_foreground`。前台仅合并 [OhosPreferenceProvider](../core/src/ohosMain/kotlin/io/legado/app/help/config/OhosPreferenceProvider.kt) 列出的八个滑动设置。首次修改安排 200 ms 后写最新快照，每次修改立即更新内存并通知。普通键、删除、后台写入以及退后台、窗口或 Ability 销毁时同步保存待写快照。返回 false 表示仍有未保存内容或提供方不可用，失败后可重试。强杀可能丢失尚未写入的滑动值。

### 5.8 列表与启动诊断

同步与异步目录共用三列查询，按 index 升序直接编码 index、title、url，保留 0 和空字符串。书架和搜索仍用 Book 序列化器。三者编码时逐行检查取消，仍返回完整数组。原生输出直接分配 UTF-8 长度加 1 的缓冲并写尾零，异步返回长度不含尾零，调用方仍用 legado_free_string 释放。

调试包的 PERF 记录固定列表类别、行数、查询与编码微秒数及结果字符长度，不记录查询词、标题、网址和正文。STARTUP 记录 Provider 注册各阶段及累计耗时。复测方法及本地数据见[第七轮验收](OPTIMIZATION.md#第七轮验收)。

### 5.9 图片性能诊断

鸿蒙 `ImageBitmapLoader` 在已启用调试日志时记录图片阶段。事件只包含用途标志、目标长边、原始字节数和微秒耗时。阶段值为 `bitmap_hit`、`bitmap_race_hit`、`bytes_failed`、`decoded` 或 `decode_failed`。日志默认不启用，已有日志队列满时仍丢弃诊断事件，不阻塞图片加载。

## 6. 备选方案对比

### 方案 A: Kotlin/Native + napi (当前选用)
- ✓ KMP 共享 commonMain 代码直接复用
- ✓ 不需要重写业务逻辑
- ✗ napi 桥接层有 C++/C 双层模板代码
- ✗ 构建依赖 CPF 版本与 AGP 兼容补丁

### 方案 B: KMP + ArkTS 重写 UI 层
- ✓ 完全用 ArkTS 风格, 不依赖 Compose Multiplatform
- ✗ 需要把 BookshelfViewModel/ReadBookViewModelShared 等 VM 完全重写为 ArkTS
- ✗ 双重维护成本高

### 方案 C: Web 嵌入 (ArkUI WebView 加载 KMP/JS)
- ✓ 跨平台一致性最好
- ✗ 性能差 (WebView 启动开销)
- ✗ ArkTS 与 JS 互操作复杂度等同于 napi

## 7. KP4 阶段记录

- [x] ohosApp 工程基础结构 (AppScope / entry / build-profile / hvigorfile / oh-package)
- [x] ArkTS UI 骨架 (EntryAbility / Index)
- [x] 业务 UI 由 shared LegadoApp 统一渲染, Index.ets 仅作为 Compose 渲染宿主
- [x] Kotlin/Native C ABI 导出函数 (LegadoNativeExports.kt @CName)
- [x] napi 桥接 C++ 骨架 (legado_napi.cpp + CMakeLists.txt + .d.ts)
- [x] ohosMain config provider stub (AppConfigAccessor / PreferenceProvider / 集中注册)
- [x] 本文档 (INTEROP.md)

## 8. 鸿蒙端优化进度

以下按当前实现整理。第 7、10 节保留早期阶段记录，历史验证结果见 [README](README.md)。

- [x] 使用 CPF `ohosArm64` 目标，已有真机启动记录。
- [x] 共享 Compose UI 直接使用 KMP 业务层。NAPI 书架查询走 DAO，无需额外传递 ViewModel。
- [x] Room 已接入。单章缓存按书籍 URL 和章节索引查询，书源导入一次批量写入。
- [x] `registerNativeHttpProvider` 注册网络实现，`EntryAbility` 在初始化前注入沙箱文件和缓存路径。
- [x] `registerNativeBookImageStorage` 和 `registerOhosBookImageLoader` 接入图片存储和封面加载。
- [x] 保留 `legado_config.json`，串行写入，跳过已成功保存的重复值，支持空值删除。迁移到系统 Preferences 仍是可选方案。
- [x] 统一释放 9 个字符串接口返回的原生内存，Markdown 模板读取失败后允许重试。
- [ ] 真机回归长目录单章读取、批量导入、重启后偏好恢复及反复打开 Markdown 页的内存变化。
- [x] 书架、搜索、目录、单章和导入提供异步接口，Markdown 查看器已切换到异步加载。
- [x] 以上六个异步接口通过 Promise 拒绝回传错误，与正常空结果分开处理。
- [x] 异步接口限制执行和排队数量，按原 Promise 取消。系统日志在归档确认后清理。

## 9. 参考链接

- 鸿蒙 napi 开发指南: https://gitee.com/openharmony/docs/blob/master/zh-cn/application-dev/napi/napi-guidelines.md
- Kotlin/Native C ABI 与 @CName: https://kotlinlang.org/docs/native-c-interop.html
- KMP 跨平台架构: https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html
- OpenHarmony arm64 ABI: https://gitee.com/openharmony/docs/blob/master/zh-cn/application-dev/compatibility/abi-spec.md

## 10. KP6 Room KMP 数据库真实化验证

KP6 已完成鸿蒙端 Room KMP + BundledSQLiteDriver 真实数据库接入, 替代 KP4 时期的 mock 兜底。
本节记录落地文件清单与关键验证结论 (对应任务 9 的标注要求)。

### 10.1 已落地的 actual 实现文件 (data/core/ui 的 ohosMain)

| 文件 | 职责 | 真实化状态 |
| --- | --- | --- |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosDatabaseDriver.kt` | `DatabaseDriverProvider` actual: `Room.databaseBuilder<AppDatabase>` + `BundledSQLiteDriver` 构造真实 Room 数据库, dbPath 默认 `{AppFilesDirs.filesDir}/legado.db` (鸿蒙沙盒) | ✅ 真实实现 |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosAppDatabaseProvider.kt` | `AppDatabaseProvider` actual: 委托 `OhosDatabaseDriver.appDatabase` 暴露 `AppDatabase` 单例 | ✅ 真实实现 |
| `data/src/ohosMain/kotlin/io/legado/app/data/OhosAppDbAccessor.kt` | `AppDbAccessor` actual: 转发 14 个 DAO + `registerOhosAppDb(driver)` 便捷注册函数 | ✅ 真实实现 |
| `ui/src/ohosMain/kotlin/io/legado/app/help/config/OhosProviderRegistry.kt` | `registerOhosProviders()` 中 `DatabaseDriverProviders.register` + `registerOhosAppDb` (含 AppDatabaseProviders + AppDbProviders) | ✅ 已注册 |

### 10.2 napi 桥接真实化 (ohosApp)

| 文件 | 真实化状态 |
| --- | --- |
| `ohosApp/entry/src/main/cpp/legado_napi.cpp` | `BookshelfList`/`SearchBook`/`LoadChapter`/`ImportBookSource` 通过 dlsym 调用 `legado_bookshelf_list` 等 @CName 符号; dlsym 失败时返回 `"[]"`/`""`/`0` 兜底 (非 mock, 是 .so 未加载时的容错) |
| `ui/src/ohosMain/kotlin/io/legado/app/napi/LegadoNativeExports.kt` | `legado_bookshelf_list` 等已走 `AppDbProviders.get().bookDao.getBooksByGroup(BookGroup.IdAll)` 真实 DAO 查询, runBlocking 转 suspend |
| `ohosApp/entry/src/main/ets/entryability/EntryAbility.ets` | `onCreate` 调用 `legado.registerOhosProviders()` 完成 provider 注入 |

### 10.3 sqlite-bundled linuxArm64 变体验证结论 (任务 9 核心标注)

任务 9 前提假设 "BundledSQLiteDriver 是 JVM 库, 鸿蒙 linuxArm64 产物无法直接跑"。经查证该假设**不成立**:

- `androidx.sqlite:sqlite-bundled:2.7.0` 是真正的 KMP 跨平台库 (非 JVM 专属),
  其 Gradle metadata (`sqlite-bundled-2.7.0.module`) 显式发布 `linuxArm64ApiElements-published`
  变体, 子模块 `sqlite-bundled-linuxarm64` 内嵌 `linux_arm64` 原生 SQLite 库。
- `BundledSQLiteDriver` 类定义在 commonMain (`androidx.sqlite.driver.bundled`),
  鸿蒙 linuxArm64 target 可直接引用, 编译期 KMP 依赖解析通过。
- 鸿蒙 OpenHarmony arm64 triple `aarch64-linux-ohos` 与 `linuxArm64` ABI 兼容
  (见第 9 节 OpenHarmony arm64 ABI 链接), sqlite-bundled 的 linuxArm64 原生库可在鸿蒙 runtime 加载。

**结论**: 鸿蒙端无需 napi 调 `@ohos.data.relationalStore` 替代方案, BundledSQLiteDriver 直接可用。

### 10.4 运行时验证注意事项与替代方案

虽然编译期已确认 sqlite-bundled linuxArm64 变体可用, 但真机/模拟器运行时仍需验证:

1. **native 库加载**: sqlite-bundled linuxArm64 变体内嵌的 SQLite 原生库 (.so/.klib)
   需在鸿蒙 OpenHarmony aarch64 runtime 正常 dlopen。若加载失败
   (如符号缺失 / glibc 版本差异), `BundledSQLiteDriver` 构造会抛 `UnsatisfiedLinkError`。
2. **ABI 兼容**: OpenHarmony 基于 Linux kernel, 但 bionic/musl libc 差异可能导致
   极少数 POSIX 调用行为不同。首次真机运行需观察 hilog 是否有 sqlite 相关错误。

**替代方案 (万一运行时 native 库加载失败)**: 通过 napi 桥接鸿蒙原生 `@ohos.data.relationalStore`
(关系型数据库 API) 实现 `androidx.sqlite.SQLiteDriver` 接口, 替换 `BundledSQLiteDriver`。
该方案需在 `legado_napi.cpp` 新增 `relationalStore` 相关 napi 方法 (getRdbStore/execSQL/query),
并在 `OhosDatabaseDriver` 中用自定义 `SQLiteDriver` 包装 napi 调用。
当前优先保留 BundledSQLiteDriver 方案 (KMP 一致性最佳), 替代方案仅在真机验证失败后启用。
