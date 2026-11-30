import { cp, mkdir, mkdtemp, rename, rm, lstat, readFile, readdir, writeFile } from 'node:fs/promises';
import { dirname, join, relative, resolve } from 'node:path';
import { strFromU8, unzipSync } from 'fflate';
import { parseFrontmatter } from '../../../utils/frontmatterParser.ts';

export const MAX_PLUGIN_ZIP_BYTES = 32 * 1024 * 1024;
export const MAX_PLUGIN_UNPACKED_BYTES = 128 * 1024 * 1024;
export const PLUGIN_UPLOAD_MARKER = '.da-remote-upload.json';
const MAX_PLUGIN_FILE_BYTES = 16 * 1024 * 1024;
const MAX_PLUGIN_FILE_COUNT = 5000;

export class PluginPackageError extends Error {
  constructor(message: string, readonly httpStatus: 400 | 413 = 400) {
    super(message);
    this.name = 'PluginPackageError';
  }
}

export interface PluginManifest {
  name: string;
  version?: string;
  defaultConfig?: Record<string, unknown>;
}

export interface PluginZipSkill {
  name: string;
  description: string;
  prompt: string;
}

export interface InspectedPluginZip {
  manifest: PluginManifest;
  skills: PluginZipSkill[];
}

function validateManifest(value: unknown): PluginManifest {
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    throw new PluginPackageError('plugin.json 必须是 JSON 对象');
  }
  const manifest = value as Record<string, unknown>;
  if (typeof manifest.name !== 'string' || !/^[a-z0-9][a-z0-9_-]{0,127}$/.test(manifest.name)) {
    throw new PluginPackageError('plugin.json 的 name 只能包含小写字母、数字、下划线或连字符');
  }
  if (manifest.version !== undefined && typeof manifest.version !== 'string') {
    throw new PluginPackageError('plugin.json 的 version 必须是字符串');
  }
  return manifest as unknown as PluginManifest;
}

function readEntries(zip: Uint8Array): Record<string, Uint8Array> {
  let entryCount = 0;
  let declaredBytes = 0;
  try {
    return unzipSync(zip, {
      // fflate reads these values from the central directory before inflating
      // an entry, so oversized packages are rejected before allocation.
      filter: (file) => {
        entryCount += 1;
        if (entryCount > MAX_PLUGIN_FILE_COUNT) {
          throw new PluginPackageError(`插件包文件数不能超过 ${MAX_PLUGIN_FILE_COUNT}`);
        }
        validatePaths([file.name]);
        if (file.originalSize > MAX_PLUGIN_FILE_BYTES) {
          throw new PluginPackageError('插件单文件不能超过 16MB', 413);
        }
        declaredBytes += file.originalSize;
        if (declaredBytes > MAX_PLUGIN_UNPACKED_BYTES) {
          throw new PluginPackageError('插件解压后不能超过 128MB', 413);
        }
        return true;
      },
    });
  } catch (error) {
    if (error instanceof PluginPackageError) { throw error; }
    throw new PluginPackageError('插件包不是有效的 ZIP 文件');
  }
}

function validatePaths(paths: string[]): void {
  for (const path of paths) {
    if (path.includes('\0') || path.includes('\\') || path.startsWith('/') || /^[A-Za-z]:/.test(path)) {
      throw new PluginPackageError('插件包包含不安全的文件路径');
    }
    if (path.split('/').some((part) => part === '..' || part === '.')) {
      throw new PluginPackageError('插件包包含路径穿越，已拒绝安装');
    }
  }
}

function rejectSymlinkEntries(zip: Uint8Array): void {
  const view = new DataView(zip.buffer, zip.byteOffset, zip.byteLength);
  let offset = 0;
  while (offset + 46 <= zip.length) {
    if (view.getUint32(offset, true) !== 0x02014b50) {
      offset += 1;
      continue;
    }
    const attributes = view.getUint32(offset + 38, true);
    if (((attributes >>> 28) & 0xf) === 0xa) {
      throw new PluginPackageError('插件包不能包含符号链接');
    }
    offset += 46 + view.getUint16(offset + 28, true)
      + view.getUint16(offset + 30, true) + view.getUint16(offset + 32, true);
  }
}

