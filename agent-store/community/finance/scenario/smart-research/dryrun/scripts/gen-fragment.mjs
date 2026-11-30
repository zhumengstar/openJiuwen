#!/usr/bin/env node
/**
 * gen-fragment.mjs — 自动生成 writing 碎片 manifest（fragment-autogen C4）。
 *
 * 用法：
 *   node gen-fragment.mjs --file config.json [--slug xxx] [--force] [--no-check] [--tsc <path>]
 *
 * config.json = {
 *   agentId: string,                       // definition_json 的 agentId（必填）
 *   agentName: string,                     // 智能体中文名（必填）
 *   description?: string,                  // 描述（可空）
 *   slug?: string,                         // 目录名（可选；--slug 参数优先）
 *   defHash?: string,                      // 调用方算好的 definition 哈希（可选，缺省本脚本算 config 哈希）
 *   capabilities?: { traceability?: string[], thought_chain?: boolean, quality_gate?: boolean, rating?: boolean },
 *   template?: { sections?: [{ name: string, desc?: string, skill?: string }] }
 * }
 *
 * 流程：校验 → slug 决定 → token 替换（JSON.stringify 注入）→ 落盘前 tsc 校验
 *       → 写 <slug>/manifest.ts + .gen.json → 残留 token 自检 → 摘要输出。
 * 幂等：defHash + tplHash 均未变且非 --force → 输出 SKIP 退出码 0（供 run 脚本判断是否触发部署）。
 * 失败：生成物移入 _quarantine/<slug>-<ts>/（坏 manifest 永不进 dryrun/<slug>/，不毒化 user 构建）。
 *
 * 退出码：0 = 成功（GENERATED / SKIPPED / UNCHANGED）；1 = 参数或生成失败；2 = tsc 校验失败（已隔离）。
 * 零依赖（Node ≥18），纯函数可本地测。
 */
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DRYRUN_ROOT = path.resolve(__dirname, '..');
const TEMPLATE_PATH = path.join(DRYRUN_ROOT, '_template', 'manifest.template.ts');
const QUARANTINE_DIR = path.join(DRYRUN_ROOT, '_quarantine');
const TMP_DIR = path.join(DRYRUN_ROOT, '.gen-tmp');

const SLUG_RE = /^[a-z][a-z0-9-]{1,38}$/;
const TOKEN_RE = /__[A-Z][A-Z0-9_]*__/;

// ---------- 参数解析 ----------
function parseArgs(argv) {
  const args = { force: false, check: true };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--force') args.force = true;
    else if (a === '--no-check') args.check = false;
    else if (a === '--file') args.file = argv[++i];
    else if (a === '--slug') args.slug = argv[++i];
    else if (a === '--tsc') args.tsc = argv[++i];
    else throw new Error(`未知参数: ${a}`);
  }
  if (!args.file) throw new Error('缺少 --file <config.json>');
  return args;
}

const sha1 = (s) => createHash('sha1').update(s).digest('hex');

function fail(msg, code = 1) {
  console.error(`[gen-fragment] FAIL: ${msg}`);
  process.exit(code);
}

// ---------- slug 决定与冲突处理 ----------
/** 缺省派生：sanitize(agentId) —— 小写化、非法字符（含 _、中文）转 -、合并连续 -、去首尾 -、
 *  非字母开头补 agent- 前缀、截 39 去尾 -。保证派生结果永远匹配 SLUG_RE
 * （与 gen-fragment-run.sh 的 slug 预判同一规则，两处改动必须同步）。 */
function sanitizeSlug(raw) {
  let s = String(raw || '').trim().toLowerCase()
    .replace(/[^a-z0-9-]+/g, '-')
    .replace(/-{2,}/g, '-')
    .replace(/^-+|-+$/g, '');
  if (!/^[a-z]/.test(s)) s = `agent-${s}`;
  s = s.slice(0, 39).replace(/-+$/g, '');
  if (s.length < 2) s = 'agent-x';
  return s;
}

