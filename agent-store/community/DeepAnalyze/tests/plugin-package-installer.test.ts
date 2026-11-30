import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { zipSync } from 'fflate';
import {
  installPluginZip,
  PLUGIN_UPLOAD_MARKER,
  PluginPackageError,
} from '../src/services/agent/engine/plugin-package-installer.js';

vi.mock('node:fs/promises', async (importOriginal) => {
  const actual = await importOriginal<typeof import('node:fs/promises')>();
  return { ...actual, mkdtemp: vi.fn(actual.mkdtemp) };
});

let root = '';
const saveState = vi.fn();
const restoreState = vi.fn();
const readExisting = vi.fn().mockResolvedValue(undefined);
const reconcile = vi.fn();

function packageZip(files: Record<string, string>): Uint8Array {
  return zipSync(Object.fromEntries(Object.entries(files).map(([path, text]) => [path, new TextEncoder().encode(text)])));
}

function declareOriginalSizeForEveryEntry(zip: Uint8Array, size: number): Uint8Array {
  const patched = zip.slice();
  const bytes = Buffer.from(patched.buffer, patched.byteOffset, patched.byteLength);
  const view = new DataView(patched.buffer, patched.byteOffset, patched.byteLength);
  const centralSignature = 0x02014b50;
  let offset = 0;
  while (offset + 46 <= patched.length) {
    if (view.getUint32(offset, true) !== centralSignature) {
      offset += 1;
      continue;
    }
    view.setUint32(offset + 24, size, true);
    offset += 46 + view.getUint16(offset + 28, true)
      + view.getUint16(offset + 30, true) + view.getUint16(offset + 32, true);
  }
  expect(bytes.includes(Buffer.from([0x50, 0x4b, 0x01, 0x02]))).toBe(true);
  return patched;
}

beforeEach(async () => {
  vi.clearAllMocks();
  root = await mkdtemp(join(tmpdir(), 'da-plugin-install-'));
});

afterEach(async () => {
  await rm(root, { recursive: true, force: true });
});

