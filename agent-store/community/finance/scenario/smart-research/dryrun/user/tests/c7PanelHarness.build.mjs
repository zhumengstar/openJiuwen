// C7-T7.6 面板无头真 DOM 挂具打包脚本（test_c7_panel_headless.py 调用；不进生产构建链）。
//
// 为什么不用纯 CLI：面板→conversationStore→appStore→services/resources→constants/agentUi
// →fragmentRegistry（import.meta.glob 全场景碎片 + pdfjs 重组件）——测试挂具不需要这条
// 呈现链，但模块加载需要 agentUi 的两个导出。用 esbuild 插件把 agentUi 换成最小桩
// （仅 agentWithUi/ROLE_COLOR 形状），从图上剪掉 fragmentRegistry 及全部场景组件，
// 被测面板/store/request 本体仍是真源码零替身。
//
// 用法：node tests/c7PanelHarness.build.mjs <abs-outfile>（cwd=dryrun/user）
import { build } from 'esbuild';

const outfile = process.argv[2];
if (!outfile) { console.error('usage: node c7PanelHarness.build.mjs <abs-outfile>'); process.exit(2); }

const stubAgentUi = {
  name: 'c7-harness-stub-agentui',
  setup(b) {
    b.onResolve({ filter: /\/agentUi$/ }, (a) => ({ path: a.path, namespace: 'c7stub' }));
    b.onLoad({ filter: /.*/, namespace: 'c7stub' }, () => ({
      loader: 'js',
      contents: `
        export const ROLE_COLOR = {};
        export function agentWithUi(dbAgent) { return dbAgent; }
      `,
    }));
  },
};

await build({
  entryPoints: ['tests/c7PanelHarness.tsx'],
  bundle: true,
  format: 'iife',
  platform: 'browser',
  jsx: 'automatic',
  define: { 'process.env.NODE_ENV': '"production"' },
  outfile,
  plugins: [stubAgentUi],
});
console.log('c7-harness bundle built →', outfile);
