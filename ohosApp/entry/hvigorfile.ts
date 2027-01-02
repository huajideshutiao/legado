// entry 模块级 hvigor 构建脚本
import { hapTasks } from '@ohos/hvigor-ohos-plugin';
import type { HvigorNode, HvigorPlugin } from '@ohos/hvigor';

const childProcess: typeof import('child_process') = require('child_process');
const util: typeof import('util') = require('util');
const path: typeof import('path') = require('path');
const execFileAsync = util.promisify(childProcess.execFile);
const projectRoot = path.resolve(__dirname, '..', '..');
const isWindows = process.platform === 'win32';
const gradleWrapper = path.resolve(projectRoot, isWindows ? 'gradlew.bat' : 'gradlew');
const gradleArgs = [
  'stageOhosNativeLibraries',
  '-PenableOhosTarget=true',
  '-PrendererBackend=fusion-renderer',
  '--no-daemon',
  '--console=plain'
];

function legadoNativeLibrariesPlugin(): HvigorPlugin {
  return {
    pluginId: 'legado-native-libraries',
    apply(pluginContext: HvigorNode) {
      pluginContext.registerTask({
        name: 'stageLegadoNativeLibraries',
        run: async () => {
          if (process.env.LEGADO_SKIP_OHOS_NATIVE_STAGE === '1') {
            return;
          }
          // Windows 上 execFile 不能直接执行 .bat, 经 powershell.exe 调用 gradlew.bat;
          // 子构建必须 --no-daemon, 否则常驻 daemon 继承输出管道使 execFileAsync 无法结束。
          const options = {
            cwd: projectRoot,
            env: process.env,
            maxBuffer: 16 * 1024 * 1024
          };
          const { stdout, stderr } = isWindows
            ? await execFileAsync(
                'powershell.exe',
                [
                  '-NoProfile',
                  '-ExecutionPolicy',
                  'Bypass',
                  '-Command',
                  `& '${gradleWrapper}' ${gradleArgs.join(' ')}`
                ],
                { ...options, windowsHide: true }
              )
            : await execFileAsync(gradleWrapper, gradleArgs, options);
          if (stdout) {
            console.log(stdout);
          }
          if (stderr) {
            console.error(stderr);
          }
        },
        postDependencies: ['default@ConfigureCmake', 'default@ProcessResource']
      });
    }
  };
}

export default {
  system: hapTasks,
  plugins: [legadoNativeLibrariesPlugin()]
}
