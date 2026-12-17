import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { scopes, select } from './title.mjs';

const workflow = readFileSync('.github/workflows/ci.yml', 'utf8');
const product = readFileSync('.github/workflows/mxc.yml', 'utf8');
const run = name => select('[' + name + '] Example change');
const hosts = selection => [selection.linux, ...selection.other].filter(host => host.tasks);

test('the title selects work and the summary remains inert', () => {
  const control = {
    ci: true, doc: false, build: false, rehearsal: false,
    performanceLinux: false, performanceMacOS: false, performanceWindows: false,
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
    '[mxc,ci] Fix', '[mxc-perf] [unknown] Summary', '[mxc-main] Fix']) {
    assert.throws(() => select(title), Error, title);
  }
});

test('each scope selects work and the catalog stores only module Gradle task names', () => {
  const flags = ['ci', 'doc', 'build', 'rehearsal', 'performanceLinux', 'performanceMacOS', 'performanceWindows'];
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
  assert.deepEqual(run('all'), select('[doc][mxc-all] Full checks'));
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
  assert.match(gate, /needs: \[title, ci, build, doc, mxc, libraries, rehearsal, security, capacity\]/);
  assert.equal(gate.match(/needs\.capacity\.result == 'success'/g)?.length, 2);
  for (const group of ['build', 'libraries']) {
    const check = `contains(fromJSON('["abandoned","cancelled","failure"]'), needs.${group}.result)`;
    assert.ok(workflow.split('\n  capacity:\n')[1].split('\n  verification:\n')[0].includes(check));
    assert.ok(gate.includes(check));
  }
  assert.match(gate, /needs.title.result == 'success' && needs.security.result == 'success'/);
  for (const group of ['ci', 'build', 'doc', 'mxc', 'rehearsal']) {
    const result = 'needs.' + group + ".result == (fromJSON(needs.title.outputs.selected)." + group +
      " && 'success' || 'skipped')";
    assert.ok(gate.includes(result));
    assert.ok(workflow.includes("if: needs.title.outputs.verified == '' && fromJSON(needs.title.outputs.selected)." + group + '\n'));
  }
  assert.ok(gate.includes("needs.libraries.result == (fromJSON(needs.title.outputs.libraries).active && 'success' || 'skipped')"));
  assert.ok(workflow.includes("if: needs.title.outputs.verified == '' && fromJSON(needs.title.outputs.libraries).active\n"));
  assert.doesNotMatch(gate, /github\.token|gh api|run_attempt|python/);
});
