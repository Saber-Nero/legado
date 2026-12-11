# 鸿蒙开发与 Mac 环境迁移

本文记录 2026-12-11 在 Apple Silicon Mac 上的实际配置与验证结果，方便换电脑继续开发。
使用 VS Code 编辑，使用 DevEco Studio 提供的 SDK 和 `devecocli` 构建、签名、部署。

新克隆仓库需先在根目录执行以下命令，生成被 Git 忽略的本机配置；已有签名配置时不会覆盖：

```bash
cp -n ohosApp/build-profile.example.json5 ohosApp/build-profile.json5
```

## 当前进度与未解决问题

| 项目 | 验证结果 |
| --- | --- |
| Kotlin/Native 鸿蒙 debug 共享库 | 构建成功，已生成 `.so` 和 API 头文件 |
| HAP 编译、打包、签名 | 成功 |
| Mate 80 Pro 无线调试安装 | 成功；设备系统由用户确认为 HarmonyOS 7 |
| Ability 启动命令 | 成功 |
| 应用界面与数据库 | **尚未正常运行**，启动时原生库加载失败 |

启动日志中的关键错误：

```text
Error relocating .../liblegado_shared.so: sqlite3_db_config: symbol not found
load module default/legado_napi failed
[LegadoCompose] controller creation failed: {}
```

手机实际显示 `Compose controller creation failed: {}`，不能把安装成功或 Ability 启动成功当作运行验证通过。

已定位：

- `data/src/ohosMain/kotlin/io/legado/app/data/OhosDatabaseDriver.kt` 使用 CPF `NativeSQLiteDriver`。
- `sqlite-framework` 的 OHOS CInterop 引用了 `sqlite3_*` 原生函数。
- 已构建的 `liblegado_shared.so` 中包含未解析的 `sqlite3_db_config`、`sqlite3_open_v2`、`sqlite3_prepare16_v2` 等符号。
- 共享库的 `DT_NEEDED` 中没有 SQLite 库；`entry/src/main/cpp/CMakeLists.txt` 当前编译了 QuickJS，但没有提供 SQLite 实现。

下一步应检查 CPF SQLite 驱动要求的原生链接方式，为 OHOS 打包真实且 ABI 匹配的 SQLite 实现。
尚未实施该修复，也尚未选定 SQLite 来源或版本。不要用空函数替代数据库接口，也不要把 Android/Linux 的二进制直接当作 OHOS 库使用。
修复后需重新验证原生库加载、首屏显示、数据库打开和基本读写。

## 本次修复

- `entry/hvigorfile.ts`：Windows 继续经 PowerShell 调用 `gradlew.bat`；macOS/Linux 直接执行 `gradlew`。鸿蒙子构建关闭 iOS 目标。
- `entry/src/main/module.json5`：移除多余的 `GET_TELEPHONY_STATE` 权限声明。该声明曾导致真机安装报 `9568289`；现有代码仅订阅 `callStateChange.state`，SDK 文档明确第三方应用可读取状态，无需此权限。

## 新 Mac 需要准备的环境

以下为本次验证使用的版本，不代表所有组件都必须固定到同一补丁版本。
项目内的 Gradle、AGP 和 CPF 版本以构建配置、`gradle/libs.versions.toml` 为准。

| 组件 | 本次环境 / 要求 |
| --- | --- |
| 主机 | Apple Silicon Mac，16GB 内存 |
| 编辑器 | VS Code，安装 `JetBrains.kotlin-server` 扩展 |
| JDK | Temurin 21；另保留 JDK 17，`build-logic` 指定使用 17 工具链 |
| DevEco Studio | 已安装版本 26.0.0，自带 HarmonyOS API 26 SDK |
| 工程鸿蒙目标 | `targetSdkVersion=6.1.1(24)`；本次使用上述 SDK 构建成功 |
| Node / CLI | Node 24.21.0、`@deveco/deveco-cli` 1.3.0-stable |
| Gradle / AGP | Wrapper 9.6.0 / AGP 9.4.1，不必单独安装 Gradle |
| Android SDK | `platforms;android-37.0`、`platforms;android-36`、`build-tools;37.0.0` |
| Android 原生工具 | NDK `28.2.13676358`、CMake `3.22.1` |
| CPF Kotlin / Compose | `2.2.21-0.5.0-12` / `1.9.2-0.5.0-25` |

