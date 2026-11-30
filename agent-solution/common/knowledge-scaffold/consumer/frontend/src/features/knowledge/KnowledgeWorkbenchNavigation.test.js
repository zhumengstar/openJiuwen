// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { JSDOM } from 'jsdom';

const appShellSource = readFileSync(
  new URL('../../app/AppShell.jsx', import.meta.url),
  'utf8',
);
const evidencePanelSource = readFileSync(
  new URL('../chat/components/EvidencePanel.jsx', import.meta.url),
  'utf8',
);
const browserSource = readFileSync(
  new URL('./hooks/useKbBrowser.js', import.meta.url),
  'utf8',
);
const knowledgeCss = readFileSync(
  new URL('./knowledge.css', import.meta.url),
  'utf8',
);
const workbenchSource = readFileSync(
  new URL('./KnowledgeWorkbench.jsx', import.meta.url),
  'utf8',
);

test('primary navigation keeps the workbench entry without rendering a nested knowledge tree', () => {
  assert.match(
    appShellSource,
    /navBtn\('kb', PackageOpen, '知识包工作台', 'nav-kb'\)/,
  );
  assert.doesNotMatch(appShellSource, /KbSidebarTree/);
});

test('the workbench owns package switching and package-list feedback', () => {
  assert.match(
    workbenchSource,
    /<label\s+className="kb-tb-package"\s*>\s*切换知识包/,
  );
  assert.match(workbenchSource, /value=\{pkgId \|\| ''\}/);
  assert.match(
    workbenchSource,
    /onChange=\{\(event\) => selectPkg\(event.target.value\)\}/,
  );
  assert.match(workbenchSource, /packages\.map\(\(candidate\) =>/);
  assert.match(workbenchSource, /正在加载知识包…/);
  assert.match(workbenchSource, /知识包加载失败/);
  assert.match(workbenchSource, /暂无知识包/);
  assert.match(workbenchSource, /onClick=\{\(\) => retryPackages\(\)\}/);
});

test('the empty package state is centered in the available workbench canvas', () => {
  assert.match(workbenchSource, /className="kbx kb-empty-shell"/);
  const dom = new JSDOM(
    `<style>${knowledgeCss}</style><div class="mwr"><div class="kbx kb-empty-shell"></div></div>`,
  );
  const emptyShell = dom.window.document.querySelector('.kb-empty-shell');
  const style = dom.window.getComputedStyle(emptyShell);

  assert.equal(style.display, 'grid');
  assert.equal(style.placeItems, 'center');
  dom.window.close();
});

test('package changes clear stale content and directory failures remain recoverable in the workbench', () => {
  assert.match(
    browserSource,
    /setTree\(\[\]\);[\s\S]*setSel\(\{ dir: 'objects', file: null \}\);/,
  );
  assert.match(workbenchSource, /title="目录加载失败"/);
  assert.match(workbenchSource, /onClick=\{retryTree\}/);
  assert.match(
    workbenchSource,
    /if \(!treeContainsPath\(tree, focusRequest\.path\)\)\s*\{\s*return;\s*\}/,
  );
  assert.match(
    workbenchSource,
    /if \(sel\.file \|\| focusPending \|\| !entries\.length\)/,
  );
  assert.match(
    browserSource,
    /setSel\(selectionForSourcePath\(sourceTarget\?\.path\)\)/,
  );
  assert.match(
    browserSource,
    /!\(pkg\.versions \|\| \[\]\)\.includes\(versionOverride\)[\s\S]*setVersionOverride\(null\);[\s\S]*setSel\(\{ dir: 'objects', file: null \}\);/,
  );
  assert.doesNotMatch(workbenchSource, /className="col2" style=/);
  assert.match(
    knowledgeCss,
    /@media \(max-width: 900px\)[\s\S]*\.mwr \.kbx \.col2 \{ width: 100%;/,
  );
});

test('evidence source navigation keeps its displayed path and source version', () => {
  assert.match(
    evidencePanelSource,
    /ontologyVersion:[\s\S]*record\?\.ontology_version[\s\S]*path: sourcePath/,
  );
  assert.match(
    appShellSource,
    /kb\.selectPkg\(detail\.ontologyId, \{[\s\S]*ontologyVersion: detail\.ontologyVersion \|\| ''[\s\S]*path: detail\.path/,
  );
  assert.match(
    workbenchSource,
    /if \(sel\.file === focusRequest\.path\)[\s\S]*consumedFocusTokenRef\.current = focusToken/,
  );
});

// Guards the workbench pieces that a conflicted rebase once dropped silently;
// the unit tests never render the workbench, so only source checks see them.
test('the workbench keeps the overview tab, the management menu and linked tab panels', () => {
  assert.match(workbenchSource, /import KnowledgeOverview from '\.\/KnowledgeOverview'/);
  assert.match(workbenchSource, /const KB_TABS = \[\s*\{ id: 'overview', label: '概览' \}/);
  assert.match(workbenchSource, /useState\('overview'\)/);
  assert.match(workbenchSource, /<ScopeTabs\s[^>]*idPrefix=\{tabId\}/);
  assert.match(workbenchSource, /<ScopeTabPanels[^>]*idPrefix=\{tabId\}/);
  assert.match(
    workbenchSource,
    /<details className="kb-management"[\s\S]*<summary>管理知识包<\/summary>[\s\S]*'一键扫描'[\s\S]*<\/details>/,
  );
});

test('knowledge Markdown uses the shared document helpers and in-package link navigation', () => {
  assert.match(
    workbenchSource,
    /import \{ stripFrontmatter, resolveKnowledgeLink, isViewableKnowledgeFile \} from '\.\/lib\/knowledgeDocument'/,
  );
  assert.doesNotMatch(workbenchSource, /function stripFrontmatter/);
  assert.match(workbenchSource, /<Markdown onInternalLink=\{\(href\) => \{[\s\S]*resolveKnowledgeLink\(href, sel\.file\)/);
});

test('the workbench graph is the static graph and takes no chat trace', () => {
  assert.match(workbenchSource, /<OntologyGraphPanel\s+ontologyId=\{pkgId\}\s+version=\{viewVersion\}\s*\/>/);
  assert.doesNotMatch(workbenchSource, /traceInput|traceMessages|onOpenSource/);
});
