import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkTasks, plannedSignalrScopes, plannedSignalrTasks, scopes, select } from './title.mjs';

const workflow = readFileSync('.github/workflows/ci.yml', 'utf8');
const product = readFileSync('.github/workflows/mxc.yml', 'utf8');
const run = (name, catalog = scopes) => select('[' + name + '] Example change', catalog);
const hosts = selection => [selection.linux, ...selection.other].filter(host => host.tasks);

test('the title selects work and the summary remains inert', () => {
  const control = {
    ci: true, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
    srCore: false, srSpring: false, srLab: false,
    linux: { tasks: '' }, other: [], mxc: false,
  };
  assert.deepEqual(run('ci'), control);
  assert.deepEqual(run('mxc-ci'), control);
  assert.deepEqual(select('[ci] Fix [all] logic $(exit 1) "quoted"'), control);
  assert.deepEqual(run('doc'), { ...control, ci: false, doc: true });
  assert.deepEqual(run('build'), { ...control, ci: false, build: true });
  assert.deepEqual(run('release'), { ...control, ci: false, rehearsal: true });
  assert.deepEqual(run('mxc-release'), run('release'));
  assert.doesNotMatch(workflow, /github\.base_ref|github\.head_ref|pull_request\.(base|body|labels)|^  push:/m);
});

test('reject malformed and unknown scopes before starting any selected work', () => {
  for (const title of ['', 'Fix [mxc]', '[unknown] Fix', '[ci][bad] Fix', '[mxc-ALL] Fix',
    '[constructor] Fix', '[ci] [mxc] Fix', '[ci]', '[ci]  ', '[ci]Fix', '[ci] x\n[all] y',
    '[mxc,ci] Fix', '[mxc-perf] [unknown] Summary', '[mxc-main] Fix',
    '[signalr-ALL] Fix', '[signalr-core] Fix', '[signalr_lab] Fix', '[signalr] [ci] Fix']) {
    assert.throws(() => select(title), Error, title);
  }
});

test('each scope selects work and the catalog stores only module Gradle task names', () => {
  const flags = [
    'ci', 'doc', 'build', 'rehearsal',
    'performanceLinux', 'performanceMacOS', 'performanceWindows',
    'srCore', 'srSpring', 'srLab',
  ];
  const groups = ['allHosts', 'linux', 'macWindows'];
  for (const [name, scope] of Object.entries(scopes)) {
    assert.match(name, /^[a-z][a-z0-9-]*$/);
    if (Array.isArray(scope)) {
      assert.ok(scope.length);
      for (const entry of scope) {
        assert.ok(Object.hasOwn(scopes, entry) && !Array.isArray(scopes[entry]), name + ' references ' + entry);
      }
    } else {
      for (const [key, spec] of Object.entries(scope)) {
        if (flags.includes(key)) assert.equal(spec, true);
        else {
          assert.ok(groups.includes(key), key);
          assert.ok(Array.isArray(spec) && spec.length > 0);
          for (const task of spec) assert.match(task, /^[a-zA-Z]+$/);
        }
      }
    }
    const selected = run(name);
    assert.ok([...flags, 'mxc'].some(flag => selected[flag]), name);
    assert.equal(selected.rehearsal, ['release', 'mxc-release', 'mxc-all', 'all'].includes(name));
    assert.equal(selected.performanceMacOS, ['mxc-perf-macos', 'mxc-perf', 'mxc-all', 'all'].includes(name));
  }
});

test('the selected suites run once and in catalog order regardless of title order', () => {
  const combined = select('[mxc-tests][mxc-package][mxc-aot] Test the SDK');
  assert.deepEqual(combined, select('[mxc-aot][mxc-package][mxc-tests][mxc-tests] Test the SDK'));
  assert.equal(combined.rehearsal, false);
  for (const host of hosts(combined)) {
    const tasks = host.tasks.split(' ');
    assert.equal(tasks.length, new Set(tasks).size);
  }
  const active = Object.keys(plannedSignalrScopes).filter(name => Object.hasOwn(scopes, name));
  const union = active.map(name => '[' + name + ']').join('');
  assert.deepEqual(run('all'), select('[doc][mxc-all]' + union + ' Full checks'));
  assert.deepEqual(run('mxc-all'), select('[mxc-native][mxc-all][mxc-perf] Full SDK'));
});

