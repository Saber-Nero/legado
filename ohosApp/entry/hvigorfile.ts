// entry 模块级 hvigor 构建脚本
// 加载 @ohos/hvigor-ohos-plugin 提供的 hapTasks (HAP 打包任务)
import { hapTasks } from '@ohos/hvigor-ohos-plugin';
import type { HvigorNode, HvigorPlugin } from '@ohos/hvigor';

const childProcess: typeof import('child_process') = require('child_process');
const util: typeof import('util') = require('util');
const path: typeof import('path') = require('path');
const execFileAsync = util.promisify(childProcess.execFile);
const projectRoot = path.resolve(__dirname, '..', '..');
const isWindows = process.platform === 'win32';
const gradleWrapper = path.resolve(projectRoot, isWindows ? 'gradlew.bat' : 'gradlew');

function legadoNativeLibrariesPlugin(): HvigorPlugin {
  return {
    pluginId: 'legado-native-libraries',
    apply(pluginContext: HvigorNode) {
      pluginContext.registerTask({
        name: 'stageLegadoNativeLibraries',
        run: async () => {
          // 不再用“产物已存在”跳过: Gradle 的 stageOhosNativeLibraries 是增量 Copy,
          // 源 .so/API 头更新时会自动覆盖; 旧逻辑会让 HAP 一直打包上一次的 .so。
          // Gradle 的 prepareOhosNativeAnnotationAgent 会自动准备并注入 Native agent。
          // Windows 的 .bat 经 PowerShell 启动；macOS/Linux 直接执行 Gradle Wrapper。
          // 子构建必须 --no-daemon：常驻 daemon 会继承输出管道，使 execFileAsync 无法结束。
          const gradleArgs = [
            'stageOhosNativeLibraries',
            '-PenableOhosTarget=true',
            '-PenableIosTarget=false',
            '-PrendererBackend=fusion-renderer',
            '--no-daemon',
            '--console=plain'
          ];
          const command = isWindows ? 'powershell.exe' : gradleWrapper;
          const args = isWindows
            ? [
                '-NoProfile',
                '-ExecutionPolicy',
                'Bypass',
                '-Command',
                `& '${gradleWrapper.replace(/'/g, "''")}' ${gradleArgs.join(' ')}`
              ]
            : gradleArgs;
          const { stdout, stderr } = await execFileAsync(
            command,
            args,
            {
              cwd: projectRoot,
              env: process.env,
              windowsHide: true,
              maxBuffer: 16 * 1024 * 1024
            }
          );
          if (stdout) {
            console.log(stdout);
          }
          if (stderr) {
            console.error(stderr);
          }
        },
        postDependencies: ['default@ConfigureCmake']
      });
    }
  };
}

export default {
  system: hapTasks,
  plugins: [legadoNativeLibrariesPlugin()]
}