function decideSlug(args, config) {
  // 显式 slug（--slug / def.slug）保持严格校验、fail fast；缺省走 sanitize(agentId) 派生
  const explicit = (args.slug || config.slug || '').trim().toLowerCase();
  let slug;
  if (explicit) {
    if (!SLUG_RE.test(explicit)) {
      fail(`slug 非法（须匹配 ${SLUG_RE}）："${explicit}"`);
    }
    slug = explicit;
  } else {
    slug = sanitizeSlug(config.agentId);
  }
  // 目录已存在且属于别的 agentId → 追加 agentId 哈希 4 位（冲突可预期，Kimi 小项）
  const dir = path.join(DRYRUN_ROOT, slug);
  const genFile = path.join(dir, '.gen.json');
  if (existsSync(genFile)) {
    try {
      const prev = JSON.parse(readFileSync(genFile, 'utf8'));
      if (prev.agentId && prev.agentId !== config.agentId) {
        slug = `${slug}-${sha1(config.agentId).slice(0, 4)}`;
        console.log(`[gen-fragment] slug 冲突（已属 ${prev.agentId}）→ 追加哈希后缀：${slug}`);
      }
    } catch { /* .gen.json 损坏按同 agent 覆盖处理 */ }
  } else if (existsSync(dir)) {
    // 目录存在但非生成物（手工目录/残留）→ 同样避让，防覆盖手写碎片
    slug = `${slug}-${sha1(config.agentId).slice(0, 4)}`;
    console.log(`[gen-fragment] slug 目录已存在且非生成物 → 追加哈希后缀：${slug}`);
  }
  return slug;
}

// ---------- token 注入（D17：JSON.stringify 统一生成字面量） ----------
function renderTemplate(config) {
  const tpl = readFileSync(TEMPLATE_PATH, 'utf8');
  const sections = config.template?.sections ?? [];
  const chapters = sections.map((s, i) => ({ id: `chapter_ch${i + 1}`, label: String(s.name ?? '') }));
  const enableTrace = Array.isArray(config.capabilities?.traceability) && config.capabilities.traceability.length > 0;
  // 思维链并入可解释性：thought_chain 勾选驱动 explainability 页签（框架内置卡接 event_log）
  const enableExplain = config.capabilities?.thought_chain === true;
  // 质检独立页签：quality_gate 勾选驱动 qa 页签（键名 quality_gate 对齐 AgentDefinition @JsonProperty）
  const enableQa = config.capabilities?.quality_gate === true;
  const enableRating = config.capabilities?.rating === true;
  // EDD profile 检测（方案 S0.2②③）：def 技能集含 EDD 章节技能（edd- 开头且含 -chapter-，skills 为字符串数组）
  // → 模板 EDD 分支：renderBody 显式声明共享 CitationReportBody + tskIdTicketFallback 开启（共享 hook 的
  //   TSK_ID 降级提取门控，防非 EDD 场景正文 32 位数字误触发 citations 请求，复核 R4）
  const isEdd = (config.skills ?? []).some((s) => {
    const id = typeof s === 'string' ? s : String(s?.id ?? '');
    return id.startsWith('edd-') && id.includes('-chapter-');
  });

  const out = tpl
    .replaceAll('__AGENT_ID__', JSON.stringify(config.agentId))
    .replaceAll('__AGENT_NAME__', JSON.stringify(config.agentName))
    .replaceAll('__AGENT_DESC__', JSON.stringify(config.description ?? ''))
    .replaceAll('__ENABLE_TRACE__', String(enableTrace))
    .replaceAll('__ENABLE_EXPLAIN__', String(enableExplain))
    .replaceAll('__ENABLE_QA__', String(enableQa))
    .replaceAll('__ENABLE_RATING__', String(enableRating))
    .replaceAll('__IS_EDD__', String(isEdd))
    .replaceAll('__CHAPTERS_JSON__', JSON.stringify(chapters));
  return { out, tplHash: sha1(tpl).slice(0, 12) };
}

// ---------- 落盘前 tsc 校验（D16 防线①） ----------
function resolveTsc(args) {
  if (args.tsc) return args.tsc;
  if (process.env.GEN_TSC) return process.env.GEN_TSC;
  const local = path.join(DRYRUN_ROOT, 'user', 'node_modules', '.bin', 'tsc');
  if (existsSync(local)) return local;
  return 'tsc'; // PATH 兜底（服务器 docker 由 run 脚本经 GEN_TSC 显式指定）
}