test('full qualification includes product and performance jobs on all three hosts', () => {
  const full = run('mxc-all');
  assert.ok(full.ci && full.build && full.rehearsal && full.mxc);
  assert.deepEqual(hosts(full).map(host => [host.runner, host.tasks]), [
    ['ubuntu-26.04', ':mxc:checkHost'], ['macos-15', ':mxc:checkHost'], ['windows-2025', ':mxc:checkHost'],
  ]);
  assert.ok(full.performanceLinux && full.performanceMacOS && full.performanceWindows);
  assert.ok(hosts(run('mxc-native')).every(host => !host.nativeImage));
  assert.deepEqual(hosts(run('mxc-aot')).map(host => host.tasks), [
    ':mxc:checkAot', ':mxc:checkPackage', ':mxc:checkPackage',
  ]);
});

test('performance scopes select only the requested operating systems', () => {
  const onlyPerformance = {
    ci: false, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
    srCore: false, srSpring: false, srLab: false,
    linux: { tasks: '' }, other: [], mxc: true,
  };
  assert.deepEqual(run('mxc-perf-linux'), { ...onlyPerformance, performanceLinux: true });
  assert.deepEqual(run('mxc-perf-macos'), { ...onlyPerformance, performanceMacOS: true });
  assert.deepEqual(run('mxc-perf-windows'), { ...onlyPerformance, performanceWindows: true });
  assert.deepEqual(run('mxc-perf'), {
    ...onlyPerformance, performanceLinux: true, performanceMacOS: true, performanceWindows: true,
  });
  assert.deepEqual(select('[ci][build][mxc-perf-macos] Check macOS performance'), {
    ...run('mxc-perf-macos'), ci: true, build: true,
  });
  assert.deepEqual(select('[ci][mxc-perf-windows] Check Windows performance'), {
    ...run('mxc-perf-windows'), ci: true,
  });
  assert.deepEqual(run('mxc-perf'), select('[mxc-perf-windows][mxc-perf-linux][mxc-perf-macos] Measure all hosts'));
});

test('review and merge runs share scope selection and use their event commits', () => {
  assert.match(workflow, /types: \[opened, synchronize, reopened, edited, closed\]/);
  assert.match(workflow, /github.event.action == 'closed' && github.event.pull_request.merged/);
  assert.match(workflow, /github.event.pull_request.state == 'open'/);
  assert.match(workflow, /cancel-in-progress: .*github.event.action != 'edited' \|\| github.event.changes.title != null \|\| github.event.changes.base != null/);
  assert.match(workflow, /github.event.pull_request.state == 'closed'\)/);
  assert.match(workflow, /github.run_id \|\| github.event.pull_request.number/);
  assert.match(workflow, /PR_TITLE: .*github.event.pull_request.title/);
  const revision = /ref: \$\{\{ github.event.pull_request.merged && github.event.pull_request.merge_commit_sha \|\| github.sha \}\}/;
  assert.match(workflow, revision);
  assert.match(product, revision);
});

test('performance can reuse the Linux candidate without depending on other hosts', () => {
  const performance = product.split('\n  performance-linux:\n')[1].split('\n  performance-macos:\n')[0];
  assert.match(performance, /fromJSON\(inputs.selected\).performanceLinux/);
  assert.match(performance, /needs: linux/);
  assert.match(performance, /needs.linux.result == 'success' \|\| needs.linux.result == 'skipped'/);
  assert.match(performance, /name: mxc-performance-candidate/);
  assert.match(performance, /:mxc:performanceTest /);
  assert.match(performance, /-PcandidateRepo=/);
});