describe('uploaded plugin package installation', () => {
  it('stages the installation on the plugin volume for atomic renames', async () => {
    await installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'same-volume-plugin' }),
    }), { readExisting, saveState, restoreState, reconcile });

    expect(vi.mocked(mkdtemp)).toHaveBeenCalledWith(join(root, '.da-plugin-upload-'));
    expect(JSON.parse(await readFile(join(root, 'same-volume-plugin/plugin.json'), 'utf8')).name)
      .toBe('same-volume-plugin');
    expect(JSON.parse(await readFile(join(root, 'same-volume-plugin', PLUGIN_UPLOAD_MARKER), 'utf8')))
      .toMatchObject({ schemaVersion: 1, pluginId: 'same-volume-plugin' });
  });

  it('extracts a wrapped package and reconciles the engine', async () => {
    await expect(installPluginZip(root, packageZip({
      'uploaded-plugin/plugin.json': JSON.stringify({ name: 'uploaded-plugin', version: '1.2.0' }),
      'uploaded-plugin/skills/evidence/SKILL.md': '# Evidence',
    }), { readExisting, saveState, restoreState, reconcile })).resolves.toEqual({ pluginId: 'uploaded-plugin', installed: true });

    expect(JSON.parse(await readFile(join(root, 'uploaded-plugin/plugin.json'), 'utf8')).version).toBe('1.2.0');
    expect(await readFile(join(root, 'uploaded-plugin/skills/evidence/SKILL.md'), 'utf8')).toBe('# Evidence');
    expect(saveState).toHaveBeenCalledWith(expect.objectContaining({ enabled: true }));
    expect(reconcile).toHaveBeenCalledTimes(1);
  });

  it('rejects path traversal before writing into the plugin root', async () => {
    await expect(installPluginZip(root, packageZip({
      '../escape/plugin.json': JSON.stringify({ name: 'escape' }),
    }), { readExisting, saveState, restoreState, reconcile })).rejects.toThrow('路径穿越');

    await expect(readFile(join(root, '../escape/plugin.json'), 'utf8')).rejects.toThrow();
    expect(saveState).not.toHaveBeenCalled();
  });

  it('requires plugin.json in the package root or one wrapper directory', async () => {
    await expect(installPluginZip(root, packageZip({ 'README.md': 'not a plugin' }), {
      readExisting, saveState, restoreState, reconcile,
    })).rejects.toThrow('plugin.json');
    expect(saveState).not.toHaveBeenCalled();
  });

  it('preserves the previous installation when saving the new state fails', async () => {
    await mkdir(join(root, 'existing'), { recursive: true });
    await writeFile(join(root, 'existing/plugin.json'), JSON.stringify({ name: 'existing', version: '1.0.0' }));
    await writeFile(join(root, 'existing', PLUGIN_UPLOAD_MARKER), JSON.stringify({
      schemaVersion: 1,
      pluginId: 'existing',
    }));
    saveState.mockRejectedValueOnce(new Error('database unavailable'));

    await expect(installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'existing', version: '2.0.0' }),
    }), { readExisting, saveState, restoreState, reconcile })).rejects.toThrow('database unavailable');

    expect(JSON.parse(await readFile(join(root, 'existing/plugin.json'), 'utf8')).version).toBe('1.0.0');
    expect(reconcile).not.toHaveBeenCalled();
  });

  it('does not let an uploaded ZIP claim ownership of a built-in plugin', async () => {
    await mkdir(join(root, 'built-in'), { recursive: true });
    await writeFile(join(root, 'built-in/plugin.json'), JSON.stringify({ name: 'built-in', version: '1.0.0' }));

    await expect(installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'built-in', version: '2.0.0' }),
    }), { readExisting, saveState, restoreState, reconcile })).rejects.toThrow('不能覆盖内置或目录安装插件');

    expect(JSON.parse(await readFile(join(root, 'built-in/plugin.json'), 'utf8')).version).toBe('1.0.0');
    expect(saveState).not.toHaveBeenCalled();
    expect(reconcile).not.toHaveBeenCalled();
  });

  it('rejects a ZIP symbolic-link entry before extraction', async () => {
    const zip = packageZip({ 'plugin.json': JSON.stringify({ name: 'linked-plugin' }) });
    // Patch the central-directory external attributes to a Unix symlink.
    const centralSignature = Buffer.from([0x50, 0x4b, 0x01, 0x02]);
    const offset = Buffer.from(zip).indexOf(centralSignature);
    expect(offset).toBeGreaterThan(0);
    const view = new DataView(zip.buffer, zip.byteOffset, zip.byteLength);
    view.setUint32(offset + 20, 0xa000, true);
    view.setUint32(offset + 38, 0xa0000000, true);

    await expect(installPluginZip(root, zip, { readExisting, saveState, restoreState, reconcile }))
      .rejects.toThrow('符号链接');
    expect(saveState).not.toHaveBeenCalled();
  });

  it('rejects a declared oversized entry before inflating it', async () => {
    const zip = declareOriginalSizeForEveryEntry(packageZip({
      'plugin.json': JSON.stringify({ name: 'oversized-entry' }),
    }), 16 * 1024 * 1024 + 1);

    await expect(installPluginZip(root, zip, {
      readExisting, saveState, restoreState, reconcile,
    })).rejects.toMatchObject({
      name: 'PluginPackageError', httpStatus: 413, message: '插件单文件不能超过 16MB',
    });
    expect(saveState).not.toHaveBeenCalled();
  });

  it('rejects excessive declared total size before inflating any entry', async () => {
    const files: Record<string, string> = {
      'plugin.json': JSON.stringify({ name: 'oversized-total' }),
    };
    for (let index = 0; index < 8; index += 1) {
      files[`data/${index}.txt`] = '';
    }
    const zip = declareOriginalSizeForEveryEntry(packageZip(files), 16 * 1024 * 1024);

    await expect(installPluginZip(root, zip, {
      readExisting, saveState, restoreState, reconcile,
    })).rejects.toMatchObject({
      name: 'PluginPackageError', httpStatus: 413, message: '插件解压后不能超过 128MB',
    });
    expect(saveState).not.toHaveBeenCalled();
  });

  it('rejects excessive central-directory entry counts before extraction', async () => {
    const files: Record<string, string> = {
      'plugin.json': JSON.stringify({ name: 'too-many-entries' }),
    };
    for (let index = 0; index < 5000; index += 1) {
      files[`empty/${index}.txt`] = '';
    }

    await expect(installPluginZip(root, packageZip(files), {
      readExisting, saveState, restoreState, reconcile,
    })).rejects.toThrow('插件包文件数不能超过 5000');
    expect(saveState).not.toHaveBeenCalled();
  });

  it('preserves enabled state and configuration when updating an uploaded plugin', async () => {
    await mkdir(join(root, 'existing'), { recursive: true });
    await writeFile(join(root, 'existing/plugin.json'), JSON.stringify({ name: 'existing', version: '1.0.0' }));
    await writeFile(join(root, 'existing', PLUGIN_UPLOAD_MARKER), JSON.stringify({
      schemaVersion: 1,
      pluginId: 'existing',
    }));
    readExisting.mockResolvedValueOnce({ enabled: false, config: { key: 'saved' } });

    await installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'existing', version: '2.0.0' }),
    }), { readExisting, saveState, restoreState, reconcile });

    expect(saveState).toHaveBeenCalledWith(expect.objectContaining({
      enabled: false,
      config: { key: 'saved' },
    }));
    expect(JSON.parse(await readFile(join(root, 'existing/plugin.json'), 'utf8')).version).toBe('2.0.0');
  });

  it('removes new package state when initial reconciliation fails', async () => {
    const zip = packageZip({
      'plugin.json': JSON.stringify({ name: 'new-plugin', version: '1.0.0' }),
    });
    reconcile.mockRejectedValueOnce(new Error('reconcile unavailable')).mockResolvedValueOnce(undefined);

    await expect(installPluginZip(root, zip, { readExisting, saveState, restoreState, reconcile }))
      .rejects.toThrow('reconcile unavailable');

    expect(restoreState).toHaveBeenCalledWith('new-plugin');
    expect(reconcile).toHaveBeenCalledTimes(2);
    await expect(readFile(join(root, 'new-plugin/plugin.json'), 'utf8')).rejects.toThrow();

    await expect(installPluginZip(root, zip, { readExisting, saveState, restoreState, reconcile }))
      .resolves.toEqual({ pluginId: 'new-plugin', installed: true });
    expect(JSON.parse(await readFile(join(root, 'new-plugin/plugin.json'), 'utf8')).version).toBe('1.0.0');
  });

  it('restores the previous package when update reconciliation fails', async () => {
    await mkdir(join(root, 'existing'), { recursive: true });
    await writeFile(join(root, 'existing/plugin.json'), JSON.stringify({ name: 'existing', version: '1.0.0' }));
    await writeFile(join(root, 'existing', PLUGIN_UPLOAD_MARKER), JSON.stringify({
      schemaVersion: 1,
      pluginId: 'existing',
    }));
    readExisting.mockResolvedValueOnce({ enabled: false, config: { key: 'saved' } });
    reconcile.mockRejectedValueOnce(new Error('reconcile unavailable')).mockResolvedValueOnce(undefined);

    await expect(installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'existing', version: '2.0.0' }),
    }), { readExisting, saveState, restoreState, reconcile })).rejects.toThrow('reconcile unavailable');

    expect(restoreState).toHaveBeenCalledWith('existing');
    expect(reconcile).toHaveBeenCalledTimes(2);
    expect(JSON.parse(await readFile(join(root, 'existing/plugin.json'), 'utf8')).version).toBe('1.0.0');

    await expect(installPluginZip(root, packageZip({
      'plugin.json': JSON.stringify({ name: 'existing', version: '2.0.0' }),
    }), { readExisting, saveState, restoreState, reconcile })).resolves.toEqual({
      pluginId: 'existing',
      installed: true,
    });
    expect(JSON.parse(await readFile(join(root, 'existing/plugin.json'), 'utf8')).version).toBe('2.0.0');
  });
});
