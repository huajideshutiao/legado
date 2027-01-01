import { appTasks, OhosPluginId, type OhosAppContext } from '@ohos/hvigor-ohos-plugin';
import { hvigor } from '@ohos/hvigor';
import { execSync } from 'child_process';

function gitCommits(): number {
  try {
    return parseInt(execSync('git rev-list --count HEAD').toString().trim(), 10);
  } catch {
    return 0;
  }
}

function pad(n: number): string {
  return n.toString().padStart(2, '0');
}

hvigor.getRootNode().afterNodeEvaluate(node => {
  const context = node.getContext(OhosPluginId.OHOS_APP_PLUGIN) as OhosAppContext;
  const config = context.getAppJsonOpt();
  // 发布包须显式传 -p buildMode=release；不沿用 assembleApp 的默认模式。
  const mode = hvigor.getExtraConfig().get('buildMode');
  config.app.bundleName = mode === 'release' ? 'shutiao.reader.release' : 'shutiao.reader.debug';
  config.app.versionCode = 10000 + gitCommits();
  const now = new Date(Date.now() + 8 * 3600 * 1000);
  config.app.versionName = '3.' + pad(now.getUTCFullYear() % 100) + '.' + pad(now.getUTCMonth() + 1) +
    pad(now.getUTCDate()) + pad(now.getUTCHours());
  context.setAppJsonOpt(config);
});

export default {
  system: appTasks,
  plugins: [],
};