function validatePackage(zip: Uint8Array): InspectedPluginZip {
  if (zip.length === 0) { throw new PluginPackageError('插件包不能为空'); }
  if (zip.length > MAX_PLUGIN_ZIP_BYTES) {
    throw new PluginPackageError('插件 ZIP 不能超过 32MB', 413);
  }
  rejectSymlinkEntries(zip);
  const entries = readEntries(zip);
  const paths = Object.keys(entries);
  validatePaths(paths);
  let totalBytes = 0;
  for (const path of paths) {
    const data = entries[path];
    if (data.length > MAX_PLUGIN_FILE_BYTES) {
      throw new PluginPackageError('插件单文件不能超过 16MB', 413);
    }
    totalBytes += data.length;
    if (totalBytes > MAX_PLUGIN_UNPACKED_BYTES) {
      throw new PluginPackageError('插件解压后不能超过 128MB', 413);
    }
  }
  const manifestPaths = paths.filter((path) => path === 'plugin.json' || /^[^/]+\/plugin\.json$/.test(path));
  if (manifestPaths.length !== 1) {
    throw new PluginPackageError('插件包必须包含 plugin.json，或在唯一顶层目录中包含该文件');
  }
  const manifestPath = manifestPaths[0];
  if (manifestPath !== 'plugin.json') {
    const topLevelDirectories = new Set(paths
      .filter((path) => !path.endsWith('/'))
      .map((path) => path.split('/')[0]));
    if (topLevelDirectories.size !== 1 || !topLevelDirectories.has(manifestPath.split('/')[0])) {
      throw new PluginPackageError('插件包必须包含 plugin.json，或在唯一顶层目录中包含该文件');
    }
  }
  const packagePrefix = manifestPath === 'plugin.json' ? '' : manifestPath.slice(0, -'plugin.json'.length);
  const skills: PluginZipSkill[] = [];
  const seenSkillNames = new Set<string>();
  for (const path of paths) {
    if (path.endsWith('/') || !path.startsWith(packagePrefix)) { continue; }
    const relativePath = path.slice(packagePrefix.length);
    const match = relativePath.match(/^skills\/([^/]+)\/SKILL\.md$/);
    if (!match) { continue; }
    const parsed = parseFrontmatter(strFromU8(entries[path]), path);
    const name = typeof parsed.frontmatter.name === 'string'
      ? parsed.frontmatter.name.trim()
      : match[1];
    const description = typeof parsed.frontmatter.description === 'string'
      ? parsed.frontmatter.description.trim()
      : '';
    const prompt = parsed.content.trim();
    if (!name || !prompt) {
      throw new PluginPackageError(`插件技能 ${relativePath} 缺少 name 或提示词内容`);
    }
    if (seenSkillNames.has(name)) {
      throw new PluginPackageError(`插件包含重复的技能名称：${name}`);
    }
    seenSkillNames.add(name);
    skills.push({ name, description, prompt });
  }

  try {
    return { manifest: validateManifest(JSON.parse(strFromU8(entries[manifestPath]))), skills };
  } catch (error) {
    if (error instanceof PluginPackageError) { throw error; }
    throw new PluginPackageError('plugin.json 不是合法的 JSON');
  }
}

export function validatePluginZip(zip: Uint8Array): PluginManifest {
  return validatePackage(zip).manifest;
}

export function inspectPluginZip(zip: Uint8Array): InspectedPluginZip {
  return validatePackage(zip);
}

async function extractPackage(zip: Uint8Array, directory: string): Promise<void> {
  rejectSymlinkEntries(zip);
  const entries = readEntries(zip);
  const paths = Object.keys(entries);
  validatePaths(paths);
  for (const path of paths) {
    if (path.endsWith('/')) { continue; }
    const target = resolve(directory, ...path.split('/'));
    await mkdir(dirname(target), { recursive: true });
    await writeFile(target, entries[path], { flag: 'wx' });
  }
}

async function assertNoSymlinks(directory: string): Promise<void> {
  const entries = await readdir(directory, { withFileTypes: true });
  for (const entry of entries) {
    const path = join(directory, entry.name);
    if ((await lstat(path)).isSymbolicLink()) {
      throw new PluginPackageError('插件包不能包含符号链接');
    }
    if (entry.isDirectory()) { await assertNoSymlinks(path); }
  }
}

export async function isUploadedPluginDirectory(
  directory: string,
  pluginId: string,
): Promise<boolean> {
  try {
    const markerPath = join(directory, PLUGIN_UPLOAD_MARKER);
    const [directoryStat, markerStat, manifestStat] = await Promise.all([
      lstat(directory),
      lstat(markerPath),
      lstat(join(directory, 'plugin.json')),
    ]);
    if (!directoryStat.isDirectory() || directoryStat.isSymbolicLink()
      || !markerStat.isFile() || markerStat.isSymbolicLink()
      || !manifestStat.isFile() || manifestStat.isSymbolicLink()) {
      return false;
    }
    const [marker, manifest] = await Promise.all([
      readFile(markerPath, 'utf8').then(JSON.parse) as Promise<Record<string, unknown>>,
      readFile(join(directory, 'plugin.json'), 'utf8').then(JSON.parse) as Promise<Record<string, unknown>>,
    ]);
    return marker.schemaVersion === 1
      && marker.pluginId === pluginId
      && manifest.name === pluginId;
  } catch {
    return false;
  }
}

