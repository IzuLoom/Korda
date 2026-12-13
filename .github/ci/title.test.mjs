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
    ci: true, doc: false, build: false, rehearsal: false, performance: false,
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
  const flags = ['ci', 'doc', 'build', 'rehearsal', 'performance'];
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

test('full qualification includes all three hosts and Linux performance is selectable on its own', () => {
  const full = run('mxc-all');
  assert.ok(full.ci && full.build && full.rehearsal && full.mxc);
  assert.deepEqual(hosts(full).map(host => [host.runner, host.tasks]), [
    ['ubuntu-26.04', ':mxc:checkHost'], ['macos-15', ':mxc:checkHost'], ['windows-2025', ':mxc:checkHost'],
  ]);
  assert.ok(full.performance);
  assert.deepEqual(hosts(run('mxc-perf')), []);
  assert.ok(run('mxc-perf').performance);
  assert.ok(hosts(run('mxc-native')).every(host => !host.nativeImage));
  assert.deepEqual(hosts(run('mxc-aot')).map(host => host.tasks), [
    ':mxc:checkAot', ':mxc:checkPackage', ':mxc:checkPackage',
  ]);
});

test('review and merge runs share scope selection and use their event commits', () => {
  assert.match(workflow, /types: \[opened, synchronize, reopened, edited, closed\]/);
  assert.match(workflow, /github.event.action == 'closed' && github.event.pull_request.merged/);
  assert.match(workflow, /github.event.pull_request.state == 'open'/);
  assert.match(workflow, /github.event.action != 'edited' \|\| github.event.changes.title \|\| github.event.changes.base/);
  assert.match(workflow, /github.event.pull_request.state == 'closed' \|\|/);
  assert.match(workflow, /github.run_id \|\| github.event.pull_request.number/);
  assert.match(workflow, /PR_TITLE: .*github.event.pull_request.title/);
  const revision = /ref: \$\{\{ github.event.pull_request.merged && github.event.pull_request.merge_commit_sha \|\| github.sha \}\}/;
  assert.match(workflow, revision);
  assert.match(product, revision);
});

test('performance can reuse the Linux candidate without depending on other hosts', () => {
  const performance = product.split('\n  performance:\n')[1];
  assert.match(performance, /needs: linux/);
  assert.match(performance, /needs.linux.result == 'success' \|\| needs.linux.result == 'skipped'/);
  assert.match(performance, /name: mxc-performance-candidate/);
  assert.match(performance, /:mxc:performanceTest /);
  assert.match(performance, /-PcandidateRepo=/);
});

test('the required check uses current job results and ignores metadata-only events', () => {
  const gate = workflow.split('\n  verification:\n')[1];
  assert.match(gate, /needs.title.result == 'skipped' && 'Ignored PR event' \|\| 'CI \/ Verification'/);
  assert.match(gate, /if: always\(\) && needs.title.result != 'skipped'/);
  assert.match(gate, /needs: \[title, ci, build, doc, mxc, rehearsal, security\]/);
  assert.match(gate, /needs.title.result == 'success' && needs.security.result == 'success'/);
  for (const group of ['ci', 'build', 'doc', 'mxc', 'rehearsal']) {
    const result = 'needs.' + group + ".result == (fromJSON(needs.title.outputs.selected)." + group +
      " && 'success' || 'skipped')";
    assert.ok(gate.includes(result));
    assert.ok(workflow.includes('if: fromJSON(needs.title.outputs.selected).' + group + '\n'));
  }
  assert.doesNotMatch(gate, /actions\/runs|github\.token|gh api|run_attempt|python/);
});