鸿蒙构建仍会配置仓库内的 Android 模块，因此也需要 Android SDK 和 NDK。
注意 SDK 37 的实际安装包名是 **`platforms;android-37.0`**，不是 `platforms;android-37`。

在新电脑上安装 JDK、DevEco Studio、Node 后，按本机位置设置环境变量。以下路径仅为示例：

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export DEVECO_SDK_HOME="/Applications/DevEco-Studio.app/Contents/sdk"
export OHOS_SDK_NATIVE="$DEVECO_SDK_HOME/default/openharmony/native"
export PATH="$JAVA_HOME/bin:$DEVECO_SDK_HOME/default/openharmony/toolchains:$PATH"

# 本次在 16GB 开发机上使用 debug 原生库及 4GB Gradle 堆。
export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.jvmargs=-Xmx4g"
export ORG_GRADLE_PROJECT_enableOhosTarget=true
export ORG_GRADLE_PROJECT_enableIosTarget=false
export ORG_GRADLE_PROJECT_ohosBuildType=debug

java -version
/usr/libexec/java_home -V
```

确保 Gradle 能发现 JDK 17 和 21。Homebrew 的 JDK 如未出现在 `java_home -V` 中，需注册到本机 JavaVirtualMachines 目录，或配置 Gradle 的 `org.gradle.java.installations.paths`。
不要直接复制另一台电脑的绝对路径。

安装 CLI 和 Android SDK 组件：

```bash
npm install -g @deveco/deveco-cli@1.3.0-stable
brew install --cask android-commandlinetools
sdkmanager --sdk_root="$ANDROID_HOME" \
  'platforms;android-37.0' 'platforms;android-36' \
  'build-tools;37.0.0' 'ndk;28.2.13676358' 'cmake;3.22.1'