export async function installPluginZip(
  pluginRoot: string,
  zip: Uint8Array,
  callbacks: {
    readExisting: (pluginId: string) => Promise<{ enabled: boolean; config: Record<string, unknown> } | undefined>;
    saveState: (plugin: { id: string; name: string; version: string; enabled: boolean; config: Record<string, unknown> }) => Promise<void>;
    restoreState: (pluginId: string) => Promise<void>;
    reconcile: () => Promise<void>;
  },
): Promise<{ pluginId: string; installed: true }> {
  // Parse the untrusted ZIP before inspecting any existing target path.
  const manifest = validatePluginZip(zip);
  const target = join(pluginRoot, manifest.name);
  const path = relative(pluginRoot, target);
  if (!path || path.startsWith('..') || resolve(target) === resolve(pluginRoot)) {
    throw new PluginPackageError('插件安装目录不合法');
  }
  // Windows cannot atomically rename directories across volumes.
  await mkdir(pluginRoot, { recursive: true });
  const staging = await mkdtemp(join(pluginRoot, '.da-plugin-upload-'));
  try {
    const unpacked = join(staging, 'unpacked');
    await mkdir(unpacked);
    await extractPackage(zip, unpacked);
    await assertNoSymlinks(unpacked);
    const hasDirectManifest = await readFile(join(unpacked, 'plugin.json'), 'utf8').then(() => true).catch(() => false);
    let source = unpacked;
    if (!hasDirectManifest) {
      const entries = await readdir(unpacked, { withFileTypes: true });
      if (entries.length !== 1 || !entries[0].isDirectory()) {
        throw new PluginPackageError('插件包必须包含 plugin.json，或在唯一顶层目录中包含该文件');
      }
      source = join(unpacked, entries[0].name);
    }
    // Validate the actual selected package root as well as the ZIP manifest.
    const rawManifest = await readFile(join(source, 'plugin.json'), 'utf8');
    if (JSON.stringify(validateManifest(JSON.parse(rawManifest))) !== JSON.stringify(manifest)) {
      throw new PluginPackageError('插件包包含不一致的 plugin.json');
    }
    const existing = await callbacks.readExisting(manifest.name);
    const incoming = join(staging, 'plugin');
    await cp(source, incoming, { recursive: true, errorOnExist: true });
    await writeFile(join(incoming, PLUGIN_UPLOAD_MARKER), `${JSON.stringify({
      schemaVersion: 1,
      pluginId: manifest.name,
    })}\n`, 'utf8');
    const targetStat = await lstat(target).catch(() => null);
    if (targetStat) {
      if (targetStat.isSymbolicLink()) {
        throw new PluginPackageError('目标插件目录是符号链接，已拒绝安装');
      }
      if (!await isUploadedPluginDirectory(target, manifest.name)) {
        throw new PluginPackageError('不能覆盖内置或目录安装插件，仅允许更新已上传插件');
      }
    }
    const previous = join(staging, 'previous');
    let movedPrevious = false;
    let stateSaved = false;
    let reconcileAttempted = false;
    await rename(target, previous).then(() => { movedPrevious = true; }).catch((error: NodeJS.ErrnoException) => {
      if (error.code !== 'ENOENT') { throw error; }
    });
    try {
      await rename(incoming, target);
      await callbacks.saveState({
        id: manifest.name,
        name: manifest.name,
        version: manifest.version ?? '0.0.1',
        enabled: existing?.enabled ?? true,
        config: existing?.config ?? manifest.defaultConfig ?? {},
      });
      stateSaved = true;
      reconcileAttempted = true;
      await callbacks.reconcile();
      if (movedPrevious) { await rm(previous, { recursive: true, force: true }); }
    } catch (error) {
      try {
        if (stateSaved) { await callbacks.restoreState(manifest.name); }
      } finally {
        await rm(target, { recursive: true, force: true });
        if (movedPrevious) { await rename(previous, target); }
        if (reconcileAttempted) {
          // The first reconcile may have taken effect before its response was
          // lost. Reconcile the restored state without masking the original error.
          await callbacks.reconcile().catch(() => undefined);
        }
      }
      throw error;
    }
    return { pluginId: manifest.name, installed: true };
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
}
