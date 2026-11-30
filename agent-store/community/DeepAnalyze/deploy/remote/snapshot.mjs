#!/usr/bin/env node
import { readFileSync, writeFileSync, lstatSync, readdirSync } from 'node:fs';
import { resolve, dirname, basename } from 'node:path';
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { sha256File, validateManifest } from './release.mjs';
const names = ['core.sql','data.tar.gz','redis.tar.gz','hub.sql','hub-data.tar.gz'];
export function validateArchive(path) {
  const list = execFileSync('tar',['-tzf',basename(path)],{cwd:dirname(path),encoding:'utf8'}).split(/\r?\n/).filter(Boolean);
  if (list.some(p=>p.startsWith('/') || p.includes('\\') || /^[A-Za-z]:/.test(p) || p.split('/').includes('..'))) { throw Error('Unsafe archive path'); }
  const detailed = execFileSync('tar',['-tvzf',basename(path)],{cwd:dirname(path),encoding:'utf8'}).split(/\r?\n/).filter(Boolean);
  if (detailed.some(line=>!['-','d'].includes(line[0]))) { throw Error('Archive contains links or special files'); }
}
export function verifySnapshot(dir, profile) {
  const m = JSON.parse(readFileSync(resolve(dir,'snapshot.json'),'utf8'));
  if (m.version !== 1 || m.schemaVersion !== 56 || m.redisPolicy !== 'consistent-stopped-volume' || m.inflight !== 'unknown-reconcile-before-resume') { throw Error('Incompatible snapshot'); }
  validateManifest(m.release);
  const hasHubSql=Boolean(m.files?.['hub.sql']),hasHubVolume=Boolean(m.files?.['hub-data.tar.gz']);
  if(hasHubSql!==hasHubVolume)throw Error('Incomplete Hub snapshot');
  if(profile && (profile==='hub')!==hasHubSql)throw Error('Restore profile must match complete core/Hub snapshot');
  for (const required of ['core.sql','data.tar.gz','redis.tar.gz']) { if (!m.files?.[required]) { throw Error('Incomplete snapshot'); } }
  for (const [name,hash] of Object.entries(m.files)) {
    if (!names.includes(name) || !/^[a-f0-9]{64}$/.test(hash)) { throw Error('Unknown snapshot payload'); }
    const path = resolve(dir,name);
    if (!lstatSync(path).isFile() || lstatSync(path).isSymbolicLink() || sha256File(path) !== hash) { throw Error('Snapshot checksum mismatch: '+name); }
    if (name.endsWith('.tar.gz')) { validateArchive(path); }
  }
  return m;
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [command,dir,releaseFile] = process.argv.slice(2);
  try {
    if (command === 'seal') {
      const release = validateManifest(JSON.parse(readFileSync(releaseFile,'utf8')));
      const files = Object.fromEntries(names.filter(n=>readdirSync(dir).includes(n)).map(n=>[n,sha256File(resolve(dir,n))]));
      writeFileSync(resolve(dir,'snapshot.json'),JSON.stringify({version:1,schemaVersion:56,createdAt:new Date().toISOString(),redisPolicy:'consistent-stopped-volume',inflight:'unknown-reconcile-before-resume',release,files},null,2)+'\n',{mode:0o600});
      verifySnapshot(dir);
    } else if (command === 'verify') { verifySnapshot(dir,releaseFile); }
    else { throw Error('Usage: snapshot.mjs seal DIR RELEASE | verify DIR'); }
  } catch (e) { console.error(e.message); process.exitCode=1; }
}
