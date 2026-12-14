import assert from 'node:assert/strict';
import { test } from 'node:test';
import { previousVerification } from './verification.mjs';

const pr = {
  state: 'open', number: 7, title: '[ci] Test workflows',
  head: { ref: 'feature', sha: 'head' }, base: { ref: 'main', sha: 'base' },
};
const edit = { action: 'edited', changes: { body: {} }, pull_request: pr };
const prior = {
  id: 50, run_number: 5, status: 'completed', conclusion: 'success',
  head_sha: pr.head.sha, display_title: pr.title, pull_requests: [pr],
};
const scopes = {
  name: 'Read PR scopes', conclusion: 'success',
  steps: [{ name: 'Validate scopes for merge', conclusion: 'success' }],
};
const gate = { name: 'CI / Verification', conclusion: 'success' };

/** Include the current run and an older green run to catch lookups that skip a newer failure. */
function history(run = prior, jobs = [scopes, gate]) {
  return path => {
    if (path === 'actions/workflows/ci.yml/runs?event=pull_request&head_sha=head&per_page=100') {
      return { workflow_runs: [{ ...prior, id: 40, run_number: 4 }, { ...prior, id: 60, run_number: 6 }, run] };
    }
    assert.equal(path, 'actions/runs/50/jobs?filter=latest&per_page=100');
    return { jobs };
  };
}

test('only a description edit can reuse matching checks', () => {
  assert.equal(previousVerification(edit, 'merge', 6, history()), 50);
  for (const action of ['opened', 'synchronize', 'reopened', 'closed']) {
    assert.equal(previousVerification({ ...edit, action }, 'merge', 6, assert.fail), undefined);
  }
  for (const changes of [{ title: {} }, { base: {} }, { body: {}, title: {} }]) {
    assert.equal(previousVerification({ ...edit, changes }, 'merge', 6, assert.fail), undefined);
  }
});

test('a failed, incomplete, unrelated or stale run forces fresh checks', () => {
  for (const change of [
    { conclusion: 'failure' }, { conclusion: 'cancelled' }, { status: 'in_progress' },
    { display_title: '[doc] Different scope' }, { head_sha: 'other' }, { pull_requests: [] },
    { pull_requests: [{ ...pr, number: 8 }] }, { pull_requests: [{ ...pr, head: { ...pr.head, ref: 'other' } }] },
    { pull_requests: [{ ...pr, base: { ...pr.base, sha: 'old' } }] },
    { pull_requests: [{ ...pr, base: { ...pr.base, ref: 'other' } }] },
  ]) {
    assert.equal(previousVerification(edit, 'merge', 6, history({ ...prior, ...change })), undefined);
  }
  assert.equal(previousVerification(edit, 'new-merge', 6, history()), undefined);
  assert.equal(previousVerification(edit, 'merge', 6, () => ({ workflow_runs: [] })), undefined);
});

test('a green workflow with a missing, renamed or skipped gate cannot satisfy verification', () => {
  for (const jobs of [
    [], [scopes], [gate], [scopes, gate, gate], [scopes, { ...gate, name: 'Ignored PR event' }],
    [scopes, { ...gate, conclusion: 'skipped' }], [scopes, { ...gate, conclusion: 'failure' }],
    [{ ...scopes, conclusion: 'skipped' }, gate], [{ ...scopes, steps: [] }, gate],
  ]) {
    assert.equal(previousVerification(edit, 'merge', 6, history(prior, jobs)), undefined);
  }
});