function tscCheck(args, tmpFile) {
  const tsc = resolveTsc(args);
  const tmpTsconfig = path.join(DRYRUN_ROOT, `.gen-tsconfig-${process.pid}.json`);
  // extends user/tsconfig.json（paths/baseUrl 相对原文件解析，@/ 可解析）；include 只含待校验文件
  // + user/src/vite-env.d.ts——include 覆盖会丢 vite/client 环境类型声明（import.meta.glob/env、
  // ?raw/?url 模块），宿主既有代码（fragmentRegistry 等）被传递引用时必报 TS2339/TS2307 假阳性
  writeFileSync(tmpTsconfig, JSON.stringify({
    extends: './user/tsconfig.json',
    include: [path.relative(DRYRUN_ROOT, tmpFile), 'user/src/vite-env.d.ts'],
  }, null, 2));
  try {
    execFileSync(tsc, ['--noEmit', '-p', tmpTsconfig], { cwd: DRYRUN_ROOT, stdio: 'pipe' });
    return { ok: true };
  } catch (e) {
    const detail = `${e.stdout?.toString() ?? ''}${e.stderr?.toString() ?? ''}`.trim();
    if (e.code === 'ENOENT') {
      console.warn(`[gen-fragment] WARN: tsc 不可用（${tsc}），跳过校验（降级：残留 token 自检 + deploy 构建拦截）`);
      return { ok: true, skipped: true };
    }
    return { ok: false, detail };
  } finally {
    rmSync(tmpTsconfig, { force: true });
  }
}

// ---------- 主流程 ----------
function main() {
  const args = parseArgs(process.argv);
  const config = JSON.parse(readFileSync(args.file, 'utf8'));

  // 校验必填
  if (!config.agentId || typeof config.agentId !== 'string') fail('config.agentId 必填（string）');
  if (!config.agentName || typeof config.agentName !== 'string') fail('config.agentName 必填（string）');
  const sections = config.template?.sections ?? [];
  if (sections.length === 0) fail('config.template.sections 为空 — writing 碎片必须有章节');

  const slug = decideSlug(args, config);
  const defHash = (config.defHash && String(config.defHash)) || sha1(JSON.stringify(config)).slice(0, 12);
  const dir = path.join(DRYRUN_ROOT, slug);
  const genFile = path.join(dir, '.gen.json');

  // 幂等：哈希未变且非 --force → 跳过
  const { out, tplHash } = renderTemplate(config);
  if (!args.force && existsSync(genFile)) {
    try {
      const prev = JSON.parse(readFileSync(genFile, 'utf8'));
      if (prev.agentId === config.agentId && prev.defHash === defHash && prev.tplHash === tplHash) {
        console.log(`[gen-fragment] SKIPPED: ${slug}（defHash+tplHash 未变）`);
        process.exit(0);
      }
    } catch { /* 损坏则再生成 */ }
  }

  // 残留 token 自检（D16 防线③，先于落盘）
  if (TOKEN_RE.test(out)) {
    fail(`生成内容存在残留 token：${out.match(TOKEN_RE)?.[0]}`);
  }

  // 落盘前 tsc 校验（D16 防线①）：先写临时文件，校验过才移动到 dryrun/<slug>/
  mkdirSync(TMP_DIR, { recursive: true });
  const tmpFile = path.join(TMP_DIR, `manifest-${process.pid}.ts`);
  writeFileSync(tmpFile, out);

  let tscChecked = false;
  if (args.check) {
    const r = tscCheck(args, tmpFile);
    tscChecked = !r.skipped;
    if (!r.ok) {
      // 校验失败 → 隔离 _quarantine/<slug>-<ts>/，不进 dryrun/<slug>/
      const qdir = path.join(QUARANTINE_DIR, `${slug}-${Date.now()}`);
      mkdirSync(qdir, { recursive: true });
      renameSync(tmpFile, path.join(qdir, 'manifest.ts'));
      writeFileSync(path.join(qdir, '.gen-failed'), JSON.stringify({
        agentId: config.agentId, slug, reason: 'tsc-check-failed', at: new Date().toISOString(), detail: r.detail,
      }, null, 2));
      console.error(`[gen-fragment] tsc 校验失败，已隔离：${qdir}\n${r.detail}`);
      process.exit(2);
    }
  }

  // 落盘 <slug>/manifest.ts + .gen.json（D8 覆盖语义：重新发布哈希变化 → 再生成覆盖）
  mkdirSync(dir, { recursive: true });
  renameSync(tmpFile, path.join(dir, 'manifest.ts'));
  writeFileSync(genFile, JSON.stringify({
    agentId: config.agentId, agentName: config.agentName, slug,
    defHash, tplHash, tscChecked, generatedAt: new Date().toISOString(),
  }, null, 2));

  console.log(`[gen-fragment] GENERATED: dryrun/${slug}/manifest.ts（agentId=${config.agentId}，chapters=${sections.length}，tscChecked=${tscChecked}）`);
}

try {
  main();
} catch (e) {
  fail(e.message);
}
