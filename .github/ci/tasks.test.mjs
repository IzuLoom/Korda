import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';
import { test } from 'node:test';

const action = resolve('.github/actions/mxc-tasks/run.ps1');
const windows = process.platform === 'win32';

// Exercise the real parallel PowerShell runner without installing an SDK.
test('standalone tasks clear candidate identity and report all diagnostics and exit codes', t => {
  const cwd = mkdtempSync(join(tmpdir(), 'mxc-runner-'));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const write = (name, data) => writeFileSync(join(cwd, name), data, { mode: 0o755 });
  mkdirSync(join(cwd, '.mvn/wrapper'), { recursive: true });
  write('.mvn/wrapper/maven-wrapper.properties', 'distributionSha256Sum=' + '0'.repeat(64));
  if (windows) {
    write('mvnw.cmd', '@exit /b 0\r\n');
    write('python.cmd', '@node probe.mjs %*\r\n');
  } else {
    write('mvnw', '#!/bin/sh\nexit 0\n');
    write('python3', '#!/bin/sh\nexec node probe.mjs "$@"\n');
  }
  write('probe.mjs', `
    if (process.argv[3] !== 'mxc-foundation') process.exit(10);
    for (const key of ['JAR', 'POM', 'VERSION', 'SHA256']) {
      if (Object.hasOwn(process.env, 'MXC_CANDIDATE_' + key)) process.exit(11);
    }
    console.error('first diagnostic');
    console.error('last diagnostic');
    process.exitCode = Number(process.env.PROBE_STATUS);
  `);
  for (const status of [0, 1, 2]) {
    const env = { ...process.env, RUNNER_TEMP: cwd, PROBE_STATUS: String(status),
      MXC_CANDIDATE_JAR: 'old.jar', MXC_CANDIDATE_SHA256: 'old-digest' };
    const key = Object.keys(env).find(k => k.toUpperCase() === 'PATH');
    env[key] = cwd + delimiter + env[key];
    const result = spawnSync('pwsh', ['-NoProfile', '-File', action, '-Tasks', 'mxc-foundation'],
      { cwd, env, encoding: 'utf8', timeout: 30000 });
    if (result.error) throw result.error;
    const output = result.stdout + result.stderr;
    assert.match(output, /first diagnostic[\s\S]*last diagnostic/, output);
    assert.equal(result.status, status, output);
  }
});
