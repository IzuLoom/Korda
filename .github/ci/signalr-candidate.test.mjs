import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  existsSync, linkSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, renameSync,
  rmSync, symlinkSync, writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { collectCandidate } from './signalr-candidate.mjs';

const version = '0.1.0';
const commit = 'abcde12345'.repeat(4);
const script = fileURLToPath(new URL('./signalr-candidate.mjs', import.meta.url));

/** Build both published families and the metadata and checksum files generated during qualification. */
function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'qualified signalr '));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const run = join(root, 'candidate', 'run.json');
  const target = join(root, 'signalr-release');
  const files = [];
  const artifacts = new Map();
  for (const module of ['signalr', 'signalr-spring']) {
    const base = 'io/github/izuloom/korda/' + module;
    const stem = base + '/' + version + '/' + module + '-' + version;
    const primary = [stem + '.jar', stem + '-sources.jar', stem + '-javadoc.jar', stem + '.pom', stem + '.module'];
    for (const path of [...primary, base + '/maven-metadata.xml']) {
      const data = Buffer.from(path + '\0é');
      if (primary.includes(path)) artifacts.set(path, data);
      for (const algorithm of ['', 'md5', 'sha1', 'sha256', 'sha512']) {
        const bytes = algorithm ? Buffer.from(createHash(algorithm).update(data).digest('hex')) : data;
        const entry = 'repo/' + path + (algorithm ? '.' + algorithm : '');
        const file = join(dirname(run), entry);
        mkdirSync(dirname(file), { recursive: true });
        writeFileSync(file, bytes);
        files.push({ path: entry, bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') });
      }
    }
  }
  const manifest = { schema: 1, korda: commit, version, repository: 'repo', files };
  const seal = () => writeFileSync(run, JSON.stringify(manifest) + '\n');
  seal();
  return { root, run, target, files, manifest, seal, artifacts, collect: () => collectCandidate(run, target, version, commit) };
}

test('the CLI exports only ten approved files and hashes the sorted repository-relative paths', t => {
  const { root, run, target, artifacts } = fixture(t);
  const output = join(root, 'github-output');
  writeFileSync(output, 'prior=preserved\n');
  const result = spawnSync(process.execPath, [script, run, target, version, commit], {
    env: { ...process.env, GITHUB_OUTPUT: output }, encoding: 'utf8',
  });
  assert.equal(result.status, 0, result.stderr);
  const paths = readdirSync(target, { recursive: true, withFileTypes: true })
    .filter(entry => entry.isFile()).map(entry => join(entry.parentPath, entry.name).slice(target.length + 1)).sort();
  assert.deepEqual(paths, [...artifacts.keys()].sort());
  const hashes = {};
  for (const path of paths) {
    const bytes = readFileSync(join(target, path));
    assert.deepEqual(bytes, artifacts.get(path));
    hashes[path] = createHash('sha256').update(bytes).digest('hex');
  }
  const digest = createHash('sha256').update(JSON.stringify(hashes), 'utf8').digest('hex');
  assert.equal(readFileSync(output, 'utf8'), 'prior=preserved\ncandidate_digest=' + digest + '\n');
});

test('requires a stable release from the selected commit and a sealed repository', t => {
  const { run, target, manifest, seal, collect } = fixture(t);
  for (const bad of ['0.1', '01.0.0', '0.1.01', '0.1.0-rc.1', '0.1.0-sr.' + commit, '0.1.0\n', '../0.1.0']) {
    manifest.version = bad;
    seal();
    assert.throws(() => collectCandidate(run, target, bad, commit));
  }
  Object.assign(manifest, { version, korda: commit.toUpperCase() });
  seal();
  assert.throws(() => collectCandidate(run, target, version, manifest.korda));
  for (const change of [{ version: '1.0.0' }, { korda: 'a'.repeat(40) }, { schema: 2 }, { repository: '../repo' }]) {
    Object.assign(manifest, { version, korda: commit, schema: 1, repository: 'repo' }, change);
    seal();
    assert.throws(collect);
  }
  assert.equal(existsSync(target), false);
});

test('rejects missing, duplicated, malformed or foreign manifest rows before creating any output', t => {
  const { run, target, files, manifest, seal, collect } = fixture(t);
  const row = files[0];
  const changed = [
    { bytes: row.bytes + 1 }, { sha256: 'g'.repeat(64) }, { sha256: '0'.repeat(64) },
    { path: '../outside' }, { path: row.path.replace('/signalr/', '/other/') },
    { path: row.path.replace('repo/', 'repo/./') }, { path: resolve(row.path) },
  ].map(change => [{ ...row, ...change }, ...files.slice(1)]);
  for (const invalid of [files.slice(1), [...files, row], [files[1], ...files.slice(1)], ...changed]) {
    manifest.files = invalid;
    seal();
    assert.throws(collect);
  }
  manifest.files = files;
  writeFileSync(run, JSON.stringify(manifest).replace('{"schema":', '{"version":"bad","schema":'));
  assert.throws(collect);
  assert.equal(existsSync(target), false);
});

test('rejects changes on disk including unlisted files and tampered sidecars', t => {
  const { run, target, files, collect } = fixture(t);
  const extra = join(dirname(run), 'repo', 'unlisted.jar');
  writeFileSync(extra, 'unexpected');
  assert.throws(collect);
  rmSync(extra);
  mkdirSync(extra);
  assert.throws(collect);
  rmSync(extra, { recursive: true });
  for (const row of [files[0], files.at(-1)]) {
    const file = join(dirname(run), row.path);
    const bytes = readFileSync(file);
    writeFileSync(file, Buffer.alloc(bytes.length));
    assert.throws(collect);
    rmSync(file);
    assert.throws(collect);
    writeFileSync(file, bytes);
  }
  assert.equal(existsSync(target), false);
});

test('refuses links, noncanonical paths and output inside the sealed repository', t => {
  const { root, run, target, files, collect } = fixture(t);
  for (const path of [run, join(dirname(run), 'repo', 'io'), join(dirname(run), files[0].path)]) {
    const original = join(root, 'original');
    renameSync(path, original);
    symlinkSync(original, path);
    assert.throws(collect);
    rmSync(path);
    renameSync(original, path);
  }
  linkSync(join(dirname(run), files[0].path), join(root, 'hard-link'));
  assert.throws(collect);
  rmSync(join(root, 'hard-link'));
  assert.throws(() => collectCandidate('run.json', target, version, commit));
  assert.throws(() => collectCandidate(dirname(run) + '/./run.json', target, version, commit));
  assert.throws(() => collectCandidate(run, join(dirname(run), 'repo', 'copy'), version, commit));
  const parent = join(root, 'output-link');
  symlinkSync(root, parent);
  assert.throws(() => collectCandidate(run, join(parent, 'signalr-release'), version, commit));
  assert.equal(existsSync(target), false);
});

test('never replaces a directory or emits a digest on failed collection', t => {
  const { root, run, target } = fixture(t);
  mkdirSync(target);
  const output = join(root, 'github-output');
  const result = spawnSync(process.execPath, [script, run, target, version, commit], {
    env: { ...process.env, GITHUB_OUTPUT: output }, encoding: 'utf8',
  });
  assert.notEqual(result.status, 0);
  assert.deepEqual(readdirSync(target), []);
  assert.equal(existsSync(output), false);
});