```

按工具提示处理 SDK 许可。在仓库根目录创建本机的 `local.properties`：

```bash
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
```

## 首次构建：准备 CPF 插件补丁

仓库已有 `scripts/patch-cmp-plugin-for-agp9.sh`，用于修复 CPF Compose 插件与 AGP 9 的兼容问题。
生成的补丁 JAR 被 Git 忽略，新电脑需要重新生成。

补丁脚本需要 Gradle 自带的 ASM JAR 和已缓存的 CPF Compose 插件。
全新环境直接跑鸿蒙构建会先报缺补丁，因此需先用独立的小型 Gradle 工程缓存插件。
以下命令在仓库根目录执行：

```bash
CPF_COMPOSE_VERSION="$(sed -nE 's/^composeMultiplatform-ohos *= *"([^"]+)".*/\1/p' gradle/libs.versions.toml)"
BOOTSTRAP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/legado-cpf.XXXXXX")"
printf "rootProject.name = 'legado-cpf-bootstrap'\n" > "$BOOTSTRAP_DIR/settings.gradle"
cat > "$BOOTSTRAP_DIR/build.gradle" <<'EOF'
repositories {
    mavenCentral()
    maven { url = uri('https://maven.eazytec-cloud.com/nexus/repository/maven-public/') }
}
configurations { cpfPlugin }
dependencies {
    cpfPlugin("org.jetbrains.compose:compose-gradle-plugin:${providers.gradleProperty('cpfComposeVersion').get()}") {
        transitive = false
    }
}
tasks.register('cacheCpfPlugin') {
    doLast { configurations.cpfPlugin.files.each { println(it) } }
}
EOF
./gradlew -p "$BOOTSTRAP_DIR" cacheCpfPlugin \
  -PcpfComposeVersion="$CPF_COMPOSE_VERSION" --no-daemon
bash scripts/patch-cmp-plugin-for-agp9.sh
```

随后构建 debug 原生库：

```bash
bash scripts/build-ohos-native.sh --debug -- \
  -PenableIosTarget=false --no-daemon --max-workers=2 \
  '-Dorg.gradle.jvmargs=-Xmx4g'
```

首次会下载 CPF Kotlin/Native、sysroot 和 LLVM，耗时和磁盘占用均较大。后续可复用本机缓存。
需要能访问 Gradle 分发地址、Google/Maven Central、CPF Maven 仓库和 OHPM。

## 无线连接、签名与部署

手机与 Mac 接入可互通的网络，在手机开启无线调试，使用手机**当前显示**的地址和端口。
公司网络中的旧地址、端口不能直接沿用到家里。

```bash
export LEGADO_DEVICE='手机当前IP:调试端口'
hdc tconn "$LEGADO_DEVICE"
devecocli device list --format json

cd ohosApp
devecocli auth login
devecocli signature generate --product default
devecocli run --module entry --device "$LEGADO_DEVICE" --build-mode debug
```

在新 Mac 上重新登录开发者账号并生成调试签名。签名生成器会修改本地 `build-profile.json5`。
如果新签名与手机现有包不一致，安装可能失败；不要直接加 `--uninstall`，卸载会删除应用本地数据，需先确认备份。

本次公司网络环境中，代理曾导致华为认证报 `ERR_TLS_CERT_ALTNAME_INVALID`。
遇到同样错误时，可仅对登录/签名命令临时移除代理变量重试；不要关闭 TLS 证书验证。
普通构建下载依赖是否需要代理，应按家里网络决定。

```bash
env -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY \
    -u http_proxy -u https_proxy -u all_proxy devecocli auth login
```

构建后检查日志和实际首屏，不要只看安装命令返回成功：

```bash
devecocli log --device "$LEGADO_DEVICE" --bundle-name shutiao.reader.debug --from 5m --tail 150
```

## VS Code 配置迁移

本次生成的 `.vscode/settings.json`、`tasks.json`、`ohos.sh` 均被仓库现有规则忽略，**不会随 Git 提交到家里的 Mac**。
其中包含公司 Mac 的 JDK、Node 路径和旧无线地址，不适合原样强制加入版本库。

在家可先使用上面的终端命令复现，再配置 VS Code Task：在 `ohosApp` 目录执行
`devecocli build --modules entry --build-mode debug` 或 `devecocli run`，并给任务传入前述本机环境变量。
如果 shell 启动文件仍把 `JAVA_HOME` 设置成 17，需要为当前开发终端改成 21。
已运行的 hvigor daemon 可能保留旧环境；无构建运行时，可在 `ohosApp` 下执行
`devecocli run --hotreload stop`，再用正确环境启动下一次构建。

## 提交与本地文件边界

本次适合提交的文件：

```text
.gitignore
ohosApp/build-profile.example.json5
ohosApp/README.md
ohosApp/entry/hvigorfile.ts
ohosApp/entry/src/main/module.json5
```

`ohosApp/build-profile.json5` 已改为不受 Git 跟踪的本机文件，由 `.gitignore` 排除。
仓库仅保留无签名的 `build-profile.example.json5` 模板；迁移这项规则时，需要一并提交旧配置的跟踪删除和新模板。
请选择性暂存：

```bash
git add .gitignore ohosApp/build-profile.example.json5 ohosApp/README.md \
  ohosApp/entry/hvigorfile.ts ohosApp/entry/src/main/module.json5
git diff --cached --stat
git diff --cached
```

不提交本机签名配置、证书、私钥、密码、`local.properties`、`.vscode`、截图和原始设备日志。
`.gradle`、`~/.konan`、`oh_modules`、补丁 JAR、生成头文件、`.so` 和 HAP 均为本机依赖或构建产物；新电脑按步骤重新生成即可。
Git 也不会迁移手机里的书架、书籍、书源和阅读记录，如需保留这些内容，应单独使用应用备份机制。

继续排查时的入口：

- 原生链接：`entry/src/main/cpp/CMakeLists.txt`、`../ui/build.gradle.kts`。
- 数据库驱动：`../data/src/ohosMain/kotlin/io/legado/app/data/OhosDatabaseDriver.kt`。
- 宿主初始化：`entry/src/main/ets/entryability/EntryAbility.ets`、`entry/src/main/ets/pages/Index.ets`。
- 原公司 Mac 的详细构建日志、启动日志和截图在被忽略的 `.vscode/` 目录中；关键诊断已摘录到本文，新电脑不依赖这些本地文件。
