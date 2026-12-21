import { createHash } from 'node:crypto';
import {
  appendFileSync, closeSync, constants, fstatSync, mkdirSync, openSync, readFileSync, readdirSync,
  realpathSync, rmSync, writeFileSync,
} from 'node:fs';
import { basename, dirname, join, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

const stable = /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/;
const suffixes = ['.jar', '-sources.jar', '-javadoc.jar', '.pom', '.module'];

/** Hash the exact bytes, using UTF-8 for the canonical path-to-digest object. */
function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex');
}

/** Enumerate the two published families separately from the local-only Gradle metadata and checksums. */
function inventory(version) {
  const artifacts = [];
  const staged = new Set();
  for (const module of ['signalr', 'signalr-spring']) {
    const base = 'io/github/izuloom/korda/' + module;
    const stem = base + '/' + version + '/' + module + '-' + version;
    const primary = suffixes.map(suffix => stem + suffix);
    artifacts.push(...primary);
    for (const path of [...primary, base + '/maven-metadata.xml']) {
      for (const suffix of ['', '.md5', '.sha1', '.sha256', '.sha512']) staged.add('repo/' + path + suffix);
    }
  }
  return { artifacts: artifacts.sort(), staged };
}

/** Read through a checked descriptor, rejecting symbolic links and files with additional hard links. */
function readRegularFile(path) {
  if (realpathSync(path) !== path) throw new Error('Noncanonical or linked path: ' + path);
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || stat.nlink !== 1) throw new Error('Expected an independent regular file: ' + path);
    return readFileSync(fd);
  } finally {
    closeSync(fd);
  }
}

/** Check both directions of the repository inventory, including directories and unlisted sidecars. */
function verifyTree(root, directory, remaining) {
  const path = join(root, directory);
  if (realpathSync(path) !== path) throw new Error('Linked repository directory: ' + directory);
  for (const entry of readdirSync(path, { withFileTypes: true })) {
    const name = directory + '/' + entry.name;
    if (entry.isDirectory() && [...remaining].some(file => file.startsWith(name + '/'))) {
      verifyTree(root, name, remaining);
    } else if (!entry.isFile() || !remaining.delete(name)) {
      throw new Error('Unexpected repository entry: ' + name);
    }
  }
}

/** Verify the sealed inventory and retain the bytes read from the checked descriptors for export. */
function verifiedSnapshot(run, version, commit, staged) {
  const raw = readRegularFile(run).toString('utf8');
  const manifest = JSON.parse(raw);
  // RunManifest emits compact JSON. A duplicate object key cannot survive this round trip.
  if (JSON.stringify(manifest) !== raw.trimEnd() || manifest.schema !== 1 || manifest.repository !== 'repo' ||
      manifest.korda !== commit || manifest.version !== version || !Array.isArray(manifest.files)) {
    throw new Error('Expected a sealed SignalR run for the requested version and commit');
  }
  const root = dirname(run);
  const remaining = new Set(staged);
  verifyTree(root, 'repo', remaining);
  if (remaining.size) throw new Error('Missing repository entry: ' + remaining.values().next().value);

  const snapshot = new Map();
  for (const entry of manifest.files) {
    if (!entry || !staged.has(entry.path) || snapshot.has(entry.path) || Object.keys(entry).length !== 3) {
      throw new Error('Unexpected or duplicate SignalR manifest entry');
    }
    const bytes = readRegularFile(join(root, entry.path));
    if (!bytes.length || entry.bytes !== bytes.length || entry.sha256 !== sha256(bytes)) {
      throw new Error('Sealed file size or SHA-256 mismatch: ' + entry.path);
    }
    snapshot.set(entry.path, bytes);
  }
  if (snapshot.size !== staged.size) throw new Error('Incomplete SignalR manifest inventory');
  return snapshot;
}

/** Export the ten approved Maven files into a new directory and return their shared candidate digest. */
export function collectCandidate(run, target, version, commit) {
  if (!stable.test(version) || !/^[0-9a-f]{40}$/.test(commit)) {
    throw new Error('Expected a stable MAJOR.MINOR.PATCH release and a lowercase commit SHA');
  }
  if (run !== resolve(run) || basename(run) !== 'run.json' || target !== resolve(target) ||
      realpathSync(dirname(target)) !== dirname(target) || target.startsWith(dirname(run) + sep)) {
    throw new Error('Expected absolute canonical paths and a destination outside the sealed run');
  }
  const { artifacts, staged } = inventory(version);
  const snapshot = verifiedSnapshot(run, version, commit, staged);
  mkdirSync(target, { mode: 0o700 });
  try {
    const fingerprints = {};
    for (const path of artifacts) {
      const bytes = snapshot.get('repo/' + path);
      const file = join(target, path);
      mkdirSync(dirname(file), { recursive: true });
      writeFileSync(file, bytes, { flag: 'wx' });
      fingerprints[path] = sha256(readRegularFile(file));
      if (fingerprints[path] !== sha256(bytes)) throw new Error('Export changed ' + path);
    }
    return sha256(JSON.stringify(fingerprints));
  } catch (error) {
    rmSync(target, { recursive: true, force: true });
    throw error;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv.length !== 6 || !process.env.GITHUB_OUTPUT) {
    throw new Error('Expected run.json, output directory, version, commit and GITHUB_OUTPUT');
  }
  const digest = collectCandidate(...process.argv.slice(2));
  appendFileSync(process.env.GITHUB_OUTPUT, 'candidate_digest=' + digest + '\n');
}
