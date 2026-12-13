import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { test } from 'node:test';
import { scopes, select } from './title.mjs';

const workflow = readFileSync('.github/workflows/ci.yml', 'utf8');
const tasks = JSON.parse(readFileSync('eng/build/tasks.json', 'utf8')).tasks;
const words = value => value ? value.split(' ') : [];
const run = name => select('[' + name + '] Example change');

test('the title alone selects work and the summary is inert', () => {
  const control = {
    ci: true, doc: false, foundation: false, schema: false, rehearsal: false,
    linux: '', macWindows: '', mxc: false
  };
  assert.deepEqual(run('ci'), control);
  assert.deepEqual(run('mxc-ci'), control);
  assert.deepEqual(select('[ci] Fix [all] logic $(exit 1) "quoted"'), control);
  assert.deepEqual(run('doc'), { ...control, ci: false, doc: true });
  assert.deepEqual(run('build'), { ...control, ci: false, foundation: true, mxc: true });
  assert.deepEqual(run('release'), { ...control, ci: false, rehearsal: true });
  assert.deepEqual(run('mxc-release'), run('release'));
  assert.doesNotMatch(workflow, /github\.base_ref|github\.head_ref|pull_request\.(base|body|labels)|^  push:/m);
});

test('reject absent, unknown and malformed scopes before starting work', () => {
  for (const title of ['', 'Fix [mxc]', '[unknown] Fix', '[ci][bad] Fix', '[mxc-ALL] Fix',
    '[constructor] Fix', '[ci] [mxc] Fix', '[ci]', '[ci]  ', '[ci]Fix', '[ci] x\n[all] y',
    '[mxc,ci] Fix', '[mxc-perf] [unknown] Summary', '[mxc-main] Fix']) {
    assert.throws(() => select(title), Error, title);
  }
});

test('scope aliases resolve once and every scope selects at least one configured job', () => {
  for (const [key, value] of Object.entries(scopes)) {
    assert.match(key, /^[a-z][a-z0-9-]*$/);
    if (Array.isArray(value)) {
      assert.ok(value.length);
      for (const entry of value) {
        assert.ok(Object.hasOwn(scopes, entry) && !Array.isArray(scopes[entry]), key + ' references ' + entry);
      }
    } else {
      for (const [job, spec] of Object.entries(value)) {
        if (['ci', 'doc', 'foundation', 'schema', 'rehearsal'].includes(job)) assert.equal(spec, true);
        else {
          assert.ok(['linux', 'macWindows'].includes(job), job);
          assert.ok(Array.isArray(spec) && spec.length > 0);
          for (const id of spec) assert.ok(Object.hasOwn(tasks, id), id);
        }
      }
    }
    const plan = run(key);
    assert.ok(plan.ci || plan.doc || plan.mxc || plan.rehearsal, key);
    assert.ok(!plan.macWindows || plan.linux, key);
    assert.equal(words(plan.linux).includes('mxc-performance'), ['mxc-perf','mxc-all','all'].includes(key));
    assert.equal(plan.rehearsal, ['release','mxc-release','mxc-all','all'].includes(key));
  }
});

test('combined scopes run shared work once, regardless of order', () => {
  const combined = select('[mxc-tests][mxc-package][mxc-aot] Test the SDK');
  assert.deepEqual(combined, select('[mxc-aot][mxc-package][mxc-tests][mxc-tests] Test the SDK'));
  assert.equal(words(combined.macWindows).filter(name => name === 'mxc-packaging').length, 1);
  assert.equal(combined.rehearsal, false);
  assert.ok(!combined.linux.includes('performance'));
  assert.deepEqual(run('all'), select('[doc][mxc-all] Full checks'));
});

test('mxc-all covers every integration task on its registered hosts', () => {
  const full = run('mxc-all');
  assert.ok(full.ci && full.foundation && full.schema && full.rehearsal && full.mxc);
  assert.deepEqual(run('mxc-perf').linux, 'mxc-performance');
  assert.equal(run('mxc-perf').macWindows, '');
  const formal = ['mxc-review','mxc-release-acceptance'];
  for (const host of ['linux', 'macos-aarch64', 'windows-x86_64']) {
    const selected = ['mxc-foundation','mxc-schema', ...words(host === 'linux' ? full.linux : full.macWindows)];
    const expected = Object.entries(tasks).filter(([id, task]) =>
      !formal.includes(id) && task.machines.some(machine => machine === host || (host === 'linux' && machine === 'linux-x86_64'))
    ).map(([id]) => id);
    assert.deepEqual(selected.sort(), expected.sort(), host);
    for (const id of selected) assert.ok(existsSync(tasks[id].driver), id);
  }
});

test('the only gate uses current Actions results, including planned skips', () => {
  const gate = workflow.split('\n  verification:\n')[1];
  assert.match(gate, /name: CI \/ Verification/);
  assert.match(gate, /if: always\(\)/);
  assert.match(gate, /needs: \[title, ci, doc, mxc, rehearsal, security\]/);
  assert.match(gate, /needs.title.result == 'success' && needs.security.result == 'success'/);
  for (const group of ['ci','doc','mxc','rehearsal']) {
    assert.ok(gate.includes('needs.' + group + ".result == (fromJSON(needs.title.outputs.selected)." + group + " && 'success' || 'skipped')"));
    assert.ok(workflow.includes('if: fromJSON(needs.title.outputs.selected).' + group + '\n'));
  }
  assert.doesNotMatch(gate, /actions\/runs|github\.token|gh api|run_attempt|python/);
});