test('macOS performance runs independently on Apple silicon and requires Seatbelt measurements', () => {
  const performance = product.split('\n  performance-macos:\n')[1].split('\n  performance-windows:\n')[0];
  assert.match(performance, /if: fromJSON\(inputs.selected\).performanceMacOS/);
  assert.match(performance, /runs-on: macos-15/);
  assert.match(performance, /- \*checkout/);
  assert.match(performance, /native-image: 'true'/);
  assert.match(performance, /gradle\.mjs --no-daemon :mxc:performanceTest$/m);
  assert.match(performance, /jq -e .*\.backend == "seatbelt".*\.host\.runtimeId == "macos-aarch64".*\.status == "measured"/);
  assert.match(performance, /GITHUB_STEP_SUMMARY/);
  assert.match(performance, /path: modules\/mxc\/build\/reports\/performance\/seatbelt\//);
  assert.doesNotMatch(performance, /needs:|performanceLinux|performanceWindows|download-artifact|sudo/);
});

test('Windows performance runs independently with Native Image and retains its report', () => {
  const performance = product.split('\n  performance-windows:\n')[1];
  assert.match(performance, /if: fromJSON\(inputs.selected\).performanceWindows/);
  assert.match(performance, /runs-on: windows-2025/);
  assert.match(performance, /- \*checkout/);
  assert.match(performance, /native-image: 'true'/);
  assert.match(performance, /gradle\.mjs --no-daemon :mxc:performanceTest /);
  assert.match(performance, /backend-unavailable/);
  assert.match(performance, /GITHUB_STEP_SUMMARY/);
  assert.match(performance, /path: modules\/mxc\/build\/reports\/performance\/windows-x86_64\//);
  assert.doesNotMatch(performance, /needs:|performanceLinux|download-artifact/);
});

test('the required check reports its exact name even on description edits', () => {
  const gate = workflow.split('\n  verification:\n')[1];
  assert.match(gate, /^    name: CI \/ Verification$/m);
  assert.match(gate, /if: always\(\) && .*github.event.pull_request.state == 'open'/);
  assert.match(workflow, /if: github.event.action == 'edited' && !github.event.changes.title && !github.event.changes.base/);
  assert.match(workflow, /name: Validate scopes for \$\{\{ github.sha \}\}/);
  assert.match(workflow, /security:\n    needs: title\n    if: needs.title.outputs.verified == ''/);
  assert.match(gate, /if: needs.title.result == 'success' && needs.title.outputs.verified != ''/);
  assert.match(gate, /if: needs.title.result != 'success' \|\| needs.title.outputs.verified == ''/);
  assert.match(gate, /needs: \[title, ci, build, doc, mxc, signalr, rehearsal, security\]/);
  assert.match(gate, /needs.title.result == 'success' && needs.security.result == 'success'/);
  for (const group of ['ci', 'build', 'doc', 'mxc', 'rehearsal']) {
    const result = 'needs.' + group + ".result == (fromJSON(needs.title.outputs.selected)." + group +
      " && 'success' || 'skipped')";
    assert.ok(gate.includes(result));
    assert.ok(workflow.includes("if: needs.title.outputs.verified == '' && fromJSON(needs.title.outputs.selected)." + group + '\n'));
  }
  assert.match(gate, /needs\.signalr\.result == \(\(fromJSON\(needs\.title\.outputs\.selected\)\.srCore \|\|\s*fromJSON\(needs\.title\.outputs\.selected\)\.srSpring \|\|\s*fromJSON\(needs\.title\.outputs\.selected\)\.srLab\) && 'success' \|\| 'skipped'\)/);
  assert.doesNotMatch(gate, /github\.token|gh api|run_attempt|python/);
});

test('SignalR scopes select independent flags, unions, duplicates, reversed order and mixed MXC titles without host contamination', () => {
  const plannedCatalog = {
    ...scopes,
    ...plannedSignalrScopes,
    all: [...new Set([...scopes.all, 'signalr-all'])],
  };
  const base = {
    ci: false, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
    srCore: false, srSpring: false, srLab: false,
    linux: { tasks: '' }, other: [], mxc: false,
  };
  assert.deepEqual(run('signalr', plannedCatalog), { ...base, srCore: true });
  assert.deepEqual(run('signalr-spring', plannedCatalog), { ...base, srCore: true, srSpring: true });
  assert.deepEqual(run('signalr-lab', plannedCatalog), { ...base, srLab: true });
  assert.deepEqual(run('signalr-all', plannedCatalog), { ...base, srCore: true, srSpring: true, srLab: true });
  assert.deepEqual(select('[ci][build][signalr-all] Wire SignalR CI', plannedCatalog), {
    ...base, ci: true, build: true, srCore: true, srSpring: true, srLab: true,
  });
  assert.deepEqual(
    select('[signalr-lab][signalr][signalr-lab] Reversed and repeated', plannedCatalog),
    select('[signalr][signalr-lab] Ordered', plannedCatalog),
  );
  assert.deepEqual(
    select('[signalr-all][build][ci] Reversed aggregate', plannedCatalog),
    select('[ci][build][signalr-all] Ordered aggregate', plannedCatalog),
  );
  assert.deepEqual(run('all', plannedCatalog), select('[doc][mxc-all][signalr-all] Full union', plannedCatalog));

  for (const name of ['signalr', 'signalr-spring', 'signalr-lab', 'signalr-all']) {
    const selected = run(name, plannedCatalog);
    assert.equal(selected.mxc, false, name + ' must not trigger MXC');
    assert.equal(hosts(selected).length, 0, name + ' must not select MXC host tasks');
  }
  for (const name of ['mxc', 'mxc-native', 'mxc-tests', 'mxc-aot', 'mxc-package', 'mxc-doc', 'mxc-perf', 'mxc-all']) {
    const selected = run(name, plannedCatalog);
    assert.equal(selected.srCore, false, name);
    assert.equal(selected.srSpring, false, name);
    assert.equal(selected.srLab, false, name);
  }
  const mixed = select('[mxc-tests][signalr-spring] Mixed MXC and SignalR change', plannedCatalog);
  assert.deepEqual(hosts(mixed), hosts(run('mxc-tests')));
  assert.equal(mixed.mxc, true);
  assert.equal(mixed.srCore, true);
  assert.equal(mixed.srSpring, true);
  assert.equal(mixed.srLab, false);

  // Each producer activates its own scope. A core-only rollout must keep the others dormant.
  for (const name of Object.keys(plannedSignalrScopes)) {
    if (Object.hasOwn(scopes, name)) {
      assert.deepEqual(run(name), run(name, plannedCatalog), name);
    } else {
      assert.throws(() => run(name), /Unknown PR scope/, name + ' must stay inactive before producer activation');
    }
  }
});

test('--check-tasks validates project-qualified tasks against separate module reports', () => {
  const dir = mkdtempSync(join(tmpdir(), 'ci-tasks-'));
  const titleScript = fileURLToPath(new URL('./title.mjs', import.meta.url));
  const mxcTasks = [
    'build', 'checkApi', 'checkSchema', 'checkLoader', 'jvmTest',
    'checkNative', 'checkAbi', 'integrationTest', 'checkPlatform',
    'checkPackage', 'checkAot', 'checkConsumers', 'checkCompatibility',
    'javadoc', 'checkExamples', 'checkHost', 'performanceTest', 'stageMaven',
  ];
  const writeReport = (project, tasks, file = project) => {
    const header = "Tasks runnable from project ':" + project + "'\n";
    writeFileSync(join(dir, file), header + tasks.map(t => t + ' - Example description').join('\n') + '\n');
    return join(dir, file);
  };
  try {
    const mxcFile = writeReport('mxc', mxcTasks);
    const coreFile = writeReport('signalr', plannedSignalrTasks.signalr);
    const springFile = writeReport('signalr-spring', plannedSignalrTasks['signalr-spring']);
    const labFile = writeReport('signalr-lab', plannedSignalrTasks['signalr-lab']);

    const ok = spawnSync(process.execPath, [titleScript, '--check-tasks', mxcFile, coreFile, springFile, labFile], {
      encoding: 'utf8',
    });
    assert.equal(ok.status, 0, ok.stderr);

    // Both libraries expose identical task names. Their reports still have distinct owners.
    assert.throws(() => checkTasks([mxcFile, coreFile, coreFile, labFile]), /:signalr-spring/);
    const combined = join(dir, 'combined');
    writeFileSync(combined, readFileSync(coreFile, 'utf8') + readFileSync(springFile, 'utf8'));
    assert.throws(() => checkTasks([mxcFile, combined, springFile, labFile]), /:signalr/);
    for (const [name, flags] of Object.entries(plannedSignalrScopes)) {
      const partial = { ...scopes, [name]: flags };
      checkTasks([mxcFile, coreFile, springFile, labFile], partial);
      assert.throws(() => checkTasks([mxcFile], partial), /separate task reports/);
    }

    // Dropping a task from its owning module must fail even if another module defines the same name.
    const badCore = writeReport('signalr', plannedSignalrTasks.signalr.filter(t => t !== 'verifyBytecode'), 'bad-core');
    const failCore = spawnSync(process.execPath, [titleScript, '--check-tasks', mxcFile, badCore, springFile, labFile], {
      encoding: 'utf8',
    });
    assert.notEqual(failCore.status, 0);
    assert.match(failCore.stderr, /:signalr:verifyBytecode/);

    const badSpring = writeReport('signalr-spring', plannedSignalrTasks['signalr-spring'].filter(t => t !== 'checkAll'), 'bad-spring');
    const failSpring = spawnSync(process.execPath, [titleScript, '--check-tasks', mxcFile, coreFile, badSpring, labFile], {
      encoding: 'utf8',
    });
    assert.notEqual(failSpring.status, 0);
    assert.match(failSpring.stderr, /:signalr-spring:checkAll/);

    const badLab = writeReport('signalr-lab', plannedSignalrTasks['signalr-lab'].filter(t => t !== 'prepareRun'), 'bad-lab');
    const failLab = spawnSync(process.execPath, [titleScript, '--check-tasks', mxcFile, coreFile, springFile, badLab], {
      encoding: 'utf8',
    });
    assert.notEqual(failLab.status, 0);
    assert.match(failLab.stderr, /:signalr-lab:prepareRun/);

    const badMxc = writeReport('mxc', mxcTasks.filter(t => t !== 'checkHost'), 'bad-mxc');
    const failMxc = spawnSync(process.execPath, [titleScript, '--check-tasks', badMxc, coreFile, springFile, labFile], {
      encoding: 'utf8',
    });
    assert.notEqual(failMxc.status, 0);
    assert.match(failMxc.stderr, /:mxc:checkHost/);

    // When SignalR scopes are active in scopes.json, omitting the SignalR module reports must fail.
    const singleReport = spawnSync(process.execPath, [titleScript, '--check-tasks', mxcFile], {
      encoding: 'utf8',
    });
    if (Object.keys(plannedSignalrScopes).some(name => Object.hasOwn(scopes, name))) {
      assert.notEqual(singleReport.status, 0);
      assert.match(singleReport.stderr, /separate task reports/);
    } else {
      assert.equal(singleReport.status, 0, singleReport.stderr);
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('setup-jdk supports opt-in signalrJava selection on all Temurin attempts and rejects invalid combinations', () => {
  const setup = readFileSync('.github/actions/setup-jdk/action.yml', 'utf8');
  assert.match(setup, /^  signalr:\n    description: .+\n    default: 'false'$/m);
  assert.match(setup, /SIGNALR: \$\{\{ inputs\.signalr \}\}/);
  assert.match(setup, /NATIVE_IMAGE: \$\{\{ inputs\.native-image \}\}/);
  assert.match(setup, /signalrJava/);
  assert.match(setup, /signalr=true.*native-image=true|cannot combine/i);
  const versions = Array.from(setup.matchAll(/^ +java-version: (.+)$/gm), match => match[1]);
  assert.deepEqual(versions, Array(6).fill('${{ steps.versions.outputs.java }}'));
});

test('setup-jdk rejects malformed and ambiguous SignalR pins before any installation', t => {
  const setup = readFileSync('.github/actions/setup-jdk/action.yml', 'utf8');
  const probe = spawnSync('pwsh', ['--version'], { encoding: 'utf8' });
  if (probe.error?.code === 'ENOENT' && !process.env.GITHUB_ACTIONS) {
    return t.skip('PowerShell is required to exercise the setup-jdk action');
  }
  assert.equal(probe.status, 0, probe.error?.message ?? probe.stderr);
  const match = setup.match(/run: \|\n([\s\S]*?)\n    - uses:/);
  assert.ok(match, 'extract pwsh script from setup-jdk');
  const script = match[1].replace(/^        /gm, '');
  const runPwsh = (toml, env) => {
    const dir = mkdtempSync(join(tmpdir(), 'setup-jdk-'));
    const gradleDir = join(dir, 'gradle');
    const outFile = join(dir, 'out.txt');
    mkdirSync(gradleDir, { recursive: true });
    writeFileSync(join(gradleDir, 'libs.versions.toml'), toml);
    writeFileSync(outFile, '');
    const res = spawnSync('pwsh', ['-NoProfile', '-NonInteractive', '-Command', script], {
      cwd: dir,
      env: { ...process.env, GITHUB_OUTPUT: outFile, ...env },
      encoding: 'utf8',
    });
    const out = readFileSync(outFile, 'utf8');
    rmSync(dir, { recursive: true, force: true });
    return { status: res.status, out, stderr: res.stderr };
  };
  const toml = '[versions]\njava = "25"\ngraalvm = "25.6.5.1"\nsignalrJava = "27"\n';
  const def = runPwsh(toml, { NATIVE_IMAGE: 'false', SIGNALR: 'false' });
  assert.equal(def.status, 0, def.stderr);
  assert.match(def.out, /^java=25$/m);
  assert.match(def.out, /^graalvm=25\.6\.5\.1$/m);

  const sr = runPwsh(toml, { NATIVE_IMAGE: 'false', SIGNALR: 'true' });
  assert.equal(sr.status, 0, sr.stderr);
  assert.match(sr.out, /^java=27$/m);

  assert.notEqual(runPwsh(toml, { NATIVE_IMAGE: 'true', SIGNALR: 'true' }).status, 0);
  for (const pin of ['', '"27-ea"', '"27-preview"', '"25"', '"27.0.1"', '"27"\nsignalrJava = "27"']) {
    const input = toml.replace('signalrJava = "27"', pin && 'signalrJava = ' + pin);
    const rejected = runPwsh(input, { NATIVE_IMAGE: 'false', SIGNALR: 'true' });
    assert.notEqual(rejected.status, 0, pin);
    assert.equal(rejected.out, '', pin);
  }
});

test('SignalR reusable workflow, CI routing, security analysis and verification gate enforce SR-B03', () => {
  const signalrWorkflow = readFileSync('.github/workflows/signalr.yml', 'utf8');
  assert.doesNotMatch(signalrWorkflow, /^cache-mode:/m);
  assert.match(signalrWorkflow, /workflow_call:/);
  assert.match(signalrWorkflow, /runs-on: ubuntu-24\.04/);
  assert.match(signalrWorkflow, /actions\/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1/);
  assert.match(signalrWorkflow, /ref: \$\{\{ github\.event\.pull_request\.merged && github\.event\.pull_request\.merge_commit_sha \|\| github\.sha \}\}/);
  assert.match(signalrWorkflow, /uses: \.\/\.github\/actions\/setup-jdk\n\s+with:\n\s+signalr: 'true'/);
  assert.match(signalrWorkflow, /timeout-minutes: 240/);
  assert.match(signalrWorkflow, /11\.0\.101/);
  assert.match(signalrWorkflow, /24\.23\.0/);
  assert.match(signalrWorkflow, /eaa350d1b3433cb72cdc1c80529274914e73374e/);
  assert.doesNotMatch(signalrWorkflow, /upload-artifact|publishRelease|contents: write|packages: write/);

  const gate = signalrWorkflow.split('\n  signalr-gate:\n')[1];
  assert.match(gate, /needs: \[core, spring, lab\]/);
  assert.match(gate, /if: always\(\)/);
  const required = [];
  for (const [lane, flag] of [['core', 'srCore'], ['spring', 'srSpring'], ['lab', 'srLab']]) {
    const job = signalrWorkflow.split('\n  ' + lane + ':\n')[1].split(/\n  [\w-]+:\n/)[0];
    assert.ok(job.includes('if: fromJSON(inputs.selected).' + flag + '\n'));
    assert.match(job, /- (?:&|\*)jdk\n/);
    required.push('needs.' + lane + '.result == (fromJSON(inputs.selected).' + flag + " && 'success' || 'skipped')");
  }
  const predicate = gate.match(/PASS: >-\s*\$\{\{ ([\s\S]*?) \}\}\s*run: test "\$PASS" = true/);
  assert.ok(predicate, 'SignalR gate must enforce the result of the selected lanes');
  assert.equal(predicate[1].replace(/\s+/g, ' '), required.join(' && '));

  // CI workflow wires SignalR task discovery, build check, reusable workflow, security analyze, and gate.
  assert.match(workflow, /:signalr:tasks --all/);
  assert.match(workflow, /:signalr-spring:tasks --all/);
  assert.match(workflow, /:signalr-lab:tasks --all/);
  assert.match(workflow, /:signalr-lab:warmInputs :signalr-lab:check :signalr:assemble :signalr-spring:assemble/);
  assert.match(workflow, /uses: \.\/\.github\/workflows\/signalr\.yml/);
  const security = workflow.split('\n  security:\n')[1].split('\n  verification:\n')[0];
  assert.match(security, /srCore/);
  assert.match(security, /srSpring/);
  assert.match(security, /srLab/);
});
